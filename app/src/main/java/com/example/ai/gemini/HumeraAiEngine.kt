package com.example.ai.gemini

import android.graphics.Bitmap
import android.util.Log
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.keymanager.ResolvedApiKey
import com.example.ai.prompts.HumeraSystemPrompts
import com.example.ai.provider.AiChatRequest
import com.example.ai.provider.AiCompletionResult
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiJsonRequest
import com.example.ai.provider.AiProviderClient
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.AiTurn
import com.example.ai.provider.AiVisionRequest
import com.example.ai.provider.FailoverStatusUpdate
import com.example.ai.provider.GeminiOperationType
import com.example.ai.provider.KeyValidationResult
import com.example.ai.provider.OpenAiCompatibleRestClient
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.MemoryItemEntity
import com.example.domain.models.ActionRisk
import com.example.domain.models.HumeraSettings
import com.example.domain.models.PlannedAction
import com.example.domain.models.ScreenAnalysisResult
import com.example.domain.models.TaskPlan
import com.example.domain.models.UiElementRole
import com.example.domain.models.VisualUiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

private const val TAG = "HumeraAiEngine"

/**
 * Centralized, configurable AI model catalog for direct HTTPS REST providers (Zero Firebase).
 * Never rejects modern Gemini model prefixes (e.g., gemini-3.5-*, gemini-3.8-*, gemini-4-*).
 */
object HumeraModelConfig {
    const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    const val FALLBACK_GEMINI_MODEL = "gemini-2.5-flash-lite"

    const val PRIMARY_TIMEOUT_MS = 30_000L
    const val FALLBACK_TIMEOUT_MS = 40_000L

    val SUPPORTED_MODELS: List<String> = AiProviderType.GEMINI.suggestedModels

    fun modelsForProvider(provider: AiProviderType): List<String> = provider.suggestedModels

    /**
     * Normalizes a user-configured or discovered model ID without blocking valid/new generation
     * prefixes (such as gemini-3.5-*, gemini-3.8-*, gemini-4-hydrogen). Only replaces blank/malformed
     * identifiers or legacy retired v1.0 IDs.
     */
    fun resolveModel(provider: AiProviderType, requested: String): String {
        val clean = GeminiModelRegistry.normalizeModelId(requested)
        if (clean.isEmpty() || !GeminiModelRegistry.isValidModelIdFormat(clean)) {
            return provider.defaultModel
        }
        if (provider == AiProviderType.GEMINI && GeminiModelRegistry.isRetiredForAutoFallback(clean)) {
            return provider.defaultModel
        }
        return clean
    }

    fun fallbackModelFor(provider: AiProviderType, primaryModel: String): String {
        return when (provider) {
            AiProviderType.GEMINI -> if (primaryModel == FALLBACK_GEMINI_MODEL) DEFAULT_GEMINI_MODEL else FALLBACK_GEMINI_MODEL
            AiProviderType.GROQ -> if (primaryModel == "llama-3.1-8b-instant") "llama-3.3-70b-versatile" else "llama-3.1-8b-instant"
            AiProviderType.OPENAI_COMPATIBLE -> provider.defaultModel
        }
    }
}

class MalformedAiPlanException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Pure, testable failover & transient retry runner preserving cooperative coroutine cancellation.
 */
object AiFailoverRunner {
    fun isRotatableKeyError(e: Throwable): Boolean {
        return e is AiProviderException && (
            e.kind == AiErrorKind.QUOTA_EXCEEDED ||
                e.kind == AiErrorKind.RATE_LIMITED ||
                e.kind == AiErrorKind.INVALID_API_KEY
            )
    }

    fun isTransientFailure(e: Throwable): Boolean {
        if (e is TimeoutCancellationException) return true
        if (e is AiProviderException) {
            return e.kind == AiErrorKind.RATE_LIMITED ||
                e.kind == AiErrorKind.QUOTA_EXCEEDED ||
                e.kind == AiErrorKind.MODEL_UNAVAILABLE ||
                e.kind == AiErrorKind.SERVER_ERROR ||
                e.kind == AiErrorKind.TIMEOUT
        }
        return false
    }

