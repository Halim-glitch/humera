package com.example.ai.gemini

import android.graphics.Bitmap
import android.util.Log
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.MemoryItemEntity
import com.example.domain.models.ActionRisk
import com.example.domain.models.HumeraSettings
import com.example.domain.models.PlannedAction
import com.example.domain.models.ScreenAnalysisResult
import com.example.domain.models.TaskPlan
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

private const val TAG = "HumeraAiEngine"

/**
 * Centralized, validated Firebase AI Logic model configuration.
 * Only currently supported Gemini 3.x / 4.x Firebase AI Logic models are permitted.
 */
object HumeraModelConfig {
    const val PRIMARY_MODEL = "gemini-4-hydrogen"
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
    const val ALTERNATE_FLASH_MODEL = "gemini-3.8-flash"

    const val PRIMARY_TIMEOUT_MS = 25_000L
    const val FALLBACK_TIMEOUT_MS = 35_000L

    val SUPPORTED_MODELS: List<String> = listOf(
        PRIMARY_MODEL,
        FALLBACK_MODEL,
        ALTERNATE_FLASH_MODEL
    )

    fun sanitizeModelName(requested: String): String {
        val trimmed = requested.trim()
        return if (trimmed in SUPPORTED_MODELS) trimmed else PRIMARY_MODEL
    }

    fun thinkingLevelForModel(modelName: String): ThinkingLevel {
        return when (sanitizeModelName(modelName)) {
            FALLBACK_MODEL -> ThinkingLevel.MINIMAL
            // gemini-4-hydrogen and gemini-3.8-flash reject MINIMAL with HTTP 400
            else -> ThinkingLevel.LOW
        }
    }
}

class MalformedAiPlanException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Pure, testable failover & transient retry executor preserving cooperative cancellation.
 */
object AiFailoverRunner {
    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
    private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
        "unavailable", "overloaded", "high demand", "resource exhausted",
        "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded"
    )

    fun isTransientFailure(e: Throwable): Boolean {
        if (e is TimeoutCancellationException) return true
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            return isTransientMessage(e.message.orEmpty())
        }
        return false
    }

    fun isTransientMessage(rawMessage: String): Boolean {
        val message = rawMessage.lowercase()
        if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
            return false
        }
        return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
            TRANSIENT_SERVER_ERROR_PHRASES.any { it in message }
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
            Log.w(TAG, "Primary model timed out after ${primaryTimeoutMs}ms; failing over", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!transientChecker(e)) throw e
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model hit transient error (${e.message}); backing off and failing over", e)
            delay(250L)
        }

        currentCoroutineContext().ensureActive()
        return withTimeout(fallbackTimeoutMs) { block(fallback) }
    }
}

/**
 * Strictly validates structured JSON plans returned by Gemini before handing them to TaskOrchestrator.
 */
object TaskPlanValidator {
    val ALLOWED_ACTION_TYPES: Set<String> = setOf(
        "open_app", "search_web", "set_volume", "toggle_flashlight",
        "open_camera", "open_wifi_settings", "open_bluetooth_settings",
        "open_display_settings", "open_sound_settings", "open_location_settings",
        "scroll_down", "scroll_up", "swipe_left", "swipe_right", "press_back", "go_home",
        "open_notifications", "open_quick_settings", "click_element",
        "type_text", "media_play_pause", "media_next", "check_battery",
        "check_storage", "analyze_screen", "send_message_draft", "make_call_confirm"
    )

    private val TARGET_REQUIRED_TYPES: Set<String> = setOf(
        "open_app", "search_web", "click_element", "send_message_draft", "make_call_confirm"
    )

    data class ParsedCommandPlan(
        val taskPlan: TaskPlan,
        val assistantReply: String,
        val detectedLanguage: String
    )

