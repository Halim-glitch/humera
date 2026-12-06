package com.example.ai.gemini

import android.util.Log
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.GeminiOperationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "GeminiModelRegistry"

data class DiscoveredGeminiModel(
    val modelId: String,
    val rawName: String,
    val displayName: String,
    val description: String = "",
    val version: String = "",
    val inputTokenLimit: Int = 0,
    val outputTokenLimit: Int = 0,
    val supportedGenerationMethods: Set<String> = emptySet(),
    val supportsVision: Boolean = true
) {
    fun supportsOperation(operation: GeminiOperationType): Boolean {
        val hasGenerate = supportedGenerationMethods.any { it.equals("generateContent", ignoreCase = true) }
        val hasStream = supportedGenerationMethods.any { it.equals("streamGenerateContent", ignoreCase = true) }
        return when (operation) {
            GeminiOperationType.GENERATE_CONTENT -> hasGenerate
            // Gemini Developer API streams via :streamGenerateContent for models supporting generateContent or streamGenerateContent
            GeminiOperationType.STREAM_GENERATE_CONTENT -> hasStream || hasGenerate
            GeminiOperationType.VISION_GENERATE_CONTENT -> hasGenerate && supportsVision
        }
    }
}

data class GeminiModelsPage(
    val models: List<DiscoveredGeminiModel>,
    val nextPageToken: String? = null
)

data class KeyModelCacheEntry(
    val keyId: Long,
    val models: List<DiscoveredGeminiModel>,
    val fetchedAtMs: Long
)

data class GeminiCatalogueSnapshot(
    val discoveredModels: List<DiscoveredGeminiModel> = emptyList(),
    val lastRefreshedAtMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val lastDiscoveryError: String? = null
)

/**
 * Dynamic Gemini Developer API model discovery, pagination, capability filtering,
 * per-key TTL caching, and dynamic priority-ordered candidate list generation.
 */