    suspend fun <M, T> executeWithFailover(
        primary: M,
        fallback: M,
        primaryTimeoutMs: Long = HumeraModelConfig.PRIMARY_TIMEOUT_MS,
        fallbackTimeoutMs: Long = HumeraModelConfig.FALLBACK_TIMEOUT_MS,
        transientChecker: (Throwable) -> Boolean = ::isTransientFailure,
        block: suspend (M) -> T
    ): T {
        try {
            return withTimeout(primaryTimeoutMs) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary attempt timed out after ${primaryTimeoutMs}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!transientChecker(e)) throw e
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary attempt failed transiently (${e.message}); backing off and failing over", e)
            delay(300L)
        }

        currentCoroutineContext().ensureActive()
        return withTimeout(fallbackTimeoutMs) { block(fallback) }
    }
}

/**
 * Strictly validates structured JSON plans returned by AI providers before handing them to TaskOrchestrator.
 */
object TaskPlanValidator {
    val ALLOWED_ACTION_TYPES: Set<String> = setOf(
        // App navigation & discovery
        "open_app", "close_or_exit_app", "switch_app", "find_app", "search_installed_apps", "search_web",
        // Device & settings controls
        "set_volume", "set_brightness", "toggle_flashlight", "open_camera",
        "open_wifi_settings", "open_bluetooth_settings", "open_display_settings",
        "open_sound_settings", "open_location_settings", "open_app_settings",
        "open_notification_settings", "navigate_to_settings",
        // Lock & supported unlock-resume
        "lock_screen", "unlock_and_resume",
        // Gestures & navigation
        "scroll_down", "scroll_up", "scroll_forward", "scroll_backward",
        "swipe", "swipe_left", "swipe_right", "swipe_up", "swipe_down",
        "press_back", "back", "go_home", "home", "open_recents", "recents",
        "open_notifications", "open_quick_settings",
        // Element interaction & text automation
        "click_element", "long_press_element", "long_click_element",
        "type_text", "set_text", "clear_text", "copy_text", "paste_text",
        "select_text", "focus_element", "press_enter", "send_chat_message",
        // Screen vision, verification & synchronization
        "inspect_screen_elements", "read_screen", "analyze_screen", "take_screenshot",
        "verify_action", "wait_for_ui",
        // Media, telemetry & notifications
        "media_play_pause", "media_next", "media_previous",
        "check_battery", "check_storage", "device_info",
        "read_notifications", "check_time_date", "check_network",
        // Guarded high-risk & clarification actions
        "send_message_draft", "make_call_confirm", "ask_clarification"
    )

    private val TARGET_REQUIRED_TYPES: Set<String> = setOf(
        "open_app", "switch_app", "find_app", "search_installed_apps", "search_web",
        "click_element", "long_press_element", "long_click_element",
        "send_message_draft", "make_call_confirm"
    )

    private val ALWAYS_HIGH_RISK_TYPES: Set<String> = setOf(
        "send_message_draft", "make_call_confirm"
    )

    private val HIGH_RISK_LABEL_KEYWORDS = listOf(
        "pay", "purchase", "buy", "checkout", "transfer", "delete", "remove account",
        "follow", "unfollow", "unsubscribe", "send message", "place call", "confirm order"
    )

    data class ParsedCommandPlan(
        val taskPlan: TaskPlan,
        val assistantReply: String,
        val detectedLanguage: String,
        val clarificationQuestion: String = "",
        val actualModelVersion: String? = null,
        val modelUsed: String = ""
    )

