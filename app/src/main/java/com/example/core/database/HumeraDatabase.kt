package com.example.core.database

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "conversation_messages")
data class ConversationMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val role: String, // "user" or "assistant" or "system"
    val content: String,
    val languageTag: String = "EN",
    val taskSummary: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "memory_items")
data class MemoryItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val category: String, // "profile", "language", "alias", "routine", "preference"
    val keyLabel: String,
    val valueText: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "automation_logs")
data class AutomationLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val taskId: String,
    val prompt: String,
    val totalSteps: Int,
    val completedSteps: Int,
    val failedSteps: Int,
    val status: String, // "COMPLETED", "PARTIAL", "FAILED", "CANCELLED"
    val details: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "api_keys",
    indices = [Index(value = ["provider", "isEnabled"])]
)
data class ApiKeyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val provider: String, // "GEMINI", "GROQ", "OPENAI_COMPATIBLE"
    val label: String,
    val encryptedKey: String,
    val maskedKey: String,
    val customBaseUrl: String = "",
    val isEnabled: Boolean = true,
    val isValidated: Boolean = false,
    val isQuotaExhausted: Boolean = false,
    val cooldownUntilMs: Long = 0L,
    val consecutiveErrors: Int = 0,
    val requestCount: Int = 0,
    val errorCount: Int = 0,
    val totalTokensUsed: Long = 0L,
    val lastError: String = "",
    val lastUsedAt: Long = 0L,
    val lastValidatedAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "token_usage_logs")
data class TokenUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val provider: String,
    val model: String,
    val keyId: Long,
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val timestamp: Long = System.currentTimeMillis()
)

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversation_messages ORDER BY timestamp ASC")
    fun observeMessages(): Flow<List<ConversationMessageEntity>>

    @Query("SELECT * FROM conversation_messages ORDER BY timestamp ASC")
    suspend fun getAllMessages(): List<ConversationMessageEntity>

    @Query("SELECT * FROM conversation_messages ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentMessages(limit: Int = 20): List<ConversationMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ConversationMessageEntity): Long

    @Query("DELETE FROM conversation_messages WHERE timestamp < :cutoffTimestamp")
    suspend fun deleteOlderThan(cutoffTimestamp: Long): Int

    @Query("DELETE FROM conversation_messages")
    suspend fun clearAll()
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memory_items ORDER BY updatedAt DESC")
    fun observeMemories(): Flow<List<MemoryItemEntity>>

    @Query("SELECT * FROM memory_items ORDER BY updatedAt DESC")
    suspend fun getAllMemories(): List<MemoryItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(item: MemoryItemEntity): Long

    @Query("DELETE FROM memory_items WHERE id = :id")
    suspend fun deleteMemoryById(id: Long)

    @Query("DELETE FROM memory_items")
    suspend fun clearAll()
}

@Dao
interface AutomationLogDao {
    @Query("SELECT * FROM automation_logs ORDER BY timestamp DESC LIMIT 50")
    fun observeLogs(): Flow<List<AutomationLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: AutomationLogEntity): Long

    @Query("DELETE FROM automation_logs WHERE timestamp < :cutoffTimestamp")
    suspend fun deleteOlderThan(cutoffTimestamp: Long): Int

    @Query("DELETE FROM automation_logs")
    suspend fun clearLogs()
}

@Dao
interface ApiKeyDao {
    @Query("SELECT * FROM api_keys ORDER BY createdAt ASC")
    fun observeAllKeys(): Flow<List<ApiKeyEntity>>

    @Query("SELECT * FROM api_keys WHERE provider = :provider ORDER BY lastUsedAt ASC, id ASC")
    suspend fun getKeysByProvider(provider: String): List<ApiKeyEntity>

    @Query("SELECT * FROM api_keys WHERE id = :id LIMIT 1")
    suspend fun getKeyById(id: Long): ApiKeyEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertKey(entity: ApiKeyEntity): Long

