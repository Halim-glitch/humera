package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.gemini.DiscoveredGeminiModel
import com.example.ai.gemini.GeminiFailoverEngine
import com.example.ai.gemini.GeminiModelHealthManager
import com.example.ai.gemini.GeminiModelRegistry
import com.example.ai.gemini.GeminiModelsPage
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.provider.AiChatRequest
import com.example.ai.provider.AiCompletionResult
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiJsonRequest
import com.example.ai.provider.AiProviderClient
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.AiVisionRequest
import com.example.ai.provider.FailoverStage
import com.example.ai.provider.FailoverStatusUpdate
import com.example.ai.provider.GeminiOperationType
import com.example.ai.provider.KeyValidationResult
import com.example.ai.provider.TokenUsage
import com.example.core.database.HumeraDatabase
import com.example.data.security.SoftwareAesGcmCipher
import com.example.domain.models.HumeraSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiFailoverAndDiscoveryTest {

    private class StubGeminiClient : AiProviderClient {
        override val providerType: AiProviderType = AiProviderType.GEMINI
        override suspend fun streamChat(request: AiChatRequest, apiKey: String, onPartial: (String) -> Unit): AiCompletionResult =
            error("Not directly called in failover unit lambda")
        override suspend fun generateStructuredJson(request: AiJsonRequest, apiKey: String): AiCompletionResult =
            error("Not directly called in failover unit lambda")
        override suspend fun analyzeVision(request: AiVisionRequest, apiKey: String): AiCompletionResult =
            error("Not directly called in failover unit lambda")
        override suspend fun validateApiKey(apiKey: String, customBaseUrl: String?): KeyValidationResult =
            KeyValidationResult(true, "Valid")
    }

    private fun createInMemoryDb(): HumeraDatabase {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return Room.inMemoryDatabaseBuilder(context, HumeraDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    private fun sampleCatalogueModels(vararg ids: String): List<DiscoveredGeminiModel> {
        return ids.map { id ->
            DiscoveredGeminiModel(
                modelId = id,
                rawName = "models/$id",
                displayName = id,
                supportedGenerationMethods = setOf("generateContent", "streamGenerateContent"),
                supportsVision = true
            )
        }
    }

    @Test
    fun dynamicDiscovery_handlesPaginationFilteringAndCacheTtl() = runTest {
        var nowMs = 10_000L
        val registry = GeminiModelRegistry(clockMs = { nowMs })
        var fetchCalls = 0

        val page1Json = """
            {
              "models": [
                {
                  "name": "models/gemini-3.8-flash",
                  "displayName": "Gemini 3.8 Flash",
                  "supportedGenerationMethods": ["generateContent", "streamGenerateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "displayName": "Text Embedding",
                  "supportedGenerationMethods": ["embedContent"]
                }
              ],
              "nextPageToken": "page_2_token"
            }
        """.trimIndent()

        val page2Json = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/imagen-3.0-generate-002",
                  "displayName": "Imagen 3",
                  "supportedGenerationMethods": ["predict"]
                }
              ]
            }
        """.trimIndent()

        val pageFetcher: suspend (String, String?, String?) -> GeminiModelsPage = { _, _, token ->
            fetchCalls++
            if (token == null) GeminiModelRegistry.parseModelsPageJson(page1Json)
            else GeminiModelRegistry.parseModelsPageJson(page2Json)
        }

        val discovered = registry.discoverModelsForKey(
            keyId = 1L,
            apiKey = "AIzaSyTestKey00000000001",
            ttlMs = 60_000L,
            pageFetcher = pageFetcher
        )

        assertEquals(2, fetchCalls)
        assertEquals(listOf("gemini-3.8-flash", "gemini-2.5-flash"), discovered.map { it.modelId })

        // Cached within TTL -> zero extra network calls
        nowMs += 30_000L
        val cached = registry.discoverModelsForKey(
            keyId = 1L,
            apiKey = "AIzaSyTestKey00000000001",
            ttlMs = 60_000L,
            pageFetcher = pageFetcher
        )
        assertEquals(2, fetchCalls)
        assertEquals(2, cached.size)

        // Expired after TTL -> re-fetches paginated catalogue
        nowMs += 45_000L
        registry.discoverModelsForKey(
            keyId = 1L,
            apiKey = "AIzaSyTestKey00000000001",
            ttlMs = 60_000L,
            pageFetcher = pageFetcher
        )
        assertEquals(4, fetchCalls)
    }

    @Test
    fun failoverEngine_primarySuccessCapturesActualModelVersionAndHonorsMissingVersion() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            keyManager.addApiKey(AiProviderType.GEMINI, "Primary Key", "AIzaSyKeyPrimary11111111")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ -> GeminiModelsPage(sampleCatalogueModels("gemini-3.8-flash", "gemini-2.5-flash")) },
                backoffDelayMs = {}
            )

            val settings = HumeraSettings(selectedProvider = "GEMINI", selectedModel = "gemini-3.8-flash")
            val resWithVersion = engine.execute(
                client = StubGeminiClient(),
                settings = settings,
                operation = GeminiOperationType.GENERATE_CONTENT
            ) { _, _, model ->
                AiCompletionResult(
                    text = "Primary succeeded",
                    modelUsed = model,
                    actualModelVersion = "gemini-3.8-flash-001",
                    provider = AiProviderType.GEMINI,
                    tokenUsage = TokenUsage(10, 20, 30)
                )
            }

            assertEquals("gemini-3.8-flash", resWithVersion.modelUsed)
            assertEquals("gemini-3.8-flash-001", resWithVersion.actualModelVersion)
            assertEquals("gemini-3.8-flash-001", resWithVersion.displayModelVersion)
            assertEquals("gemini-3.8-flash-001", health.telemetry.value.lastActualModelVersion)

            // When server omits modelVersion, display string MUST report unavailable (never fabricate)
            val resWithoutVersion = engine.execute(
                client = StubGeminiClient(),
                settings = settings,
                operation = GeminiOperationType.GENERATE_CONTENT
            ) { _, _, model ->
                AiCompletionResult(
                    text = "No version returned",
                    modelUsed = model,
                    actualModelVersion = null,
                    provider = AiProviderType.GEMINI
                )
            }
            assertNull(resWithoutVersion.actualModelVersion)
            assertEquals("Actual model version unavailable", resWithoutVersion.displayModelVersion)
            assertEquals("Actual model version unavailable", health.telemetry.value.lastActualModelVersion)
        } finally {
            db.close()
        }
    }

    @Test
    fun failoverEngine_primary404And400UnsupportedFailOverWithoutDisablingValidKey() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            val keyId = keyManager.addApiKey(AiProviderType.GEMINI, "Key A", "AIzaSyValidKeyAAAAAAAAAA")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ ->
                    GeminiModelsPage(
                        sampleCatalogueModels("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash")
                    )
                },
                backoffDelayMs = {}
            )

            val attemptedModels = mutableListOf<String>()
            val result = engine.execute(
                client = StubGeminiClient(),
                settings = HumeraSettings(selectedModel = "gemini-3.8-flash"),
                operation = GeminiOperationType.STREAM_GENERATE_CONTENT
            ) { _, _, model ->
                attemptedModels.add(model)
                when (model) {
                    "gemini-3.8-flash" ->
                        throw AiProviderException(AiErrorKind.MODEL_NOT_FOUND, 404, "Model not found")
                    "gemini-3.5-flash-lite" ->
                        throw AiProviderException(AiErrorKind.UNSUPPORTED_OPERATION, 400, "Unsupported method")
                    else ->
                        AiCompletionResult(
                            text = "Recovered on $model",
                            modelUsed = model,
                            actualModelVersion = "gemini-2.5-flash-002",
                            provider = AiProviderType.GEMINI
                        )
                }
            }

            assertEquals("gemini-2.5-flash", result.modelUsed)
            assertEquals("gemini-2.5-flash-002", result.actualModelVersion)
            assertEquals(listOf("gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-2.5-flash"), attemptedModels)

            // CRITICAL: Valid API key MUST remain enabled after 404 / 400 model errors!
            val storedKey = db.apiKeyDao().getKeyById(keyId)!!
            assertTrue("API key must NOT be disabled for 404/400 model errors", storedKey.isEnabled)
            assertFalse(health.getRecord("gemini-3.8-flash")!!.isAvailable)
            assertTrue(health.getRecord("gemini-2.5-flash")!!.isAvailable)
        } finally {
            db.close()
        }
    }

    @Test
    fun failoverEngine_projectQuotaExhaustedSkipsSiblingKeyOnSameModelAndFailsOverToNextModel() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            keyManager.addApiKey(AiProviderType.GEMINI, "Key 1", "AIzaSyProjectKey11111111")
            keyManager.addApiKey(AiProviderType.GEMINI, "Key 2", "AIzaSyProjectKey22222222")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ ->
                    GeminiModelsPage(sampleCatalogueModels("gemini-3.8-flash", "gemini-2.5-flash"))
                },
                backoffDelayMs = {}
            )

            val calls = mutableListOf<Pair<String, String>>()
            val res = engine.execute(
                client = StubGeminiClient(),
                settings = HumeraSettings(selectedModel = "gemini-3.8-flash"),
                operation = GeminiOperationType.GENERATE_CONTENT
            ) { _, key, model ->
                calls.add(key.label to model)
                if (model == "gemini-3.8-flash") {
                    throw AiProviderException(
                        kind = AiErrorKind.QUOTA_EXCEEDED,
                        httpCode = 429,
                        message = "Quota exceeded for project",
                        isProjectLevelQuota = true
                    )
                }
                AiCompletionResult(
                    text = "Succeeded on $model",
                    modelUsed = model,
                    actualModelVersion = "gemini-2.5-flash-001",
                    provider = AiProviderType.GEMINI
                )
            }

            assertEquals("gemini-2.5-flash", res.modelUsed)
            // Must NOT retry gemini-3.8-flash on Key 2 when project-level quota exhaustion was detected
            assertEquals(1, calls.count { it.second == "gemini-3.8-flash" })
            assertTrue(health.isModelProjectQuotaExhausted("gemini-3.8-flash"))
        } finally {
            db.close()
        }
    }

    @Test
    fun failoverEngine_key1InvalidDisablesKey1AndKey2Succeeds() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            val k1 = keyManager.addApiKey(AiProviderType.GEMINI, "Bad Key", "AIzaSyInvalidKey11111111")
            val k2 = keyManager.addApiKey(AiProviderType.GEMINI, "Good Key", "AIzaSyHealthyKey22222222")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ ->
                    GeminiModelsPage(sampleCatalogueModels("gemini-2.5-flash"))
                },
                backoffDelayMs = {}
            )

            val res = engine.execute(
                client = StubGeminiClient(),
                settings = HumeraSettings(selectedModel = "gemini-2.5-flash"),
                operation = GeminiOperationType.GENERATE_CONTENT
            ) { _, key, model ->
                if (key.id == k1) {
                    throw AiProviderException(AiErrorKind.INVALID_API_KEY, 401, "API key invalid")
                }
                AiCompletionResult(
                    text = "Good key answered",
                    modelUsed = model,
                    actualModelVersion = "gemini-2.5-flash-001",
                    provider = AiProviderType.GEMINI
                )
            }

            assertEquals("Good Key", res.keyLabelUsed)
            assertFalse("Invalid 401 key must be auto-disabled", db.apiKeyDao().getKeyById(k1)!!.isEnabled)
            assertTrue("Healthy key must stay enabled", db.apiKeyDao().getKeyById(k2)!!.isEnabled)
        } finally {
            db.close()
        }
    }

    @Test
    fun failoverEngine_multiModelChain4ModelsAndStreamingPartialResetPreventsConcatenation() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            keyManager.addApiKey(AiProviderType.GEMINI, "Primary", "AIzaSyMultiModelKey12345")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ ->
                    GeminiModelsPage(
                        sampleCatalogueModels(
                            "gemini-3.8-flash",
                            "gemini-3.5-flash-lite",
                            "gemini-3.1-flash-lite",
                            "gemini-2.5-flash"
                        )
                    )
                },
                backoffDelayMs = {}
            )

            val partialBuffer = StringBuilder()
            var resetCalls = 0
            val statusEvents = mutableListOf<FailoverStatusUpdate>()

            val res = engine.execute(
                client = StubGeminiClient(),
                settings = HumeraSettings(selectedModel = "gemini-3.8-flash", maxFallbackAttempts = 10),
                operation = GeminiOperationType.STREAM_GENERATE_CONTENT,
                onStatusUpdate = { statusEvents.add(it) },
                onResetPartial = {
                    resetCalls++
                    partialBuffer.clear()
                }
            ) { _, _, model ->
                when (model) {
                    "gemini-3.8-flash" -> {
                        partialBuffer.append("Broken partial text from model 1 ")
                        throw AiProviderException(AiErrorKind.MODEL_NOT_FOUND, 404, "404 Not Found")
                    }
                    "gemini-3.5-flash-lite" -> {
                        partialBuffer.append("Stale partial from model 2 ")
                        throw AiProviderException(AiErrorKind.MODEL_UNAVAILABLE, 503, "503 Overloaded")
                    }
                    "gemini-3.1-flash-lite" -> {
                        throw AiProviderException(AiErrorKind.RATE_LIMITED, 429, "429 RPM limit")
                    }
                    else -> {
                        partialBuffer.append("Clean final response from gemini-2.5-flash.")
                        AiCompletionResult(
                            text = partialBuffer.toString(),
                            modelUsed = model,
                            actualModelVersion = "gemini-2.5-flash-001",
                            provider = AiProviderType.GEMINI
                        )
                    }
                }
            }

            assertEquals("gemini-2.5-flash", res.modelUsed)
            assertEquals("Clean final response from gemini-2.5-flash.", res.text)
            assertEquals("Clean final response from gemini-2.5-flash.", partialBuffer.toString())
            assertTrue("Partial buffer must be reset on model failover", resetCalls >= 3)
            assertTrue(statusEvents.any { it.stage == FailoverStage.SWITCHING_MODEL })
            assertTrue(statusEvents.any { it.stage == FailoverStage.COMPLETED && it.message.contains("gemini-2.5-flash-001") })
            assertNotNull(res.metadata)
        } finally {
            db.close()
        }
    }

    @Test
    fun failoverEngine_networkUnavailableAbortsWithoutDisablingKeysAndPreservesCancellation() = runTest {
        val db = createInMemoryDb()
        try {
            val keyManager = ApiKeyManager(db.apiKeyDao(), db.tokenUsageDao(), SoftwareAesGcmCipher())
            val k1 = keyManager.addApiKey(AiProviderType.GEMINI, "Key 1", "AIzaSyNetKey111111111111")
            val k2 = keyManager.addApiKey(AiProviderType.GEMINI, "Key 2", "AIzaSyNetKey222222222222")
            val registry = GeminiModelRegistry()
            val health = GeminiModelHealthManager()
            val engine = GeminiFailoverEngine(
                keyManager = keyManager,
                modelRegistry = registry,
                healthManager = health,
                pageFetcher = { _, _, _ -> GeminiModelsPage(sampleCatalogueModels("gemini-2.5-flash", "gemini-2.5-flash-lite")) },
                backoffDelayMs = {}
            )

            var callCount = 0
            var caughtKind: AiErrorKind? = null
            try {
                engine.execute(
                    client = StubGeminiClient(),
                    settings = HumeraSettings(selectedModel = "gemini-2.5-flash"),
                    operation = GeminiOperationType.GENERATE_CONTENT
                ) { _, _, _ ->
                    callCount++
                    throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "No network")
                }
            } catch (e: AiProviderException) {
                caughtKind = e.kind
            }

            assertEquals(AiErrorKind.NETWORK_UNAVAILABLE, caughtKind)
            assertEquals("Network outage must abort immediately without rotating keys", 1, callCount)
            assertTrue(db.apiKeyDao().getKeyById(k1)!!.isEnabled)
            assertTrue(db.apiKeyDao().getKeyById(k2)!!.isEnabled)

            // Coroutine cancellation MUST propagate cleanly
            var cancelled = false
            val job = launch {
                try {
                    engine.execute(
                        client = StubGeminiClient(),
                        settings = HumeraSettings(selectedModel = "gemini-2.5-flash"),
                        operation = GeminiOperationType.GENERATE_CONTENT
                    ) { _, _, _ ->
                        delay(5_000L)
                        AiCompletionResult("never", "gemini-2.5-flash", provider = AiProviderType.GEMINI)
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            delay(50L)
            job.cancel()
            job.join()
            assertTrue("CancellationException must be preserved", cancelled)
        } finally {
            db.close()
        }
    }
}