    fun parseCommandPlanJson(
        jsonString: String,
        maxTaskCount: Int = 10
    ): ParsedCommandPlan {
        if (jsonString.isBlank()) {
            throw MalformedAiPlanException("AI planner returned an empty response.")
        }

        val cleaned = extractJsonObject(jsonString)
        val root = try {
            JSONObject(cleaned)
        } catch (e: JSONException) {
            throw MalformedAiPlanException("AI returned malformed JSON task plan.", e)
        }

        val intent = root.optString("intent", "conversation").trim().ifBlank { "conversation" }
        val reply = root.optString("assistant_reply", "").trim()
        val lang = root.optString("detected_language", "EN").trim().uppercase().take(2).ifBlank { "EN" }
        val clarification = root.optString("clarification_question", "").trim()

        val actionsJson = root.optJSONArray("actions")
        val rawActions = mutableListOf<PlannedAction>()
        val seenIds = mutableSetOf<String>()
        val cappedLimit = maxTaskCount.coerceIn(1, 10)

        if (actionsJson != null) {
            val count = minOf(actionsJson.length(), cappedLimit)
            for (i in 0 until count) {
                val obj = actionsJson.optJSONObject(i)
                    ?: throw MalformedAiPlanException("Action at index $i is not a valid JSON object.")

                val type = obj.optString("type", "").trim()
                if (type !in ALLOWED_ACTION_TYPES) {
                    throw MalformedAiPlanException("Unsupported action type \"$type\" in AI plan.")
                }

                val target = obj.optString("target", "").trim()
                val value = obj.optString("value", "").trim()
                if (type in TARGET_REQUIRED_TYPES && target.isBlank() && value.isBlank()) {
                    throw MalformedAiPlanException("Action \"$type\" is missing required target.")
                }

                var actionId = obj.optString("id", "action_${i + 1}").trim().ifBlank { "action_${i + 1}" }
                if (!seenIds.add(actionId)) {
                    actionId = "action_${i + 1}_${seenIds.size}"
                    seenIds.add(actionId)
                }

                val depsArray = obj.optJSONArray("depends_on")
                val deps = mutableListOf<String>()
                if (depsArray != null) {
                    for (j in 0 until depsArray.length()) {
                        val depId = depsArray.optString(j, "").trim()
                        if (depId.isNotEmpty() && depId != actionId) {
                            deps.add(depId)
                        }
                    }
                }

                val label = obj.optString("label", "").trim().ifBlank {
                    "${type.replace('_', ' ').replaceFirstChar { it.uppercase() }} $target".trim()
                }
                val combinedText = "$label $target $value".lowercase()

                val risk = when {
                    type in ALWAYS_HIGH_RISK_TYPES -> ActionRisk.HIGH
                    HIGH_RISK_LABEL_KEYWORDS.any { combinedText.contains(it) } -> ActionRisk.HIGH
                    obj.optString("risk", "low").equals("high", ignoreCase = true) -> ActionRisk.HIGH
                    obj.optString("risk", "low").equals("medium", ignoreCase = true) -> ActionRisk.MEDIUM
                    else -> ActionRisk.LOW
                }

                val permissionReq = obj.optString("permission_required", "").trim().ifBlank {
                    inferPermissionForAction(type)
                }

                rawActions.add(
                    PlannedAction(
                        id = actionId,
                        type = type,
                        target = target,
                        value = value,
                        label = label,
                        dependsOn = deps.distinct(),
                        risk = risk,
                        permissionRequired = permissionReq
                    )
                )
            }
        }

        val validIds = rawActions.map { it.id }.toSet()
        val sanitizedActions = rawActions.map { action ->
            action.copy(dependsOn = action.dependsOn.filter { it in validIds })
        }

        if (intent != "conversation" && intent != "clarification_needed" && sanitizedActions.isEmpty() && reply.isBlank() && clarification.isBlank()) {
            throw MalformedAiPlanException("AI returned neither executable actions nor a reply.")
        }

        return ParsedCommandPlan(
            taskPlan = TaskPlan(
                taskId = "task_${UUID.randomUUID().toString().take(8)}",
                intent = intent,
                summary = reply.ifBlank { clarification },
                actions = sanitizedActions,
                clarificationQuestion = clarification
            ),
            assistantReply = reply.ifBlank { clarification },
            detectedLanguage = lang,
            clarificationQuestion = clarification
        )
    }

