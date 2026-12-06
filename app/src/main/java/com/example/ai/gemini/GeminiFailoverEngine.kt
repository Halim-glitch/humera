package com.example.ai.gemini

import android.util.Log
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.keymanager.ResolvedApiKey
import com.example.ai.provider.AiCompletionResult
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiProviderClient
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.FailoverStage
import com.example.ai.provider.FailoverStatusUpdate
import com.example.ai.provider.GeminiOperationType
import com.example.ai.provider.GeminiResponseMetadata
import com.example.domain.models.HumeraSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlin.random.Random

private const val TAG = "GeminiFailoverEngine"

/**
 * Intelligent multi-model + multi-key Gemini Failover Engine.
 *
 * - Dynamically discovers compatible live models per key via [GeminiModelRegistry]
 * - Ranks candidates from configured primary -> preferred priority -> remaining live API models
 * - Automatically fails over across 3+ models and multiple healthy API keys until a valid response
 *   completes or all eligible candidates are exhausted
 * - Avoids retrying project/model-exhausted models across sibling keys in the same Google project
 * - Never disables valid keys for model-specific 404/400/403-permission errors
 * - Clears partial streaming buffers before attempting a fallback candidate so two model outputs
 *   are never concatenated
 * - Strictly preserves cooperative coroutine cancellation and bounded retries with jitter
 */
