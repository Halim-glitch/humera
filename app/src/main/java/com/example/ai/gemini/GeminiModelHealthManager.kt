package com.example.ai.gemini

import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.GeminiResponseMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class ModelHealthRecord(
    val modelId: String,
    val isAvailable: Boolean = true,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastError: String = "",
    val lastErrorKind: AiErrorKind? = null,
    val lastSuccessAtMs: Long = 0L,
    val lastLatencyMs: Long = 0L,
    val cooldownUntilMs: Long = 0L,
    val lastActualModelVersion: String? = null
)

data class GeminiRuntimeTelemetry(
    val activeModelId: String = "",
    val lastSuccessfulModelId: String = "",
    val lastActualModelVersion: String = "Actual model version unavailable",
    val lastApiKeyLabel: String = "",
    val lastFallbackReason: String? = null,
    val lastModelError: String = "",
    val lastSuccessAtMs: Long = 0L,
    val lastLatencyMs: Long = 0L,
    val totalSuccessRequests: Int = 0,
    val totalFailedRequests: Int = 0,
    val modelRecords: List<ModelHealthRecord> = emptyList()
) {
    val availableModelIds: List<String>
        get() = modelRecords.filter { it.isAvailable }.map { it.modelId }

    val unavailableModelIds: List<String>
        get() = modelRecords.filter { !it.isAvailable }.map { it.modelId }
}

/**
 * Tracks per-model health, per-(key, model) failures, project/model-level quota locks,
 * latency, and actual returned Google modelVersion metadata.
 */