    fun parseCommandPlanJson(
        jsonString: String,
        maxTaskCount: Int = 10
    ): ParsedCommandPlan {
        if (jsonString.isBlank()) {
            throw MalformedAiPlanException("AI planner returned an empty response.")
        }

        val root = try {
            JSONObject(jsonString.trim())
        } catch (e: JSONException) {
            throw MalformedAiPlanException("AI returned malformed JSON task plan.", e)
        }

        val intent = root.optString("intent", "conversation").trim().ifBlank { "conversation" }
        val reply = root.optString("assistant_reply", "").trim()
        val lang = root.optString("detected_language", "EN").trim().uppercase().take(2).ifBlank { "EN" }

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

                val risk = when {
                    type == "send_message_draft" || type == "make_call_confirm" -> ActionRisk.HIGH
                    obj.optString("risk", "low").equals("high", ignoreCase = true) -> ActionRisk.HIGH
                    obj.optString("risk", "low").equals("medium", ignoreCase = true) -> ActionRisk.MEDIUM
                    else -> ActionRisk.LOW
                }

                val label = obj.optString("label", "").trim().ifBlank {
                    "${type.replace('_', ' ').replaceFirstChar { it.uppercase() }} $target".trim()
                }

                rawActions.add(
                    PlannedAction(
                        id = actionId,
                        type = type,
                        target = target,
                        value = value,
                        label = label,
                        dependsOn = deps.distinct(),
                        risk = risk
                    )
                )
            }
        }

        // Remove dangling dependencies referencing non-existent action IDs
        val validIds = rawActions.map { it.id }.toSet()
        val sanitizedActions = rawActions.map { action ->
            action.copy(dependsOn = action.dependsOn.filter { it in validIds })
        }

        if (intent != "conversation" && sanitizedActions.isEmpty() && reply.isBlank()) {
            throw MalformedAiPlanException("AI returned neither executable actions nor a reply.")
        }

        return ParsedCommandPlan(
            taskPlan = TaskPlan(
                taskId = "task_${UUID.randomUUID().toString().take(8)}",
                intent = intent,
                summary = reply,
                actions = sanitizedActions
            ),
            assistantReply = reply,
            detectedLanguage = lang
        )
    }

    fun parseVisionAnalysisJson(jsonString: String): ScreenAnalysisResult {
        if (jsonString.isBlank()) {
            throw MalformedAiPlanException("Vision model returned an empty analysis.")
        }
        val root = try {
            JSONObject(jsonString.trim())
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
        return ScreenAnalysisResult(
            appName = root.optString("app_name", "Current View").ifBlank { "Current View" },
            summary = root.optString("summary", "Visual analysis complete.").ifBlank { "Visual analysis complete." },
            visibleElements = elements,
            suggestedAction = root.optString("suggested_action", ""),
            redactedSensitiveFields = true
        )
    }
}

class HumeraAiEngine {

    private val taskPlanSchema = Schema.obj(
        properties = mapOf(
            "intent" to Schema.string(description = "Primary intent: conversation, single_action, or multi_action"),
            "assistant_reply" to Schema.string(description = "Natural concise spoken reply matching the user's language (English, Hindi, or Bengali)"),
            "detected_language" to Schema.string(description = "Detected language code: EN, HI, or BN"),
            "actions" to Schema.array(
                description = "Ordered list of up to 10 Android actions to execute. Empty list if pure conversation.",
                items = Schema.obj(
                    properties = mapOf(
                        "id" to Schema.string(description = "Unique action id like action_1"),
                        "type" to Schema.enumeration(
                            values = TaskPlanValidator.ALLOWED_ACTION_TYPES.toList(),
                            description = "Supported Android action type"
                        ),
                        "target" to Schema.string(description = "App name, UI element label, search query, or setting name"),
                        "value" to Schema.string(description = "Optional value such as volume percentage (0-100), on/off, or text to type"),
                        "label" to Schema.string(description = "Short human-readable step title"),
                        "depends_on" to Schema.array(items = Schema.string(), description = "Action IDs that must finish before this step"),
                        "risk" to Schema.enumeration(values = listOf("low", "medium", "high"), description = "Risk level; high requires explicit confirmation")
                    ),
                    optionalProperties = listOf("value", "depends_on")
                )
            )
        )
    )