    fun parseVisionAnalysisJson(jsonString: String): ScreenAnalysisResult {
        if (jsonString.isBlank()) {
            throw MalformedAiPlanException("Vision model returned an empty analysis.")
        }
        val root = try {
            JSONObject(extractJsonObject(jsonString))
        } catch (e: JSONException) {
            throw MalformedAiPlanException("Vision model returned malformed JSON.", e)
        }
        val elementsArr = root.optJSONArray("visible_elements")
        val elements = mutableListOf<String>()
        if (elementsArr != null) {
            for (i in 0 until elementsArr.length()) {
                val el = elementsArr.optString(i, "").trim()
                if (el.isNotEmpty()) elements.add(el)
            }
        }
        val visualArr = root.optJSONArray("visual_elements")
        val visualElements = mutableListOf<VisualUiElement>()
        if (visualArr != null) {
            for (i in 0 until visualArr.length()) {
                val obj = visualArr.optJSONObject(i) ?: continue
                val label = obj.optString("label", "").trim()
                if (label.isEmpty()) continue
                val roleStr = obj.optString("role", "button").trim().lowercase()
                val role = when (roleStr) {
                    "input", "text_field", "textfield", "edittext" -> UiElementRole.TEXT_FIELD
                    "icon" -> UiElementRole.ICON
                    "tab" -> UiElementRole.TAB
                    "menu" -> UiElementRole.MENU
                    "link" -> UiElementRole.LINK
                    "dialog" -> UiElementRole.DIALOG
                    "list" -> UiElementRole.LIST
                    "checkbox", "switch" -> UiElementRole.CHECKBOX
                    "scrollable" -> UiElementRole.SCROLLABLE
                    else -> UiElementRole.BUTTON
                }
                val box = obj.optJSONArray("box_2d")
                val (normTop, normLeft, normBottom, normRight) = if (box != null && box.length() >= 4) {
                    listOf(
                        box.optInt(0, 0).coerceIn(0, 1000),
                        box.optInt(1, 0).coerceIn(0, 1000),
                        box.optInt(2, 0).coerceIn(0, 1000),
                        box.optInt(3, 0).coerceIn(0, 1000)
                    )
                } else {
                    listOf(0, 0, 0, 0)
                }
                val confidence = obj.optDouble("confidence", 0.75).toFloat().coerceIn(0f, 1f)
                visualElements.add(
                    VisualUiElement(
                        label = label,
                        role = role,
                        visualHint = obj.optString("visual_hint", "").trim(),
                        normalizedLeft = normLeft,
                        normalizedTop = normTop,
                        normalizedRight = normRight,
                        normalizedBottom = normBottom,
                        confidence = confidence
                    )
                )
            }
        }
        return ScreenAnalysisResult(
            appName = root.optString("app_name", "Current View").ifBlank { "Current View" },
            summary = root.optString("summary", "Visual analysis complete.").ifBlank { "Visual analysis complete." },
            visibleElements = elements,
            suggestedAction = root.optString("suggested_action", ""),
            redactedSensitiveFields = true,
            visualElements = visualElements
        )
    }

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        return if (start >= 0 && end > start) trimmed.substring(start, end + 1) else trimmed
    }

    private fun inferPermissionForAction(type: String): String = when (type) {
        "click_element", "long_press_element", "long_click_element",
        "type_text", "set_text", "clear_text", "copy_text", "paste_text",
        "select_text", "focus_element", "press_enter", "send_chat_message",
        "scroll_down", "scroll_up", "scroll_forward", "scroll_backward",
        "swipe", "swipe_left", "swipe_right", "swipe_up", "swipe_down",
        "press_back", "back", "go_home", "home", "open_recents", "recents",
        "close_or_exit_app", "open_notifications", "open_quick_settings",
        "inspect_screen_elements", "read_screen", "verify_action", "wait_for_ui",
        "lock_screen" -> "accessibility"
        "open_camera" -> "camera"
        "set_brightness" -> "write_settings"
        "analyze_screen", "take_screenshot" -> "media_projection"
        else -> "none"
    }
}

/**
 * Centralized AI orchestrator supporting dynamic Gemini model discovery & multi-model failover,
 * Groq, and OpenAI-compatible / Backend Proxy providers with Android Keystore multi-key rotation.
 */