    @Query("UPDATE api_keys SET isEnabled = :enabled, lastError = CASE WHEN :enabled = 1 THEN '' ELSE lastError END WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("UPDATE api_keys SET isValidated = :valid, lastValidatedAt = :validatedAt, isQuotaExhausted = 0, cooldownUntilMs = 0, consecutiveErrors = 0, lastError = :note WHERE id = :id")
    suspend fun updateValidation(id: Long, valid: Boolean, validatedAt: Long, note: String)

    @Query(
        """
        UPDATE api_keys
        SET requestCount = requestCount + 1,
            totalTokensUsed = totalTokensUsed + :tokens,
            consecutiveErrors = 0,
            isQuotaExhausted = 0,
            cooldownUntilMs = 0,
            lastError = '',
            lastUsedAt = :usedAt
        WHERE id = :id
        """
    )
    suspend fun recordSuccess(id: Long, tokens: Long, usedAt: Long)

    @Query(
        """
        UPDATE api_keys
        SET errorCount = errorCount + 1,
            consecutiveErrors = :consecutiveErrors,
            isQuotaExhausted = :quotaExhausted,
            cooldownUntilMs = :cooldownUntilMs,
            isEnabled = :keepEnabled,
            lastError = :errorMessage,
            lastUsedAt = :usedAt
        WHERE id = :id
        """
    )
    suspend fun recordFailure(
        id: Long,
        consecutiveErrors: Int,
        quotaExhausted: Boolean,
        cooldownUntilMs: Long,
        keepEnabled: Boolean,
        errorMessage: String,
        usedAt: Long
    )

    @Query("UPDATE api_keys SET isQuotaExhausted = 0, cooldownUntilMs = 0, consecutiveErrors = 0, lastError = '' WHERE id = :id")
    suspend fun resetHealth(id: Long)

    @Query("DELETE FROM api_keys WHERE id = :id")
    suspend fun deleteKeyById(id: Long)

    @Query("DELETE FROM api_keys")
    suspend fun clearAll()
}

@Dao
interface TokenUsageDao {
    @Query("SELECT COALESCE(SUM(totalTokens), 0) FROM token_usage_logs")
    fun observeTotalTokens(): Flow<Long>

    @Query("SELECT * FROM token_usage_logs ORDER BY timestamp DESC LIMIT 50")
    fun observeRecentUsage(): Flow<List<TokenUsageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertUsage(entry: TokenUsageEntity): Long

