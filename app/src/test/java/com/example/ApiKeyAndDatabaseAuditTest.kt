package com.example

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ai.gemini.HumeraAiEngine
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.provider.AiChatRequest
import com.example.ai.provider.AiCompletionResult
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiJsonRequest
import com.example.ai.provider.AiProviderClient
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.AiVisionRequest
import com.example.ai.provider.KeyValidationResult
import com.example.ai.provider.TokenUsage
import com.example.automation.planner.OfflineCommandRouter
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.HumeraDatabase
import com.example.core.database.LocalDataPortabilityManager
import com.example.core.database.MemoryItemEntity
import com.example.data.security.AndroidKeyStoreCipher
import com.example.data.security.SoftwareAesGcmCipher
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.AssistantState
import com.example.domain.models.InstalledAppInfo
import com.example.ui.HumeraViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApiKeyAndDatabaseAuditTest {

    private class FakeProviderClient(
        override val providerType: AiProviderType = AiProviderType.GEMINI,
        private val responder: (apiKey: String, model: String) -> AiCompletionResult
    ) : AiProviderClient {
        val attemptedKeys = mutableListOf<String>()

        override suspend fun streamChat(request: AiChatRequest, apiKey: String, onPartial: (String) -> Unit): AiCompletionResult {
            attemptedKeys.add(apiKey)
            return responder(apiKey, request.model)
        }

        override suspend fun generateStructuredJson(request: AiJsonRequest, apiKey: String): AiCompletionResult {
            attemptedKeys.add(apiKey)
            return responder(apiKey, request.model)
        }

        override suspend fun analyzeVision(request: AiVisionRequest, apiKey: String): AiCompletionResult {
            attemptedKeys.add(apiKey)
            return responder(apiKey, request.model)
        }

        override suspend fun validateApiKey(apiKey: String, customBaseUrl: String?): KeyValidationResult {
            return KeyValidationResult(true, "Valid key")
        }
    }

    @Test
    fun aesGcmCipher_roundTripsWithRandomizedIvAndMasksKeysSafely() {
        val cipher = SoftwareAesGcmCipher()
        val secret = "AIzaSyTestSecretKeyValue1234567890"
        val enc1 = cipher.encrypt(secret)
        val enc2 = cipher.encrypt(secret)

        assertNotEquals("Each AES-GCM encryption must generate a fresh random IV", enc1, enc2)
        assertFalse(enc1.contains("AIzaSy"))
        assertEquals(secret, cipher.decrypt(enc1))
        assertEquals(secret, cipher.decrypt(enc2))

        val masked = AndroidKeyStoreCipher.maskApiKey(secret)
        assertTrue(masked.startsWith("AIza"))
        assertTrue(masked.endsWith("7890"))
        assertFalse(masked.contains("TestSecret"))
    }

    @Test
    fun roomMigration1To2_preservesExistingDataAndCreatesVaultTables() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "humera_migration_test_${System.nanoTime()}.db"
        context.deleteDatabase(dbName)

        // Create version 1 schema manually
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE `conversation_messages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `languageTag` TEXT NOT NULL, `taskSummary` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "CREATE TABLE `memory_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `keyLabel` TEXT NOT NULL, `valueText` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "CREATE TABLE `automation_logs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `taskId` TEXT NOT NULL, `prompt` TEXT NOT NULL, `totalSteps` INTEGER NOT NULL, `completedSteps` INTEGER NOT NULL, `failedSteps` INTEGER NOT NULL, `status` TEXT NOT NULL, `details` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "INSERT INTO `memory_items` (`category`, `keyLabel`, `valueText`, `updatedAt`) VALUES ('profile', 'City', 'Kolkata', 1000)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        val writable = helper.writableDatabase
        HumeraDatabase.MIGRATION_1_2.migrate(writable)
        writable.close()
        helper.close()

        // Open with Room v2 and verify existing v1 row + new v2 tables
        val migratedDb = Room.databaseBuilder(context, HumeraDatabase::class.java, dbName)
            .addMigrations(HumeraDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()

        try {
            runTest {
                val memories = migratedDb.memoryDao().getAllMemories()
                assertEquals(1, memories.size)
                assertEquals("Kolkata", memories[0].valueText)

                val keyManager = ApiKeyManager(migratedDb.apiKeyDao(), migratedDb.tokenUsageDao(), SoftwareAesGcmCipher())
                val id = keyManager.addApiKey(AiProviderType.GEMINI, "Migrated Key", "AIzaSyValidKey1234567890")
                assertTrue(id > 0)
            }
        } finally {
            migratedDb.close()
            SQLiteDatabase.deleteDatabase(context.getDatabasePath(dbName))
        }
    }

    @Test
    fun apiKeyRotation_rotatesOnQuotaAndRateLimitAndAutoDisablesInvalidKeys() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, HumeraDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            var nowMs = 1_000_000L
            val manager = ApiKeyManager(
                apiKeyDao = db.apiKeyDao(),
                tokenUsageDao = db.tokenUsageDao(),
                cipher = SoftwareAesGcmCipher(),
                clockMs = { nowMs }
            )

            val k1 = manager.addApiKey(AiProviderType.GEMINI, "Key 1", "AIzaSyKeyOne111111111111")
            val k2 = manager.addApiKey(AiProviderType.GEMINI, "Key 2", "AIzaSyKeyTwo222222222222")
            val k3 = manager.addApiKey(AiProviderType.GEMINI, "Key 3", "AIzaSyKeyThree3333333333")

            val fakeClient = FakeProviderClient { rawKey, model ->
                when (rawKey) {
                    "AIzaSyKeyOne111111111111" ->
                        throw AiProviderException(AiErrorKind.QUOTA_EXCEEDED, 429, "Daily quota reached")
                    "AIzaSyKeyTwo222222222222" ->
                        throw AiProviderException(AiErrorKind.INVALID_API_KEY, 401, "API key invalid")
                    else ->
                        AiCompletionResult(
                            text = "Success on key 3",
                            modelUsed = model,
                            provider = AiProviderType.GEMINI,
                            tokenUsage = TokenUsage(promptTokens = 15, completionTokens = 25, totalTokens = 40)
                        )
                }
            }

            val engine = HumeraAiEngine(
                keyManager = manager,
                clients = mapOf(AiProviderType.GEMINI to fakeClient)
            )

            val res = engine.executeAcrossKeyPool(
                provider = AiProviderType.GEMINI,
                primaryModel = "gemini-2.5-flash",
                fallbackModel = "gemini-2.5-flash-lite"
            ) { client, resolvedKey, model ->
                client.generateStructuredJson(
                    AiJsonRequest(model, "", "test"),
                    resolvedKey.rawKey
                )
            }

            assertEquals("Success on key 3", res.text)
            assertEquals("Key 3", res.keyLabelUsed)
            assertEquals(
                listOf("AIzaSyKeyOne111111111111", "AIzaSyKeyTwo222222222222", "AIzaSyKeyThree3333333333"),
                fakeClient.attemptedKeys
            )

            val entity1 = db.apiKeyDao().getKeyById(k1)!!
            val entity2 = db.apiKeyDao().getKeyById(k2)!!
            val entity3 = db.apiKeyDao().getKeyById(k3)!!

            assertTrue("Key 1 must be marked quota-exhausted", entity1.isQuotaExhausted)
            assertTrue("Key 1 must be in cooldown", entity1.cooldownUntilMs > nowMs)
            assertFalse("Key 2 (401 invalid) must be auto-disabled", entity2.isEnabled)
            assertEquals(1, entity3.requestCount)
            assertEquals(40L, entity3.totalTokensUsed)
            assertEquals(40L, db.tokenUsageDao().observeTotalTokens().first())

            // Next eligible query should ONLY return Key 3 (neither Key 1 in quota cooldown nor disabled Key 2)
            val nextEligible = manager.getEligibleKeysForRotation(AiProviderType.GEMINI)
            assertEquals(listOf("Key 3"), nextEligible.map { it.label })

            // After 16 minutes, Key 1 quota cooldown expires and it becomes eligible again
            nowMs += 16 * 60 * 1000L
            val afterCooldown = manager.getEligibleKeysForRotation(AiProviderType.GEMINI)
            assertEquals(2, afterCooldown.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun localDataPortability_excludesSecretsAndNeverIncludesApiKeys() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, HumeraDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            db.memoryDao().upsertMemory(MemoryItemEntity(category = "profile", keyLabel = "City", valueText = "Mumbai"))
            db.memoryDao().upsertMemory(MemoryItemEntity(category = "secret", keyLabel = "Bank", valueText = "My password is 9999"))
            db.conversationDao().insertMessage(ConversationMessageEntity(role = "user", content = "Check battery"))
            db.conversationDao().insertMessage(ConversationMessageEntity(role = "user", content = "My OTP is 482910"))

            val exported = LocalDataPortabilityManager.exportSafeJson(db.conversationDao(), db.memoryDao())
            assertTrue(exported.contains("Mumbai"))
            assertTrue(exported.contains("Check battery"))
            assertFalse(exported.contains("password"))
            assertFalse(exported.contains("482910"))
            assertTrue(exported.contains("\"excludes_credentials\": true"))

            db.memoryDao().clearAll()
            db.conversationDao().clearAll()

            val (memCount, msgCount) = LocalDataPortabilityManager.importSafeJson(
                exported,
                db.conversationDao(),
                db.memoryDao()
            )
            assertEquals(1, memCount)
            assertEquals(1, msgCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun offlineCommandRouter_handlesEnglishHindiHinglishAndBengaliLocally() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val deviceControl = DeviceControlManager(context)
        val appManager = InstalledAppManager(context)
        val apps = listOf(InstalledAppInfo("com.android.chrome", "Chrome"))

        val enBattery = OfflineCommandRouter.tryExecuteOffline("check battery", deviceControl, appManager, apps, emptyMap(), {}, false)
        assertTrue(enBattery.handled)
        assertTrue(enBattery.message.contains("Battery"))

        val bnBattery = OfflineCommandRouter.tryExecuteOffline("ব্যাটারি কত?", deviceControl, appManager, apps, emptyMap(), {}, false)
        assertTrue(bnBattery.handled)
        assertEquals("BN", bnBattery.languageTag)

        val hiVol = OfflineCommandRouter.tryExecuteOffline("volume 40", deviceControl, appManager, apps, emptyMap(), {}, false)
        assertTrue(hiVol.handled)

        val hinglishOpen = OfflineCommandRouter.extractOpenAppTarget("Chrome kholo")
        assertEquals("Chrome", hinglishOpen)

        val unknownOffline = OfflineCommandRouter.tryExecuteOffline(
            "Explain quantum entanglement",
            deviceControl,
            appManager,
            apps,
            emptyMap(),
            {},
            isLocalOnlyMode = false
        )
        assertFalse(unknownOffline.handled)
        assertTrue(unknownOffline.message.contains("offline", ignoreCase = true))
        deviceControl.release()
    }

    @Test
    fun humeraViewModel_initializesCleanlyAndHandlesInterrupt() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = HumeraViewModel(app)
        assertEquals(AssistantState.IDLE, vm.assistantState.value)
        vm.interruptAllActivity("Reset test")
        assertEquals(AssistantState.IDLE, vm.assistantState.value)
        assertEquals("Reset test", vm.statusBanner.value)
    }
}