class GeminiModelHealthManager(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val NOT_FOUND_COOLDOWN_MS = 30 * 60 * 1000L
        const val PROJECT_QUOTA_COOLDOWN_MS = 10 * 60 * 1000L
        const val SERVER_ERROR_COOLDOWN_MS = 45 * 1000L
    }

    private val modelHealth = ConcurrentHashMap<String, ModelHealthRecord>()
    // Pair<keyId, modelId> -> cooldownUntilMs
    private val keyModelCooldowns = ConcurrentHashMap<String, Long>()
    // modelId -> cooldownUntilMs when project/model-level quota exhaustion is detected
    private val projectModelQuotaLocks = ConcurrentHashMap<String, Long>()

    private val _telemetry = MutableStateFlow(GeminiRuntimeTelemetry())
    val telemetry: StateFlow<GeminiRuntimeTelemetry> = _telemetry.asStateFlow()

    fun isCandidateHealthy(
        keyId: Long,
        modelId: String,
        allowQuotaRetry: Boolean = false
    ): Boolean {
        val now = clockMs()
        val keyModelUntil = keyModelCooldowns["$keyId:$modelId"] ?: 0L
        if (keyModelUntil > now) return false

        if (!allowQuotaRetry) {
            val projectQuotaUntil = projectModelQuotaLocks[modelId] ?: 0L
            if (projectQuotaUntil > now) return false
        }

        val record = modelHealth[modelId]
        if (record != null && !record.isAvailable && record.cooldownUntilMs > now) {
            return false
        }
        return true
    }

    fun isModelProjectQuotaExhausted(modelId: String): Boolean {
        val until = projectModelQuotaLocks[modelId] ?: return false
        return until > clockMs()
    }

    fun recordSuccess(
        keyId: Long,
        metadata: GeminiResponseMetadata
    ) {
        val now = clockMs()
        val modelId = metadata.requestedModelId
        keyModelCooldowns.remove("$keyId:$modelId")
        projectModelQuotaLocks.remove(modelId)

        val prev = modelHealth[modelId] ?: ModelHealthRecord(modelId = modelId)
        modelHealth[modelId] = prev.copy(
            isAvailable = true,
            successCount = prev.successCount + 1,
            consecutiveFailures = 0,
            lastError = "",
            lastErrorKind = null,
            lastSuccessAtMs = now,
            lastLatencyMs = metadata.latencyMs,
            cooldownUntilMs = 0L,
            lastActualModelVersion = metadata.actualModelVersion
        )

        val current = _telemetry.value
        _telemetry.value = current.copy(
            activeModelId = modelId,
            lastSuccessfulModelId = modelId,
            lastActualModelVersion = metadata.displayActualModelVersion,
            lastApiKeyLabel = metadata.apiKeyLabel,
            lastFallbackReason = metadata.fallbackReason,
            lastSuccessAtMs = now,
            lastLatencyMs = metadata.latencyMs,
            totalSuccessRequests = current.totalSuccessRequests + 1,
            modelRecords = sortedRecords()
        )
    }

    fun recordFailure(
        keyId: Long,
        modelId: String,
        errorKind: AiErrorKind,
        errorMessage: String,
        isProjectLevelQuota: Boolean = false,
        baseRateLimitCooldownMs: Long = 30_000L
    ) {
        val now = clockMs()
        val prev = modelHealth[modelId] ?: ModelHealthRecord(modelId = modelId)
        val nextConsecutive = prev.consecutiveFailures + 1

        var modelAvailable = prev.isAvailable
        var modelCooldownUntil = prev.cooldownUntilMs

        when (errorKind) {
            AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.UNSUPPORTED_OPERATION -> {
                modelAvailable = false
                modelCooldownUntil = now + NOT_FOUND_COOLDOWN_MS
                keyModelCooldowns["$keyId:$modelId"] = modelCooldownUntil
            }
            AiErrorKind.QUOTA_EXCEEDED -> {
                val quotaUntil = now + PROJECT_QUOTA_COOLDOWN_MS
                keyModelCooldowns["$keyId:$modelId"] = quotaUntil
                if (isProjectLevelQuota) {
                    // Shared Google Cloud project/model quota: avoid hammering the same model on sibling keys
                    projectModelQuotaLocks[modelId] = quotaUntil
                    modelAvailable = false
                    modelCooldownUntil = quotaUntil
                }
            }
            AiErrorKind.RATE_LIMITED -> {
                val multiplier = 1 shl (nextConsecutive - 1).coerceIn(0, 3)
                val cooldown = (baseRateLimitCooldownMs * multiplier).coerceAtMost(5 * 60 * 1000L)
                keyModelCooldowns["$keyId:$modelId"] = now + cooldown
            }
            AiErrorKind.MODEL_UNAVAILABLE, AiErrorKind.SERVER_ERROR, AiErrorKind.TIMEOUT -> {
                val cooldown = (SERVER_ERROR_COOLDOWN_MS * nextConsecutive).coerceAtMost(3 * 60 * 1000L)
                keyModelCooldowns["$keyId:$modelId"] = now + cooldown
                if (nextConsecutive >= 2) {
                    modelAvailable = false
                    modelCooldownUntil = now + cooldown
                }
            }
            AiErrorKind.PERMISSION_RESTRICTED -> {
                keyModelCooldowns["$keyId:$modelId"] = now + NOT_FOUND_COOLDOWN_MS
            }
            else -> Unit
        }

        modelHealth[modelId] = prev.copy(
            isAvailable = modelAvailable,
            failureCount = prev.failureCount + 1,
            consecutiveFailures = nextConsecutive,
            lastError = errorMessage.take(180),
            lastErrorKind = errorKind,
            cooldownUntilMs = modelCooldownUntil
        )

        val current = _telemetry.value
        _telemetry.value = current.copy(
            lastModelError = "$modelId: ${errorMessage.take(140)}",
            totalFailedRequests = current.totalFailedRequests + 1,
            modelRecords = sortedRecords()
        )
    }

    fun resetAllHealth() {
        modelHealth.clear()
        keyModelCooldowns.clear()
        projectModelQuotaLocks.clear()
        _telemetry.value = GeminiRuntimeTelemetry()
    }

    fun resetKeyHealth(keyId: Long) {
        val prefix = "$keyId:"
        keyModelCooldowns.keys.filter { it.startsWith(prefix) }.forEach { keyModelCooldowns.remove(it) }
        _telemetry.value = _telemetry.value.copy(modelRecords = sortedRecords())
    }

    fun getRecord(modelId: String): ModelHealthRecord? = modelHealth[modelId]

    private fun sortedRecords(): List<ModelHealthRecord> {
        return modelHealth.values.sortedWith(
            compareByDescending<ModelHealthRecord> { it.isAvailable }
                .thenByDescending { it.successCount }
                .thenBy { it.modelId }
        )
    }
}