class GeminiModelRegistry(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_PAGINATION_PAGES = 10

        val DEFAULT_PRIORITY_ORDER: List<String> = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-4-hydrogen",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-pro",
            "gemini-2.0-flash"
        )

        private val NON_TEXT_CHAT_TOKENS = listOf(
            "embedding", "aqa", "imagen", "veo", "lyria", "robotics", "native-audio", "tts"
        )

        private val RETIRED_AUTO_FALLBACK_IDS = setOf(
            "gemini-pro",
            "gemini-pro-vision",
            "gemini-1.0-pro",
            "gemini-1.0-pro-vision",
            "gemini-1.0-ultra"
        )

        fun normalizeModelId(raw: String): String {
            return raw.trim().removePrefix("models/").trim()
        }

        fun isValidModelIdFormat(raw: String): Boolean {
            val clean = normalizeModelId(raw)
            if (clean.length < 3 || clean.length > 128) return false
            return clean.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
        }

        fun isExcludedFromTextChat(modelId: String, description: String = ""): Boolean {
            val lowerId = modelId.lowercase()
            if (NON_TEXT_CHAT_TOKENS.any { lowerId.contains(it) }) return true
            val lowerDesc = description.lowercase()
            if (lowerDesc.contains("embedding") && !lowerDesc.contains("generate")) return true
            return false
        }

        fun isRetiredForAutoFallback(modelId: String): Boolean {
            val lower = normalizeModelId(modelId).lowercase()
            return lower in RETIRED_AUTO_FALLBACK_IDS || lower.startsWith("gemini-1.0")
        }

        fun parsePriorityList(csv: String): List<String> {
            val parsed = csv.split(',', '\n', ';')
                .map { normalizeModelId(it) }
                .filter { it.isNotBlank() && isValidModelIdFormat(it) }
                .distinct()
            return if (parsed.isEmpty()) DEFAULT_PRIORITY_ORDER else parsed
        }

        fun parseModelsPageJson(rawJson: String): GeminiModelsPage {
            val root = try {
                JSONObject(rawJson)
            } catch (e: Exception) {
                throw AiProviderException(
                    AiErrorKind.MALFORMED_RESPONSE,
                    message = "Gemini model list endpoint returned invalid JSON.",
                    cause = e
                )
            }
            val arr = root.optJSONArray("models")
            val parsed = mutableListOf<DiscoveredGeminiModel>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawName = obj.optString("name", "").trim()
                    val modelId = normalizeModelId(rawName)
                    if (modelId.isBlank()) continue

                    val methodsArr = obj.optJSONArray("supportedGenerationMethods")
                    val methods = mutableSetOf<String>()
                    if (methodsArr != null) {
                        for (m in 0 until methodsArr.length()) {
                            val method = methodsArr.optString(m, "").trim()
                            if (method.isNotEmpty()) methods.add(method)
                        }
                    }

                    val displayName = obj.optString("displayName", modelId).trim().ifBlank { modelId }
                    val description = obj.optString("description", "").trim()
                    val version = obj.optString("version", "").trim()
                    val inputLimit = obj.optInt("inputTokenLimit", 0)
                    val outputLimit = obj.optInt("outputTokenLimit", 0)

                    // Check explicit input modality metadata if returned, otherwise infer conservatively
                    val modalitiesArr = obj.optJSONArray("supportedInputModalities")
                    val supportsVision = if (modalitiesArr != null && modalitiesArr.length() > 0) {
                        var hasImg = false
                        for (k in 0 until modalitiesArr.length()) {
                            val mod = modalitiesArr.optString(k, "").lowercase()
                            if (mod.contains("image") || mod.contains("multimodal")) {
                                hasImg = true
                                break
                            }
                        }
                        hasImg
                    } else {
                        !isExcludedFromTextChat(modelId, description) &&
                            !modelId.lowercase().contains("text-only") &&
                            !description.lowercase().contains("text-only")
                    }

                    parsed.add(
                        DiscoveredGeminiModel(
                            modelId = modelId,
                            rawName = rawName,
                            displayName = displayName,
                            description = description,
                            version = version,
                            inputTokenLimit = inputLimit,
                            outputTokenLimit = outputLimit,
                            supportedGenerationMethods = methods,
                            supportsVision = supportsVision
                        )
                    )
                }
            }
            val nextPageToken = root.optString("nextPageToken", "").trim().ifBlank { null }
            return GeminiModelsPage(models = parsed, nextPageToken = nextPageToken)
        }
    }

    private val perKeyCache = ConcurrentHashMap<Long, KeyModelCacheEntry>()

    private val _catalogueSnapshot = MutableStateFlow(GeminiCatalogueSnapshot())
    val catalogueSnapshot: StateFlow<GeminiCatalogueSnapshot> = _catalogueSnapshot.asStateFlow()

    fun getCachedModelsForKey(keyId: Long, ttlMs: Long = DEFAULT_CACHE_TTL_MS): List<DiscoveredGeminiModel>? {
        val entry = perKeyCache[keyId] ?: return null
        if (ttlMs > 0L && (clockMs() - entry.fetchedAtMs) > ttlMs) {
            return null
        }
        return entry.models
    }

    fun getAllCachedModels(): List<DiscoveredGeminiModel> {
        return perKeyCache.values
            .flatMap { it.models }
            .distinctBy { it.modelId }
    }

    fun invalidateKeyCache(keyId: Long) {
        perKeyCache.remove(keyId)
        publishSnapshot(lastError = null)
    }

    fun clearAllCache() {
        perKeyCache.clear()
        _catalogueSnapshot.value = GeminiCatalogueSnapshot()
    }

    /**
     * Fetches and caches all paginated models available for [keyId] from
     * GET https://generativelanguage.googleapis.com/v1beta/models.
     */
    suspend fun discoverModelsForKey(
        keyId: Long,
        apiKey: String,
        customBaseUrl: String? = null,
        ttlMs: Long = DEFAULT_CACHE_TTL_MS,
        forceRefresh: Boolean = false,
        pageFetcher: suspend (apiKey: String, customBaseUrl: String?, pageToken: String?) -> GeminiModelsPage
    ): List<DiscoveredGeminiModel> {
        if (!forceRefresh) {
            getCachedModelsForKey(keyId, ttlMs)?.let { return it }
        }

        _catalogueSnapshot.value = _catalogueSnapshot.value.copy(isRefreshing = true, lastDiscoveryError = null)
        return try {
            val collected = LinkedHashMap<String, DiscoveredGeminiModel>()
            var pageToken: String? = null
            var pageCount = 0
            val seenTokens = mutableSetOf<String>()

            while (pageCount < MAX_PAGINATION_PAGES) {
                val page = pageFetcher(apiKey, customBaseUrl, pageToken)
                for (model in page.models) {
                    collected[model.modelId] = model
                }
                pageCount++
                val next = page.nextPageToken
                if (next.isNullOrBlank() || !seenTokens.add(next)) break
                pageToken = next
            }

            val finalModels = collected.values
                .filter { !isExcludedFromTextChat(it.modelId, it.description) }
                .sortedWith(compareBy<DiscoveredGeminiModel> { modelSortRank(it.modelId) }.thenBy { it.modelId })

            val now = clockMs()
            perKeyCache[keyId] = KeyModelCacheEntry(keyId = keyId, models = finalModels, fetchedAtMs = now)
            publishSnapshot(refreshedAtMs = now, lastError = null)
            finalModels
        } catch (e: CancellationException) {
            _catalogueSnapshot.value = _catalogueSnapshot.value.copy(isRefreshing = false)
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Gemini model discovery failed for keyId=$keyId: ${e.message}")
            val cachedFallback = perKeyCache[keyId]?.models.orEmpty()
            _catalogueSnapshot.value = _catalogueSnapshot.value.copy(
                isRefreshing = false,
                lastDiscoveryError = e.message ?: "Unable to fetch Gemini models."
            )
            if (cachedFallback.isNotEmpty()) cachedFallback else throw e
        }
    }

    /**
     * Dynamically builds the ordered sequence of candidate models for [operation]:
     * 1. Configured primary model (validated against live catalogue when available).
     * 2. Preferred priority order intersected with live discovered compatible models.
     * 3. Remaining live discovered compatible models (excluding retired models).
     * 4. If discovery was unavailable (e.g. discovery endpoint error), falls back to prioritized non-retired candidates.
     */
    fun buildCandidateModelSequence(
        primaryModel: String,
        autoSwitchEnabled: Boolean,
        preferredPriorityOrder: List<String>,
        discoveredModels: List<DiscoveredGeminiModel>,
        operation: GeminiOperationType,
        maxCandidates: Int = 10
    ): List<String> {
        val normalizedPrimary = normalizeModelId(primaryModel)
        val compatibleDiscovered = discoveredModels
            .filter { it.supportsOperation(operation) && !isExcludedFromTextChat(it.modelId, it.description) }
        val discoveredById = compatibleDiscovered.associateBy { it.modelId }

        val sequence = LinkedHashSet<String>()

        // 1. Primary model first (if live catalogue exists, only include primary if it is compatible OR custom user-entered)
        if (normalizedPrimary.isNotBlank() && isValidModelIdFormat(normalizedPrimary)) {
            val matchedDiscovered = discoveredModels.firstOrNull { it.modelId.equals(normalizedPrimary, ignoreCase = true) }
            if (matchedDiscovered == null || matchedDiscovered.supportsOperation(operation)) {
                sequence.add(matchedDiscovered?.modelId ?: normalizedPrimary)
            }
        }

        if (!autoSwitchEnabled) {
            return sequence.take(1).ifEmpty {
                compatibleDiscovered.take(1).map { it.modelId }
            }
        }

        val effectivePriority = (preferredPriorityOrder + DEFAULT_PRIORITY_ORDER).distinct()

        if (compatibleDiscovered.isNotEmpty()) {
            // 2. Prioritized models that ACTUALLY exist in live API catalogue
            for (pref in effectivePriority) {
                if (isRetiredForAutoFallback(pref)) continue
                val exact = discoveredById[pref]
                    ?: compatibleDiscovered.firstOrNull { it.modelId.equals(pref, ignoreCase = true) }
                if (exact != null) {
                    sequence.add(exact.modelId)
                }
            }
            // 3. Remaining compatible live models returned by the API (prefer flash/pro/lite chat models)
            for (model in compatibleDiscovered) {
                if (!isRetiredForAutoFallback(model.modelId)) {
                    sequence.add(model.modelId)
                }
            }
        } else {
            // Live catalogue unavailable (network/discovery skipped): use priority list without retired IDs
            for (pref in effectivePriority) {
                if (!isRetiredForAutoFallback(pref) && isValidModelIdFormat(pref)) {
                    sequence.add(pref)
                }
            }
        }

        return sequence.take(maxCandidates.coerceIn(1, 20))
    }

    private fun modelSortRank(modelId: String): Int {
        val idx = DEFAULT_PRIORITY_ORDER.indexOfFirst { it.equals(modelId, ignoreCase = true) }
        if (idx >= 0) return idx
        return when {
            modelId.contains("flash-lite", ignoreCase = true) -> 50
            modelId.contains("flash", ignoreCase = true) -> 40
            modelId.contains("pro", ignoreCase = true) -> 60
            else -> 100
        }
    }

    private fun publishSnapshot(refreshedAtMs: Long = _catalogueSnapshot.value.lastRefreshedAtMs, lastError: String? = null) {
        val merged = getAllCachedModels()
            .sortedWith(compareBy<DiscoveredGeminiModel> { modelSortRank(it.modelId) }.thenBy { it.modelId })
        _catalogueSnapshot.value = GeminiCatalogueSnapshot(
            discoveredModels = merged,
            lastRefreshedAtMs = refreshedAtMs,
            isRefreshing = false,
            lastDiscoveryError = lastError
        )
    }
}
