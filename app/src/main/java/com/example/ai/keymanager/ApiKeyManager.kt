package com.example.ai.keymanager

import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiProviderType
import com.example.core.database.ApiKeyDao
import com.example.core.database.ApiKeyEntity
import com.example.core.database.TokenUsageDao
import com.example.core.database.TokenUsageEntity
import com.example.data.security.AndroidKeyStoreCipher
import com.example.data.security.SecretCipher
import com.example.data.security.SecretCipherFactory
import kotlinx.coroutines.flow.Flow

data class ResolvedApiKey(
    val id: Long,
    val provider: AiProviderType,
    val label: String,
    val rawKey: String,
    val maskedKey: String,
    val customBaseUrl: String
)

/**
 * Multi-key credential manager with Android Keystore AES-256-GCM storage, automatic rotation,
 * quota exhaustion protection, exponential cooldowns on 429 rate limits, and token tracking.
 */
class ApiKeyManager(
    private val apiKeyDao: ApiKeyDao,
    private val tokenUsageDao: TokenUsageDao? = null,
    private val cipher: SecretCipher = SecretCipherFactory.createDefault(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val QUOTA_COOLDOWN_MS = 15 * 60 * 1000L // 15 minutes before re-trying an exhausted key
        const val RATE_LIMIT_BASE_COOLDOWN_MS = 30 * 1000L // 30s -> 60s -> 120s -> 240s max 5m
        const val TRANSIENT_COOLDOWN_MS = 15 * 1000L
    }

    val allKeysFlow: Flow<List<ApiKeyEntity>> = apiKeyDao.observeAllKeys()

    suspend fun addApiKey(
        provider: AiProviderType,
        label: String,
        rawKey: String,
        customBaseUrl: String = ""
    ): Long = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val cleanKey = rawKey.trim()
        require(cleanKey.length >= 10) { "API key appears too short. Please paste a complete valid key." }
        val cleanLabel = label.trim().ifBlank { "${provider.displayName} Key" }
        val encrypted = cipher.encrypt(cleanKey)
        val masked = AndroidKeyStoreCipher.maskApiKey(cleanKey)
        apiKeyDao.insertKey(
            ApiKeyEntity(
                provider = provider.id,
                label = cleanLabel,
                encryptedKey = encrypted,
                maskedKey = masked,
                customBaseUrl = customBaseUrl.trim(),
                isEnabled = true,
                createdAt = clockMs()
            )
        )
    }

    suspend fun setKeyEnabled(id: Long, enabled: Boolean) {
        apiKeyDao.setEnabled(id, enabled)
    }

    suspend fun deleteKey(id: Long) {
        apiKeyDao.deleteKeyById(id)
    }

    suspend fun resetKeyHealth(id: Long) {
        apiKeyDao.resetHealth(id)
    }

    suspend fun markValidationResult(id: Long, valid: Boolean, message: String) {
        apiKeyDao.updateValidation(
            id = id,
            valid = valid,
            validatedAt = clockMs(),
            note = if (valid) "" else sanitizeErrorMessage(message)
        )
    }

    suspend fun decryptKeyById(id: Long): ResolvedApiKey? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val entity = apiKeyDao.getKeyById(id) ?: return@withContext null
            decryptEntity(entity)
        }

    /**
     * Returns all currently eligible (enabled, not quota-exhausted, not in active cooldown) keys
     * ordered least-recently-used first for fair multi-key rotation. Decryption runs off main thread.
     */
    suspend fun getEligibleKeysForRotation(provider: AiProviderType): List<ResolvedApiKey> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val now = clockMs()
            val all = apiKeyDao.getKeysByProvider(provider.id)
            val eligible = all.filter { key ->
                if (!key.isEnabled) return@filter false
                if (key.isQuotaExhausted && now < key.cooldownUntilMs) return@filter false
                if (key.cooldownUntilMs > now) return@filter false
                true
            }
            eligible.mapNotNull { decryptEntity(it) }
        }

    suspend fun countAllKeys(provider: AiProviderType): Int {
        return apiKeyDao.getKeysByProvider(provider.id).size
    }

    suspend fun recordSuccess(
        keyId: Long,
        provider: AiProviderType,
        model: String,
        promptTokens: Int,
        completionTokens: Int
    ) {
        val total = (promptTokens + completionTokens).coerceAtLeast(0)
        val now = clockMs()
        apiKeyDao.recordSuccess(keyId, total.toLong(), now)
        if (total > 0 && tokenUsageDao != null) {
            tokenUsageDao.insertUsage(
                TokenUsageEntity(
                    provider = provider.id,
                    model = model,
                    keyId = keyId,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    totalTokens = total,
                    timestamp = now
                )
            )
        }
    }

    suspend fun recordFailure(
        keyId: Long,
        errorKind: AiErrorKind,
        message: String,
        customCooldownMs: Long? = null
    ) {
        val entity = apiKeyDao.getKeyById(keyId) ?: return
        val now = clockMs()
        val nextErrors = entity.consecutiveErrors + 1
        val safeMsg = sanitizeErrorMessage(message)

        when (errorKind) {
            AiErrorKind.QUOTA_EXCEEDED -> {
                apiKeyDao.recordFailure(
                    id = keyId,
                    consecutiveErrors = nextErrors,
                    quotaExhausted = true,
                    cooldownUntilMs = now + (customCooldownMs ?: QUOTA_COOLDOWN_MS),
                    keepEnabled = true,
                    errorMessage = "Quota reached: $safeMsg",
                    usedAt = now
                )
            }
            AiErrorKind.RATE_LIMITED -> {
                val base = customCooldownMs ?: RATE_LIMIT_BASE_COOLDOWN_MS
                val multiplier = 1 shl (nextErrors - 1).coerceIn(0, 3)
                val cooldown = (base * multiplier).coerceAtMost(5 * 60 * 1000L)
                apiKeyDao.recordFailure(
                    id = keyId,
                    consecutiveErrors = nextErrors,
                    quotaExhausted = false,
                    cooldownUntilMs = now + cooldown,
                    keepEnabled = true,
                    errorMessage = "Rate limited (${cooldown / 1000}s cooldown): $safeMsg",
                    usedAt = now
                )
            }
            AiErrorKind.INVALID_API_KEY -> {
                // Disable strictly invalid keys automatically so they are not repeatedly sent
                apiKeyDao.recordFailure(
                    id = keyId,
                    consecutiveErrors = nextErrors,
                    quotaExhausted = false,
                    cooldownUntilMs = 0L,
                    keepEnabled = false,
                    errorMessage = "Invalid or unauthorized key: $safeMsg",
                    usedAt = now
                )
            }
            AiErrorKind.SERVER_ERROR, AiErrorKind.MODEL_UNAVAILABLE, AiErrorKind.TIMEOUT -> {
                apiKeyDao.recordFailure(
                    id = keyId,
                    consecutiveErrors = nextErrors,
                    quotaExhausted = false,
                    cooldownUntilMs = now + TRANSIENT_COOLDOWN_MS,
                    keepEnabled = true,
                    errorMessage = safeMsg,
                    usedAt = now
                )
            }
            // Never disable or penalize a valid key for model-specific 404/400/permission errors
            AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.UNSUPPORTED_OPERATION, AiErrorKind.PERMISSION_RESTRICTED, AiErrorKind.BAD_REQUEST -> Unit
            else -> {
                apiKeyDao.recordFailure(
                    id = keyId,
                    consecutiveErrors = nextErrors,
                    quotaExhausted = entity.isQuotaExhausted,
                    cooldownUntilMs = entity.cooldownUntilMs,
                    keepEnabled = entity.isEnabled,
                    errorMessage = safeMsg,
                    usedAt = now
                )
            }
        }
    }

    private fun decryptEntity(entity: ApiKeyEntity): ResolvedApiKey? {
        return try {
            val raw = cipher.decrypt(entity.encryptedKey)
            ResolvedApiKey(
                id = entity.id,
                provider = AiProviderType.fromId(entity.provider),
                label = entity.label,
                rawKey = raw,
                maskedKey = entity.maskedKey,
                customBaseUrl = entity.customBaseUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Strips any accidental key material from error strings before storing or displaying. */
    private fun sanitizeErrorMessage(msg: String): String {
        return msg
            .replace(Regex("AIza[0-9A-Za-z_-]{15,}"), "[REDACTED_KEY]")
            .replace(Regex("sk-[0-9A-Za-z_-]{15,}"), "[REDACTED_KEY]")
            .replace(Regex("gsk_[0-9A-Za-z_-]{15,}"), "[REDACTED_KEY]")
            .take(180)
    }
}