class HumeraAiEngine(
    private val keyManager: ApiKeyManager,
    private val geminiRestClient: GeminiRestClient = GeminiRestClient(),
    private val clients: Map<AiProviderType, AiProviderClient> = mapOf(
        AiProviderType.GEMINI to geminiRestClient,
        AiProviderType.GROQ to OpenAiCompatibleRestClient(AiProviderType.GROQ),
        AiProviderType.OPENAI_COMPATIBLE to OpenAiCompatibleRestClient(AiProviderType.OPENAI_COMPATIBLE)
    ),
    val modelRegistry: GeminiModelRegistry = GeminiModelRegistry(),
    val healthManager: GeminiModelHealthManager = GeminiModelHealthManager()
) {
    private val geminiFailoverEngine = GeminiFailoverEngine(
        keyManager = keyManager,
        modelRegistry = modelRegistry,
        healthManager = healthManager,
        pageFetcher = { apiKey, customBaseUrl, pageToken ->
            geminiRestClient.listModels(apiKey = apiKey, customBaseUrl = customBaseUrl, pageToken = pageToken)
        }
    )

    val geminiCatalogue: StateFlow<GeminiCatalogueSnapshot> = modelRegistry.catalogueSnapshot
    val geminiTelemetry: StateFlow<GeminiRuntimeTelemetry> = healthManager.telemetry

    fun clientFor(provider: AiProviderType): AiProviderClient {
        return clients[provider] ?: throw AiProviderException(
            AiErrorKind.UNSUPPORTED_OPERATION,
            message = "No REST client registered for ${provider.displayName}."
        )
    }

    suspend fun validateStoredKey(keyId: Long): KeyValidationResult {
        val resolved = keyManager.decryptKeyById(keyId)
            ?: return KeyValidationResult(false, "Unable to decrypt stored key.")
        val result = clientFor(resolved.provider).validateApiKey(
            apiKey = resolved.rawKey,
            customBaseUrl = resolved.customBaseUrl.ifBlank { null }
        )
        keyManager.markValidationResult(keyId, result.isValid, result.message)
        if (result.isValid && resolved.provider == AiProviderType.GEMINI) {
            try {
                modelRegistry.discoverModelsForKey(
                    keyId = resolved.id,
                    apiKey = resolved.rawKey,
                    customBaseUrl = resolved.customBaseUrl.ifBlank { null },
                    forceRefresh = true,
                    pageFetcher = { k, base, token -> geminiRestClient.listModels(k, base, token) }
                )
            } catch (_: Exception) {
                // Non-fatal: key validation succeeded even if full pagination hits a transient error
            }
        }
        return result
    }

    /** Manually refreshes live Gemini model catalogue across all enabled Gemini API keys. */
    suspend fun refreshGeminiModels(forceRefresh: Boolean = true): Pair<Int, String> {
        val keys = keyManager.getEligibleKeysForRotation(AiProviderType.GEMINI)
        if (keys.isEmpty()) {
            return 0 to "Add and enable at least one Gemini API key to discover live models."
        }
        var lastError: String? = null
        for (key in keys) {
            try {
                modelRegistry.discoverModelsForKey(
                    keyId = key.id,
                    apiKey = key.rawKey,
                    customBaseUrl = key.customBaseUrl.ifBlank { null },
                    forceRefresh = forceRefresh,
                    pageFetcher = { k, base, token -> geminiRestClient.listModels(k, base, token) }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message
            }
        }
        val count = modelRegistry.getAllCachedModels().size
        return if (count > 0) {
            count to "Discovered $count compatible Gemini model(s) from live API."
        } else {
            0 to (lastError ?: "No compatible Gemini models returned by the API.")
        }
    }

    /** Tests a specific Gemini model ID using active keys and returns exact modelVersion + latency. */
    suspend fun testGeminiModel(modelId: String, settings: HumeraSettings): Pair<Boolean, String> {
        val cleanModel = GeminiModelRegistry.normalizeModelId(modelId)
        if (!GeminiModelRegistry.isValidModelIdFormat(cleanModel)) {
            return false to "Invalid model ID format: \"$modelId\"."
        }
        val keys = keyManager.getEligibleKeysForRotation(AiProviderType.GEMINI)
        if (keys.isEmpty()) {
            return false to "No healthy Gemini API key configured."
        }
        val key = keys.first()
        val start = System.currentTimeMillis()
        return try {
            val res = geminiRestClient.generateStructuredJson(
                request = AiJsonRequest(
                    model = cleanModel,
                    systemInstruction = "Respond with strict JSON: {\"ok\": true}",
                    prompt = "Health ping",
                    temperature = 0.0f,
                    maxOutputTokens = 128,
                    customBaseUrl = key.customBaseUrl.ifBlank { null }
                ),
                apiKey = key.rawKey
            )
            val latency = (System.currentTimeMillis() - start).coerceAtLeast(1L)
            val versionLabel = res.displayModelVersion
            true to "Model $cleanModel responded in ${latency}ms ($versionLabel)."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false to "Test failed for $cleanModel: ${e.message ?: "Request error"}"
        }
    }

    suspend fun streamConversation(
        userMessage: String,
        historyEntities: List<ConversationMessageEntity>,
        settings: HumeraSettings,
        memories: List<MemoryItemEntity>,
        onPartialResponse: (String) -> Unit,
        onResetPartial: () -> Unit = {},
        onStatusUpdate: (FailoverStatusUpdate) -> Unit = {}
    ): AiCompletionResult {
        val provider = AiProviderType.fromId(settings.selectedProvider)
        val systemPrompt = HumeraSystemPrompts.buildConversationSystemPrompt(settings, memories)
        val history = historyEntities
            .filter { it.role == "user" || it.role == "assistant" }
            .takeLast(14)
            .map { AiTurn(role = it.role, text = it.content) }

        if (provider == AiProviderType.GEMINI) {
            return geminiFailoverEngine.execute(
                client = clientFor(AiProviderType.GEMINI),
                settings = settings,
                operation = GeminiOperationType.STREAM_GENERATE_CONTENT,
                onStatusUpdate = onStatusUpdate,
                onResetPartial = onResetPartial
            ) { client, resolvedKey, modelToUse ->
                client.streamChat(
                    request = AiChatRequest(
                        model = modelToUse,
                        systemInstruction = systemPrompt,
                        history = history,
                        userMessage = userMessage,
                        temperature = settings.creativity,
                        maxOutputTokens = settings.maxOutputTokens,
                        customBaseUrl = resolvedKey.customBaseUrl.ifBlank { null }
                    ),
                    apiKey = resolvedKey.rawKey,
                    onPartial = onPartialResponse
                )
            }
        }

        val primaryModel = HumeraModelConfig.resolveModel(provider, settings.selectedModel)
        val fallbackModel = HumeraModelConfig.fallbackModelFor(provider, primaryModel)
        return executeAcrossKeyPool(
            provider = provider,
            primaryModel = primaryModel,
            fallbackModel = fallbackModel,
            onResetPartial = onResetPartial
        ) { client, resolvedKey, modelToUse ->
            val effectiveBaseUrl = resolvedKey.customBaseUrl.ifBlank { settings.customProviderBaseUrl }.ifBlank { null }
            client.streamChat(
                request = AiChatRequest(
                    model = modelToUse,
                    systemInstruction = systemPrompt,
                    history = history,
                    userMessage = userMessage,
                    temperature = settings.creativity,
                    maxOutputTokens = settings.maxOutputTokens,
                    customBaseUrl = effectiveBaseUrl
                ),
                apiKey = resolvedKey.rawKey,
                onPartial = onPartialResponse
            )
        }
    }

    suspend fun planCommand(
        userPrompt: String,
        settings: HumeraSettings,
        knownAppAliases: Map<String, String>,
        onStatusUpdate: (FailoverStatusUpdate) -> Unit = {}
    ): TaskPlanValidator.ParsedCommandPlan {
        val provider = AiProviderType.fromId(settings.selectedProvider)
        val systemPrompt = HumeraSystemPrompts.buildActionPlannerSystemPrompt(
            settings = settings,
            maxTasks = settings.maxTaskCount,
            allowedActionTypes = TaskPlanValidator.ALLOWED_ACTION_TYPES
        )
        val aliasContext = if (knownAppAliases.isNotEmpty()) {
            "\nKnown custom voice app aliases: " +
                knownAppAliases.entries.joinToString(", ") { "${it.key} -> ${it.value}" }
        } else ""
        val prompt = "User request: $userPrompt$aliasContext"

        val result = if (provider == AiProviderType.GEMINI) {
            geminiFailoverEngine.execute(
                client = clientFor(AiProviderType.GEMINI),
                settings = settings,
                operation = GeminiOperationType.GENERATE_CONTENT,
                onStatusUpdate = onStatusUpdate
            ) { client, resolvedKey, modelToUse ->
                client.generateStructuredJson(
                    request = AiJsonRequest(
                        model = modelToUse,
                        systemInstruction = systemPrompt,
                        prompt = prompt,
                        temperature = 0.2f,
                        maxOutputTokens = settings.maxOutputTokens.coerceAtLeast(1024),
                        customBaseUrl = resolvedKey.customBaseUrl.ifBlank { null }
                    ),
                    apiKey = resolvedKey.rawKey
                )
            }
        } else {
            val primaryModel = HumeraModelConfig.resolveModel(provider, settings.selectedModel)
            val fallbackModel = HumeraModelConfig.fallbackModelFor(provider, primaryModel)
            executeAcrossKeyPool(
                provider = provider,
                primaryModel = primaryModel,
                fallbackModel = fallbackModel
            ) { client, resolvedKey, modelToUse ->
                val effectiveBaseUrl = resolvedKey.customBaseUrl.ifBlank { settings.customProviderBaseUrl }.ifBlank { null }
                client.generateStructuredJson(
                    request = AiJsonRequest(
                        model = modelToUse,
                        systemInstruction = systemPrompt,
                        prompt = prompt,
                        temperature = 0.2f,
                        maxOutputTokens = settings.maxOutputTokens.coerceAtLeast(1024),
                        customBaseUrl = effectiveBaseUrl
                    ),
                    apiKey = resolvedKey.rawKey
                )
            }
        }

        return TaskPlanValidator.parseCommandPlanJson(result.text, settings.maxTaskCount).copy(
            actualModelVersion = result.actualModelVersion,
            modelUsed = result.modelUsed
        )
    }

    suspend fun analyzeImage(
        bitmap: Bitmap,
        instruction: String,
        settings: HumeraSettings,
        accessibilityHierarchyContext: String = "",
        onStatusUpdate: (FailoverStatusUpdate) -> Unit = {}
    ): ScreenAnalysisResult {
        if (bitmap.isRecycled) {
            throw IllegalArgumentException("Captured image buffer was recycled before analysis.")
        }
        val provider = AiProviderType.fromId(settings.selectedProvider)
        val scaled = scaleBitmapForVision(bitmap)
        val createdCopy = scaled !== bitmap

        try {
            val fullPrompt = buildString {
                append(instruction)
                if (accessibilityHierarchyContext.isNotBlank()) {
                    append("\nVisible accessibility UI summary (sensitive fields redacted):\n")
                    append(accessibilityHierarchyContext.take(1500))
                }
            }
            val result = if (provider == AiProviderType.GEMINI) {
                geminiFailoverEngine.execute(
                    client = clientFor(AiProviderType.GEMINI),
                    settings = settings,
                    operation = GeminiOperationType.VISION_GENERATE_CONTENT,
                    onStatusUpdate = onStatusUpdate
                ) { client, resolvedKey, modelToUse ->
                    client.analyzeVision(
                        request = AiVisionRequest(
                            model = modelToUse,
                            systemInstruction = HumeraSystemPrompts.buildVisionSystemPrompt(),
                            prompt = fullPrompt,
                            bitmap = scaled,
                            temperature = 0.3f,
                            maxOutputTokens = settings.maxOutputTokens.coerceAtLeast(1024),
                            customBaseUrl = resolvedKey.customBaseUrl.ifBlank { null }
                        ),
                        apiKey = resolvedKey.rawKey
                    )
                }
            } else {
                val primaryModel = HumeraModelConfig.resolveModel(provider, settings.selectedModel)
                val fallbackModel = HumeraModelConfig.fallbackModelFor(provider, primaryModel)
                executeAcrossKeyPool(
                    provider = provider,
                    primaryModel = primaryModel,
                    fallbackModel = fallbackModel
                ) { client, resolvedKey, modelToUse ->
                    val effectiveBaseUrl = resolvedKey.customBaseUrl.ifBlank { settings.customProviderBaseUrl }.ifBlank { null }
                    client.analyzeVision(
                        request = AiVisionRequest(
                            model = modelToUse,
                            systemInstruction = HumeraSystemPrompts.buildVisionSystemPrompt(),
                            prompt = fullPrompt,
                            bitmap = scaled,
                            temperature = 0.3f,
                            maxOutputTokens = settings.maxOutputTokens.coerceAtLeast(1024),
                            customBaseUrl = effectiveBaseUrl
                        ),
                        apiKey = resolvedKey.rawKey
                    )
                }
            }
            return TaskPlanValidator.parseVisionAnalysisJson(result.text)
        } finally {
            if (createdCopy && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Rotates through eligible enabled API keys for [provider] (used by Groq / OpenAI-compatible
     * providers and key-rotation unit tests).
     */
    internal suspend fun executeAcrossKeyPool(
        provider: AiProviderType,
        primaryModel: String,
        fallbackModel: String,
        timeoutMs: Long = HumeraModelConfig.PRIMARY_TIMEOUT_MS,
        onResetPartial: () -> Unit = {},
        invoke: suspend (AiProviderClient, ResolvedApiKey, String) -> AiCompletionResult
    ): AiCompletionResult {
        val client = clientFor(provider)
        val eligibleKeys = keyManager.getEligibleKeysForRotation(provider)
        if (eligibleKeys.isEmpty()) {
            val totalConfigured = keyManager.countAllKeys(provider)
            val msg = if (totalConfigured == 0) {
                "No ${provider.displayName} API key configured. Open Settings -> AI Engine & Vault to add a key, or enable Offline Mode."
            } else {
                "All $totalConfigured ${provider.displayName} API key(s) are currently disabled, quota-exhausted, or in cooldown. Review Settings -> AI Engine & Vault."
            }
            throw AiProviderException(AiErrorKind.NO_ACTIVE_KEYS, message = msg)
        }

        var lastError: Throwable? = null
        val modelsToTry = listOf(primaryModel, fallbackModel).distinct()
        var attemptIndex = 0

        for ((keyIndex, key) in eligibleKeys.withIndex()) {
            currentCoroutineContext().ensureActive()
            var keyFailedPermanentlyOrQuota = false

            for (model in modelsToTry) {
                currentCoroutineContext().ensureActive()
                if (attemptIndex > 0) onResetPartial()
                attemptIndex++
                try {
                    val result = withTimeout(timeoutMs) {
                        invoke(client, key, model)
                    }
                    keyManager.recordSuccess(
                        keyId = key.id,
                        provider = provider,
                        model = result.actualModelVersion ?: result.modelUsed,
                        promptTokens = result.tokenUsage.promptTokens,
                        completionTokens = result.tokenUsage.completionTokens
                    )
                    return result.copy(keyLabelUsed = key.label, attemptsCount = attemptIndex)
                } catch (e: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    lastError = AiProviderException(AiErrorKind.TIMEOUT, message = "AI request timed out on $model.", cause = e)
                    keyManager.recordFailure(key.id, AiErrorKind.TIMEOUT, "Request timed out on $model")
                    delay(250L)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AiProviderException) {
                    lastError = e
                    when (e.kind) {
                        AiErrorKind.QUOTA_EXCEEDED,
                        AiErrorKind.RATE_LIMITED,
                        AiErrorKind.INVALID_API_KEY -> {
                            keyManager.recordFailure(key.id, e.kind, e.message)
                            keyFailedPermanentlyOrQuota = true
                            break
                        }
                        AiErrorKind.NETWORK_UNAVAILABLE -> throw e
                        AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.UNSUPPORTED_OPERATION, AiErrorKind.PERMISSION_RESTRICTED -> {
                            // Do NOT disable key for model-specific error; try next model
                            continue
                        }
                        AiErrorKind.SERVER_ERROR, AiErrorKind.MODEL_UNAVAILABLE, AiErrorKind.TIMEOUT -> {
                            keyManager.recordFailure(key.id, e.kind, e.message)
                            delay((300L * (keyIndex + 1)).coerceAtMost(1500L))
                        }
                        else -> {
                            if (model == modelsToTry.last()) throw e
                        }
                    }
                }
            }

            if (keyFailedPermanentlyOrQuota && keyIndex < eligibleKeys.lastIndex) {
                Log.w(TAG, "Rotating away from key '${key.label}' (${key.maskedKey}) to next healthy key")
                delay(150L)
            }
        }

        throw (lastError ?: AiProviderException(AiErrorKind.SERVER_ERROR, message = "All configured AI keys failed."))
    }

    private fun scaleBitmapForVision(source: Bitmap, maxDimension: Int = 1024): Bitmap {
        val width = source.width
        val height = source.height
        if (width <= maxDimension && height <= maxDimension) return source
        val ratio = maxDimension.toFloat() / maxOf(width, height).toFloat()
        val newW = (width * ratio).toInt().coerceAtLeast(1)
        val newH = (height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, newW, newH, true)
    }
}