    private val screenVisionSchema = Schema.obj(
        properties = mapOf(
            "app_name" to Schema.string(description = "Identifiable Android app or screen title"),
            "summary" to Schema.string(description = "Clear concise description of what is visible on screen"),
            "visible_elements" to Schema.array(
                items = Schema.string(),
                description = "Key visible buttons, input fields, text items, or dialogs"
            ),
            "suggested_action" to Schema.string(description = "Helpful next action Humera can perform or answer to the user query")
        )
    )

    private fun buildSystemInstruction(
        settings: HumeraSettings,
        memories: List<MemoryItemEntity>
    ): Content {
        val lengthGuidance = when (settings.responseLength) {
            "Concise" -> "Keep replies ultra-brief (1-2 sentences) optimized for fast voice playback."
            "Detailed" -> "Provide thorough, structured explanations while staying clear and conversational."
            else -> "Keep replies clear, natural, and conversational (2-4 sentences unless more detail is needed)."
        }
        val languageGuidance = when (settings.assistantLanguage) {
            "Hindi" -> "Respond primarily in natural Hindi (Devanagari or Hinglish as appropriate)."
            "Bengali" -> "Respond primarily in natural Bengali."
            "English" -> "Respond in natural English."
            else -> "Automatically detect and mirror the user's language (English, Hindi/Hinglish, or Bengali)."
        }
        val memoryBlock = if (settings.memoryEnabled && settings.personalizationEnabled && memories.isNotEmpty()) {
            val formatted = memories.take(12).joinToString("\n") { "- ${it.keyLabel}: ${it.valueText}" }
            "\nUser-approved personalization memory:\n$formatted"
        } else ""
        val userNameNote = if (settings.preferredUserName.isNotBlank()) {
            "\nUser's preferred name: ${settings.preferredUserName}."
        } else ""

        return content {
            text(
                """
                You are Humera, an advanced futuristic Android personal AI operating assistant.
                Be intelligent, warm, concise, and technically honest about Android permissions and capabilities.
                Never pretend an OS-restricted setting was silently changed when Android requires user confirmation.
                $lengthGuidance
                $languageGuidance$userNameNote$memoryBlock
                """.trimIndent()
            )
        }
    }