    @Query("DELETE FROM token_usage_logs")
    suspend fun clearAll()
}

@Database(
    entities = [
        ConversationMessageEntity::class,
        MemoryItemEntity::class,
        AutomationLogEntity::class,
        ApiKeyEntity::class,
        TokenUsageEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class HumeraDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun memoryDao(): MemoryDao
    abstract fun automationLogDao(): AutomationLogDao
    abstract fun apiKeyDao(): ApiKeyDao
    abstract fun tokenUsageDao(): TokenUsageDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `api_keys` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `provider` TEXT NOT NULL,
                        `label` TEXT NOT NULL,
                        `encryptedKey` TEXT NOT NULL,
                        `maskedKey` TEXT NOT NULL,
                        `customBaseUrl` TEXT NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `isValidated` INTEGER NOT NULL,
                        `isQuotaExhausted` INTEGER NOT NULL,
                        `cooldownUntilMs` INTEGER NOT NULL,
                        `consecutiveErrors` INTEGER NOT NULL,
                        `requestCount` INTEGER NOT NULL,
                        `errorCount` INTEGER NOT NULL,
                        `totalTokensUsed` INTEGER NOT NULL,
                        `lastError` TEXT NOT NULL,
                        `lastUsedAt` INTEGER NOT NULL,
                        `lastValidatedAt` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_api_keys_provider_isEnabled` ON `api_keys` (`provider`, `isEnabled`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `token_usage_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `provider` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `keyId` INTEGER NOT NULL,
                        `promptTokens` INTEGER NOT NULL,
                        `completionTokens` INTEGER NOT NULL,
                        `totalTokens` INTEGER NOT NULL,
                        `timestamp` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var INSTANCE: HumeraDatabase? = null

        fun getInstance(context: Context): HumeraDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    HumeraDatabase::class.java,
                    "humera_assistant.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

object SensitiveDataGuard {
    private val sensitiveKeywords = listOf(
        "password", "passcode", "pin", "otp", "cvv", "atm", "upi pin",
        "secret key", "private key", "credit card", "debit card", "netbanking",
        "aiza", "sk-", "gsk_"
    )

    private val longDigitPattern = Regex("\\b\\d{12,19}\\b")

    fun containsSensitiveSecret(text: String): Boolean {
        val lower = text.lowercase()
        return sensitiveKeywords.any { lower.contains(it) } || longDigitPattern.containsMatchIn(text)
    }
}

/**
 * Exports and imports non-sensitive local user data (memories and conversation history) as JSON.
 * Strictly excludes API keys and any entry flagged by SensitiveDataGuard.
 */
object LocalDataPortabilityManager {
    suspend fun exportSafeJson(
        conversationDao: ConversationDao,
        memoryDao: MemoryDao
    ): String {
        val root = JSONObject()
        root.put("schema_version", 1)
        root.put("exported_at", System.currentTimeMillis())
        root.put("excludes_credentials", true)

        val memArray = JSONArray()
        for (mem in memoryDao.getAllMemories()) {
            if (SensitiveDataGuard.containsSensitiveSecret("${mem.keyLabel} ${mem.valueText}")) continue
            memArray.put(
                JSONObject().apply {
                    put("category", mem.category)
                    put("keyLabel", mem.keyLabel)
                    put("valueText", mem.valueText)
                }
            )
        }
        root.put("memories", memArray)

        val msgArray = JSONArray()
        for (msg in conversationDao.getAllMessages().takeLast(200)) {
            if (SensitiveDataGuard.containsSensitiveSecret(msg.content)) continue
            msgArray.put(
                JSONObject().apply {
                    put("role", msg.role)
                    put("content", msg.content)
                    put("languageTag", msg.languageTag)
                    put("timestamp", msg.timestamp)
                }
            )
        }
        root.put("conversations", msgArray)
        return root.toString(2)
    }

    suspend fun importSafeJson(
        jsonString: String,
        conversationDao: ConversationDao,
        memoryDao: MemoryDao
    ): Pair<Int, Int> {
        val root = JSONObject(jsonString)
        var importedMemories = 0
        var importedMessages = 0

        val memArray = root.optJSONArray("memories")
        if (memArray != null) {
            for (i in 0 until memArray.length()) {
                val obj = memArray.optJSONObject(i) ?: continue
                val key = obj.optString("keyLabel").trim()
                val value = obj.optString("valueText").trim()
                val category = obj.optString("category", "preference").trim().ifBlank { "preference" }
                if (key.isNotEmpty() && value.isNotEmpty() && !SensitiveDataGuard.containsSensitiveSecret("$key $value")) {
                    memoryDao.upsertMemory(MemoryItemEntity(category = category, keyLabel = key, valueText = value))
                    importedMemories++
                }
            }
        }

        val msgArray = root.optJSONArray("conversations")
        if (msgArray != null) {
            for (i in 0 until msgArray.length()) {
                val obj = msgArray.optJSONObject(i) ?: continue
                val role = obj.optString("role").trim()
                val content = obj.optString("content").trim()
                val lang = obj.optString("languageTag", "EN").trim().ifBlank { "EN" }
                val ts = obj.optLong("timestamp", System.currentTimeMillis())
                if ((role == "user" || role == "assistant") && content.isNotEmpty() && !SensitiveDataGuard.containsSensitiveSecret(content)) {
                    conversationDao.insertMessage(
                        ConversationMessageEntity(role = role, content = content, languageTag = lang, timestamp = ts)
                    )
                    importedMessages++
                }
            }
        }
        return importedMemories to importedMessages
    }
}