class GeminiFailoverEngine(
    private val keyManager: ApiKeyManager,
    private val modelRegistry: GeminiModelRegistry,
    private val healthManager: GeminiModelHealthManager,
    private val pageFetcher: suspend (apiKey: String, customBaseUrl: String?, pageToken: String?) -> GeminiModelsPage,
    private val backoffDelayMs: suspend (Long) -> Unit = { delay(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    data class CandidateAttempt(
        val key: ResolvedApiKey,
        val modelId: String
    )

    suspend fun execute(
        client: AiProviderClient,
        settings: HumeraSettings,
        operation: GeminiOperationType,
        timeoutMs: Long = HumeraModelConfig.PRIMARY_TIMEOUT_MS,
        onStatusUpdate: (FailoverStatusUpdate) -> Unit = {},
        onResetPartial: () -> Unit = {},
        invoke: suspend (client: AiProviderClient, key: ResolvedApiKey, modelId: String) -> AiCompletionResult
    ): AiCompletionResult {
        onStatusUpdate(FailoverStatusUpdate(FailoverStage.CONNECTING, "Connecting..."))

        val eligibleKeys = keyManager.getEligibleKeysForRotation(AiProviderType.GEMINI)
        if (eligibleKeys.isEmpty()) {
            val totalConfigured = keyManager.countAllKeys(AiProviderType.GEMINI)
            val msg = if (totalConfigured == 0) {
                "No Google Gemini API key configured. Open Settings -> AI Engine & Vault to add a key, or use Offline Mode."
            } else {
                "All $totalConfigured Gemini API key(s) are disabled, quota-exhausted, or in cooldown. Review Settings -> AI Engine & Vault."
            }
            onStatusUpdate(FailoverStatusUpdate(FailoverStage.FAILED, msg))
            throw AiProviderException(AiErrorKind.NO_ACTIVE_KEYS, message = msg)
        }

        val ttlMs = settings.modelCacheTtlMinutes.coerceIn(1, 240) * 60_000L
        val preferredPriority = GeminiModelRegistry.parsePriorityList(settings.preferredModelPriority)
        val primaryModel = GeminiModelRegistry.normalizeModelId(settings.selectedModel)
            .ifBlank { AiProviderType.GEMINI.defaultModel }
        val maxAttempts = settings.maxFallbackAttempts.coerceIn(1, 24)
        val baseRateCooldownMs = settings.rateLimitCooldownSeconds.coerceIn(5, 300) * 1000L

        onStatusUpdate(
            FailoverStatusUpdate(
                stage = FailoverStage.CHECKING_MODEL,
                message = "Checking model availability...",
                candidateModelId = primaryModel
            )
        )

        // Build per-key discovered catalogues lazily (cached by TTL)
        val perKeyModels = LinkedHashMap<Long, List<String>>()
        for (key in eligibleKeys) {
            currentCoroutineContext().ensureActive()
            val discovered = try {
                modelRegistry.discoverModelsForKey(
                    keyId = key.id,
                    apiKey = key.rawKey,
                    customBaseUrl = key.customBaseUrl.ifBlank { null },
                    ttlMs = ttlMs,
                    forceRefresh = false,
                    pageFetcher = pageFetcher
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiProviderException) {
                if (e.kind == AiErrorKind.NETWORK_UNAVAILABLE) {
                    onStatusUpdate(FailoverStatusUpdate(FailoverStage.FAILED, e.message))
                    throw e
                }
                if (e.kind == AiErrorKind.INVALID_API_KEY) {
                    keyManager.recordFailure(key.id, AiErrorKind.INVALID_API_KEY, e.message)
                    continue
                }
                modelRegistry.getCachedModelsForKey(key.id, ttlMs = Long.MAX_VALUE).orEmpty()
            } catch (_: Exception) {
                modelRegistry.getCachedModelsForKey(key.id, ttlMs = Long.MAX_VALUE).orEmpty()
            }

            val modelSequence = modelRegistry.buildCandidateModelSequence(
                primaryModel = primaryModel,
                autoSwitchEnabled = settings.autoModelSwitchEnabled,
                preferredPriorityOrder = preferredPriority,
                discoveredModels = discovered,
                operation = operation,
                maxCandidates = maxAttempts
            )
            if (modelSequence.isNotEmpty()) {
                perKeyModels[key.id] = modelSequence
            }
        }

        // Order candidate pairs: model-major across healthy keys, then fallback to remaining models
        val orderedCandidates = buildOrderedCandidateMatrix(eligibleKeys, perKeyModels, maxAttempts)
        if (orderedCandidates.isEmpty()) {
            val msg = "No compatible Gemini models available for ${operation.requiredMethod}."
            onStatusUpdate(FailoverStatusUpdate(FailoverStage.FAILED, msg))
            throw AiProviderException(AiErrorKind.MODEL_UNAVAILABLE, message = msg)
        }

        var lastError: Throwable? = null
        var fallbackReason: String? = null
        var attemptsDone = 0
        val deadKeysInRun = mutableSetOf<Long>()
        val deadModelsInRun = mutableSetOf<String>()
        val projectQuotaModelsInRun = mutableSetOf<String>()
        var previousKeyId: Long? = null
        var previousModelId: String? = null

        for (candidate in orderedCandidates) {
            currentCoroutineContext().ensureActive()
            if (attemptsDone >= maxAttempts) break
            if (candidate.key.id in deadKeysInRun) continue
            if (candidate.modelId in deadModelsInRun) continue
            if (candidate.modelId in projectQuotaModelsInRun) continue
            if (!healthManager.isCandidateHealthy(candidate.key.id, candidate.modelId)) continue

            val isPrimaryAttempt = attemptsDone == 0 && candidate.modelId.equals(primaryModel, ignoreCase = true)
            if (attemptsDone > 0) {
                // Critical: clear any partial text from a failed previous stream before switching
                onResetPartial()
                val stage = if (previousKeyId != null && previousKeyId != candidate.key.id && previousModelId == candidate.modelId) {
                    FailoverStage.SWITCHING_KEY
                } else {
                    FailoverStage.SWITCHING_MODEL
                }
                val switchMsg = if (stage == FailoverStage.SWITCHING_KEY) {
                    "Switching API key (${candidate.key.label})..."
                } else {
                    "${fallbackReason ?: "Primary model unavailable"}. Switching to ${candidate.modelId}..."
                }
                onStatusUpdate(
                    FailoverStatusUpdate(
                        stage = stage,
                        message = switchMsg,
                        candidateModelId = candidate.modelId,
                        keyLabel = candidate.key.label,
                        attemptNumber = attemptsDone + 1,
                        totalCandidates = orderedCandidates.size
                    )
                )
            } else {
                onStatusUpdate(
                    FailoverStatusUpdate(
                        stage = if (isPrimaryAttempt) FailoverStage.TRYING_PRIMARY else FailoverStage.MODEL_AVAILABLE,
                        message = if (isPrimaryAttempt) "Trying primary model (${candidate.modelId})..." else "Using available model (${candidate.modelId})...",
                        candidateModelId = candidate.modelId,
                        keyLabel = candidate.key.label,
                        attemptNumber = 1,
                        totalCandidates = orderedCandidates.size
                    )
                )
            }

            previousKeyId = candidate.key.id
            previousModelId = candidate.modelId

            // Bounded per-candidate retry (max 1 extra retry with exponential backoff + jitter ONLY for 5xx server errors)
            var serverRetries = 0
            while (attemptsDone < maxAttempts) {
                currentCoroutineContext().ensureActive()
                attemptsDone++
                val attemptStart = clockMs()
                onStatusUpdate(
                    FailoverStatusUpdate(
                        stage = FailoverStage.GENERATING,
                        message = "Generating response (${candidate.modelId})...",
                        candidateModelId = candidate.modelId,
                        keyLabel = candidate.key.label,
                        attemptNumber = attemptsDone,
                        totalCandidates = orderedCandidates.size
                    )
                )

                try {
                    val rawResult = withTimeout(timeoutMs) {
                        invoke(client, candidate.key, candidate.modelId)
                    }
                    val elapsed = (clockMs() - attemptStart).coerceAtLeast(1L)
                    val metadata = GeminiResponseMetadata(
                        requestedModelId = candidate.modelId,
                        actualModelVersion = rawResult.actualModelVersion,
                        provider = AiProviderType.GEMINI,
                        apiKeyLabel = candidate.key.label,
                        fallbackReason = fallbackReason,
                        attemptsCount = attemptsDone,
                        latencyMs = elapsed,
                        tokenUsage = rawResult.tokenUsage,
                        succeeded = true,
                        timestampMs = clockMs()
                    )
                    keyManager.recordSuccess(
                        keyId = candidate.key.id,
                        provider = AiProviderType.GEMINI,
                        model = rawResult.actualModelVersion ?: candidate.modelId,
                        promptTokens = rawResult.tokenUsage.promptTokens,
                        completionTokens = rawResult.tokenUsage.completionTokens
                    )
                    healthManager.recordSuccess(candidate.key.id, metadata)

                    onStatusUpdate(
                        FailoverStatusUpdate(
                            stage = FailoverStage.COMPLETED,
                            message = "Successfully answered using: ${metadata.displayActualModelVersion}",
                            candidateModelId = candidate.modelId,
                            keyLabel = candidate.key.label,
                            attemptNumber = attemptsDone,
                            totalCandidates = orderedCandidates.size
                        )
                    )

                    return rawResult.copy(
                        modelUsed = candidate.modelId,
                        keyLabelUsed = candidate.key.label,
                        latencyMs = elapsed,
                        fallbackReason = fallbackReason,
                        attemptsCount = attemptsDone,
                        metadata = metadata
                    )
                } catch (e: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    val timeoutEx = AiProviderException(
                        AiErrorKind.TIMEOUT,
                        message = "Model ${candidate.modelId} timed out after ${timeoutMs}ms.",
                        cause = e
                    )
                    lastError = timeoutEx
                    fallbackReason = "${candidate.modelId} timed out"
                    healthManager.recordFailure(candidate.key.id, candidate.modelId, AiErrorKind.TIMEOUT, timeoutEx.message)
                    keyManager.recordFailure(candidate.key.id, AiErrorKind.TIMEOUT, timeoutEx.message)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AiProviderException) {
                    lastError = e
                    Log.w(TAG, "Attempt #$attemptsDone failed [${candidate.modelId} / ${candidate.key.label}] (${e.kind}): ${e.message}")

                    when (e.kind) {
                        AiErrorKind.NETWORK_UNAVAILABLE -> {
                            onStatusUpdate(FailoverStatusUpdate(FailoverStage.FAILED, e.message))
                            throw e
                        }
                        AiErrorKind.INVALID_API_KEY -> {
                            deadKeysInRun.add(candidate.key.id)
                            keyManager.recordFailure(candidate.key.id, AiErrorKind.INVALID_API_KEY, e.message)
                            fallbackReason = "API key '${candidate.key.label}' rejected"
                            break
                        }
                        AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.UNSUPPORTED_OPERATION -> {
                            // Do NOT disable API key! Skip this model and continue to next compatible model.
                            deadModelsInRun.add(candidate.modelId)
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, e.kind, e.message)
                            fallbackReason = if (e.kind == AiErrorKind.MODEL_NOT_FOUND) {
                                "${candidate.modelId} not found"
                            } else {
                                "${candidate.modelId} unsupported for ${operation.requiredMethod}"
                            }
                            break
                        }
                        AiErrorKind.QUOTA_EXCEEDED -> {
                            healthManager.recordFailure(
                                keyId = candidate.key.id,
                                modelId = candidate.modelId,
                                errorKind = AiErrorKind.QUOTA_EXCEEDED,
                                errorMessage = e.message,
                                isProjectLevelQuota = e.isProjectLevelQuota
                            )
                            if (e.isProjectLevelQuota) {
                                // Avoid hammering the same model on sibling keys belonging to the same Google project
                                projectQuotaModelsInRun.add(candidate.modelId)
                                fallbackReason = "${candidate.modelId} project quota exhausted"
                            } else {
                                keyManager.recordFailure(candidate.key.id, AiErrorKind.QUOTA_EXCEEDED, e.message)
                                fallbackReason = "Key '${candidate.key.label}' quota exhausted"
                            }
                            break
                        }
                        AiErrorKind.RATE_LIMITED -> {
                            healthManager.recordFailure(
                                keyId = candidate.key.id,
                                modelId = candidate.modelId,
                                errorKind = AiErrorKind.RATE_LIMITED,
                                errorMessage = e.message,
                                baseRateLimitCooldownMs = e.retryAfterMs ?: baseRateCooldownMs
                            )
                            keyManager.recordFailure(
                                keyId = candidate.key.id,
                                errorKind = AiErrorKind.RATE_LIMITED,
                                message = e.message,
                                customCooldownMs = e.retryAfterMs ?: baseRateCooldownMs
                            )
                            fallbackReason = "${candidate.modelId} rate limited"
                            break
                        }
                        AiErrorKind.PERMISSION_RESTRICTED -> {
                            // Never disable key for permission/region/billing restrictions on a model
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, e.kind, e.message)
                            fallbackReason = "${candidate.modelId} restricted"
                            break
                        }
                        AiErrorKind.TIMEOUT -> {
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, AiErrorKind.TIMEOUT, e.message)
                            keyManager.recordFailure(candidate.key.id, AiErrorKind.TIMEOUT, e.message)
                            fallbackReason = "${candidate.modelId} timed out"
                            break
                        }
                        AiErrorKind.SERVER_ERROR, AiErrorKind.MODEL_UNAVAILABLE -> {
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, e.kind, e.message)
                            fallbackReason = "${candidate.modelId} temporarily unavailable"
                            if (serverRetries < 1 && attemptsDone < maxAttempts) {
                                serverRetries++
                                val jitter = Random.nextLong(80L, 240L)
                                backoffDelayMs(300L * serverRetries + jitter)
                                onResetPartial()
                                continue
                            }
                            break
                        }
                        AiErrorKind.MALFORMED_RESPONSE -> {
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, e.kind, e.message)
                            fallbackReason = "${candidate.modelId} returned invalid payload"
                            break
                        }
                        AiErrorKind.BAD_REQUEST -> {
                            // Never disable API key on 400 Bad Request; try alternative model once in case of model-specific parameter restriction
                            healthManager.recordFailure(candidate.key.id, candidate.modelId, e.kind, e.message)
                            fallbackReason = "${candidate.modelId} rejected parameters"
                            break
                        }
                        AiErrorKind.NO_ACTIVE_KEYS -> throw e
                    }
                }
            }
        }

        val finalError = lastError as? AiProviderException ?: AiProviderException(
            kind = AiErrorKind.MODEL_UNAVAILABLE,
            message = if (attemptsDone == 0) {
                "All compatible Gemini models are currently in cooldown or marked unavailable. Tap Reset Health in Settings -> Gemini Model Management or wait for cooldown."
            } else {
                "All eligible Gemini models and API keys were exhausted after $attemptsDone attempt(s). ${lastError?.message.orEmpty()}".trim()
            },
            cause = lastError
        )
        onStatusUpdate(FailoverStatusUpdate(FailoverStage.FAILED, finalError.message))
        throw finalError
    }

    /**
     * Builds an intelligent candidate matrix combining healthy models and healthy API keys:
     * - First visits all eligible models in priority order across healthy keys
     * - Prioritizes trying alternative models before exhausting sibling keys on a failing model,
     *   while still allowing multi-key rotation when a key itself fails.
     */
    private fun buildOrderedCandidateMatrix(
        eligibleKeys: List<ResolvedApiKey>,
        perKeyModels: Map<Long, List<String>>,
        maxCandidates: Int
    ): List<CandidateAttempt> {
        val result = ArrayList<CandidateAttempt>()
        val seen = HashSet<String>()

        // Pass 1: Primary key across its full prioritized compatible model sequence,
        // interleaved with sibling keys for the primary model when key-level errors occur
        val allOrderedModels = LinkedHashSet<String>()
        perKeyModels.values.forEach { list -> allOrderedModels.addAll(list) }

        val healthyList = ArrayList<CandidateAttempt>()
        val cooledList = ArrayList<CandidateAttempt>()

        // Model-first across eligible keys ensures if Key 1 fails (401/429), Key 2 immediately gets tried on the preferred model;
        // if Model 1 fails (404/project quota), Model 2/3/4... get tried cleanly!
        for (modelId in allOrderedModels) {
            for (key in eligibleKeys) {
                val allowedForKey = perKeyModels[key.id].orEmpty()
                if (modelId !in allowedForKey) continue
                val pairKey = "${key.id}:$modelId"
                if (!seen.add(pairKey)) continue
                val candidate = CandidateAttempt(key, modelId)
                if (healthManager.isCandidateHealthy(key.id, modelId)) {
                    healthyList.add(candidate)
                } else {
                    cooledList.add(candidate)
                }
            }
        }

        result.addAll(healthyList)
        // Only if zero healthy candidates remain, allow retrying oldest cooled candidates up to cap
        if (result.isEmpty()) {
            result.addAll(cooledList)
        }
        return result.take((maxCandidates * 2).coerceAtLeast(12))
    }
}