    private fun createChatModel(
        modelName: String,
        settings: HumeraSettings,
        memories: List<MemoryItemEntity>
    ): GenerativeModel {
        val validModel = HumeraModelConfig.sanitizeModelName(modelName)
        val level = HumeraModelConfig.thinkingLevelForModel(validModel)
        return Firebase.ai.generativeModel(
            modelName = validModel,
            systemInstruction = buildSystemInstruction(settings, memories),
            generationConfig = generationConfig {
                temperature = settings.creativity.coerceIn(0.1f, 1.0f)
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }

    private fun createPlannerModel(modelName: String, maxTasks: Int): GenerativeModel {
        val validModel = HumeraModelConfig.sanitizeModelName(modelName)
        val level = HumeraModelConfig.thinkingLevelForModel(validModel)
        val capped = maxTasks.coerceIn(1, 10)
        return Firebase.ai.generativeModel(
            modelName = validModel,
            systemInstruction = content {
                text(
                    """
                    You are Humera's Android Multi-Command Intent Parser and Task Planner.
                    Analyze the user's natural language request (English, Hindi, Hinglish, or Bengali).
                    If the user is just chatting or asking a general question (not controlling the phone), return intent="conversation", an empty actions array [], and a helpful assistant_reply.
                    If the user asks to perform one or more Android actions, decompose into up to $capped ordered actions using ONLY the allowed action types.
                    Mark UI-dependent steps with depends_on pointing to prerequisite step IDs so UI steps run sequentially and never create cycles.
                    Mark send_message_draft or make_call_confirm as risk="high" so Humera asks for confirmation first.
                    """.trimIndent()
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = taskPlanSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }

    private fun createVisionModel(modelName: String): GenerativeModel {
        val validModel = HumeraModelConfig.sanitizeModelName(modelName)
        val level = HumeraModelConfig.thinkingLevelForModel(validModel)
        return Firebase.ai.generativeModel(
            modelName = validModel,
            systemInstruction = content {
                text(
                    "You are Humera's Vision & Screen Understanding Engine. Analyze the supplied image accurately. Never expose or repeat passwords, OTP codes, or sensitive banking credentials."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = screenVisionSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }

    private val defaultPrimaryPlanner by lazy { createPlannerModel(HumeraModelConfig.PRIMARY_MODEL, 10) }
    private val fallbackPlanner by lazy { createPlannerModel(HumeraModelConfig.FALLBACK_MODEL, 10) }
    private val primaryVisionModel by lazy { createVisionModel(HumeraModelConfig.PRIMARY_MODEL) }
    private val fallbackVisionModel by lazy { createVisionModel(HumeraModelConfig.FALLBACK_MODEL) }

    suspend fun streamConversation(
        userMessage: String,
        historyEntities: List<ConversationMessageEntity>,
        settings: HumeraSettings,
        memories: List<MemoryItemEntity>,
        onPartialResponse: (String) -> Unit
    ): String {
        val primaryName = HumeraModelConfig.sanitizeModelName(settings.selectedModel)
        val primary = createChatModel(primaryName, settings, memories)
        val fallback = createChatModel(HumeraModelConfig.FALLBACK_MODEL, settings, memories)

        val chatHistory = historyEntities
            .filter { it.role == "user" || it.role == "assistant" }
            .takeLast(14)
            .map { msg ->
                val role = if (msg.role == "user") "user" else "model"
                content(role) { text(msg.content) }
            }

        return AiFailoverRunner.executeWithFailover(primary, fallback) { model ->
            val chat = model.startChat(history = chatHistory)
            val buffer = StringBuilder()
            chat.sendMessageStream(userMessage).collect { chunk ->
                val delta = chunk.text
                if (!delta.isNullOrEmpty()) {
                    buffer.append(delta)
                    onPartialResponse(buffer.toString())
                }
            }
            buffer.toString().trim()
        }
    }

    suspend fun planCommand(
        userPrompt: String,
        settings: HumeraSettings,
        knownAppAliases: Map<String, String>
    ): TaskPlanValidator.ParsedCommandPlan {
        val aliasContext = if (knownAppAliases.isNotEmpty()) {
            "\nKnown custom voice app aliases: " +
                knownAppAliases.entries.joinToString(", ") { "${it.key} -> ${it.value}" }
        } else ""
        val plannerPrompt = "User request: $userPrompt$aliasContext"

        val validPrimary = HumeraModelConfig.sanitizeModelName(settings.selectedModel)
        val primary = if (validPrimary == HumeraModelConfig.PRIMARY_MODEL && settings.maxTaskCount == 10) {
            defaultPrimaryPlanner
        } else {
            createPlannerModel(validPrimary, settings.maxTaskCount)
        }

        val jsonString = AiFailoverRunner.executeWithFailover(primary, fallbackPlanner) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(plannerPrompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        return TaskPlanValidator.parseCommandPlanJson(jsonString, settings.maxTaskCount)
    }

    suspend fun analyzeImage(
        bitmap: Bitmap,
        instruction: String,
        accessibilityHierarchyContext: String = ""
    ): ScreenAnalysisResult {
        if (bitmap.isRecycled) {
            throw IllegalArgumentException("Captured image buffer was recycled before analysis.")
        }
        val scaled = scaleBitmapForVision(bitmap)
        val createdCopy = scaled !== bitmap
        try {
            val promptContent = content {
                image(scaled)
                text(
                    buildString {
                        append(instruction)
                        if (accessibilityHierarchyContext.isNotBlank()) {
                            append("\nVisible accessibility UI summary (sensitive fields already redacted):\n")
                            append(accessibilityHierarchyContext.take(1500))
                        }
                    }
                )
            }

            val jsonString = AiFailoverRunner.executeWithFailover(primaryVisionModel, fallbackVisionModel) { model ->
                val buffer = StringBuilder()
                model.generateContentStream(promptContent).collect { chunk ->
                    buffer.append(chunk.text.orEmpty())
                }
                buffer.toString()
            }

            return TaskPlanValidator.parseVisionAnalysisJson(jsonString)
        } finally {
            if (createdCopy && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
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
