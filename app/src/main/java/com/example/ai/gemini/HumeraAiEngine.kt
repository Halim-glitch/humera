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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID

private const val TAG = "HumeraAiEngine"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable", "overloaded", "high demand", "resource exhausted",
    "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded"
)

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
                            values = listOf(
                                "open_app", "search_web", "set_volume", "toggle_flashlight",
                                "open_camera", "open_wifi_settings", "open_bluetooth_settings",
                                "open_display_settings", "open_sound_settings", "open_location_settings",
                                "scroll_down", "scroll_up", "press_back", "go_home",
                                "open_notifications", "open_quick_settings", "click_element",
                                "type_text", "media_play_pause", "media_next", "check_battery",
                                "check_storage", "analyze_screen", "send_message_draft", "make_call_confirm"
                            ),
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

    private fun thinkingLevelForModel(modelName: String): ThinkingLevel {
        return when (modelName) {
            "gemini-3.5-flash-lite" -> ThinkingLevel.MINIMAL
            // gemini-4-hydrogen and gemini-3.8-flash reject MINIMAL with HTTP 400
            else -> ThinkingLevel.LOW
        }
    }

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
        val level = thinkingLevelForModel(modelName)
        return Firebase.ai.generativeModel(
            modelName = modelName,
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
        val level = thinkingLevelForModel(modelName)
        return Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    """
                    You are Humera's Android Multi-Command Intent Parser and Task Planner.
                    Analyze the user's natural language request (which may be in English, Hindi, Hinglish, or Bengali).
                    If the user is just chatting or asking a general knowledge question (not controlling the phone), return intent="conversation", an empty actions array [], and a great natural assistant_reply.
                    If the user asks to perform one or more Android actions (opening apps, searching web, adjusting volume, flashlight, camera, scrolling, going back/home, checking battery/storage, analyzing screen, drafting messages, etc.), decompose into up to $maxTasks ordered actions using ONLY the allowed action types.
                    Mark UI-dependent steps with depends_on pointing to prerequisite step IDs so UI taps run sequentially.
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
        val level = thinkingLevelForModel(modelName)
        return Firebase.ai.generativeModel(
            modelName = modelName,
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

    private val defaultPrimaryPlanner by lazy { createPlannerModel("gemini-4-hydrogen", 10) }
    private val fallbackPlanner by lazy { createPlannerModel("gemini-3.5-flash-lite", 10) }
    private val primaryVisionModel by lazy { createVisionModel("gemini-4-hydrogen") }
    private val fallbackVisionModel by lazy { createVisionModel("gemini-3.5-flash-lite") }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback) }
    }

    suspend fun streamConversation(
        userMessage: String,
        historyEntities: List<ConversationMessageEntity>,
        settings: HumeraSettings,
        memories: List<MemoryItemEntity>,
        onPartialResponse: (String) -> Unit
    ): String {
        val primaryName = settings.selectedModel.ifBlank { "gemini-4-hydrogen" }
        val primary = createChatModel(primaryName, settings, memories)
        val fallback = createChatModel("gemini-3.5-flash-lite", settings, memories)

        val chatHistory = historyEntities
            .filter { it.role == "user" || it.role == "assistant" }
            .takeLast(14)
            .map { msg ->
                val role = if (msg.role == "user") "user" else "model"
                content(role) { text(msg.content) }
            }

        return runWithFallback(primary, fallback) { model ->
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

    data class ParsedCommandPlan(
        val taskPlan: TaskPlan,
        val assistantReply: String,
        val detectedLanguage: String
    )

    suspend fun planCommand(
        userPrompt: String,
        settings: HumeraSettings,
        knownAppAliases: Map<String, String>
    ): ParsedCommandPlan {
        val aliasContext = if (knownAppAliases.isNotEmpty()) {
            "\nKnown custom voice app aliases: " +
                knownAppAliases.entries.joinToString(", ") { "${it.key} -> ${it.value}" }
        } else ""
        val plannerPrompt = "User request: $userPrompt$aliasContext"

        val primary = if (settings.selectedModel == "gemini-4-hydrogen" && settings.maxTaskCount == 10) {
            defaultPrimaryPlanner
        } else {
            createPlannerModel(settings.selectedModel, settings.maxTaskCount)
        }

        val jsonString = runWithFallback(primary, fallbackPlanner) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(plannerPrompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("AI planner returned an empty response.")
        }

        val root = JSONObject(jsonString)
        val intent = root.optString("intent", "conversation")
        val reply = root.optString("assistant_reply", "")
        val lang = root.optString("detected_language", "EN").uppercase().take(2)
        val actionsJson = root.optJSONArray("actions")
        val actions = mutableListOf<PlannedAction>()
        if (actionsJson != null) {
            val limit = minOf(actionsJson.length(), settings.maxTaskCount.coerceIn(1, 10))
            for (i in 0 until limit) {
                val obj = actionsJson.getJSONObject(i)
                val depsArray = obj.optJSONArray("depends_on")
                val deps = mutableListOf<String>()
                if (depsArray != null) {
                    for (j in 0 until depsArray.length()) {
                        deps.add(depsArray.getString(j))
                    }
                }
                val risk = when (obj.optString("risk", "low").lowercase()) {
                    "high" -> ActionRisk.HIGH
                    "medium" -> ActionRisk.MEDIUM
                    else -> ActionRisk.LOW
                }
                val type = obj.optString("type", "open_app")
                val target = obj.optString("target", "")
                val value = obj.optString("value", "")
                val label = obj.optString("label", "").ifBlank {
                    "${type.replace('_', ' ').replaceFirstChar { it.uppercase() }} $target".trim()
                }
                actions.add(
                    PlannedAction(
                        id = obj.optString("id", "action_${i + 1}"),
                        type = type,
                        target = target,
                        value = value,
                        label = label,
                        dependsOn = deps,
                        risk = risk
                    )
                )
            }
        }

        return ParsedCommandPlan(
            taskPlan = TaskPlan(
                taskId = "task_${UUID.randomUUID().toString().take(8)}",
                intent = intent,
                summary = reply,
                actions = actions
            ),
            assistantReply = reply,
            detectedLanguage = lang
        )
    }

    suspend fun analyzeImage(
        bitmap: Bitmap,
        instruction: String,
        accessibilityHierarchyContext: String = ""
    ): ScreenAnalysisResult {
        val scaled = scaleBitmapForVision(bitmap)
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

        val jsonString = runWithFallback(primaryVisionModel, fallbackVisionModel) { model ->
            val buffer = StringBuilder()
            model.generateContentStream(promptContent).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("Vision model returned an empty analysis.")
        }

        val root = JSONObject(jsonString)
        val elementsArr = root.optJSONArray("visible_elements")
        val elements = mutableListOf<String>()
        if (elementsArr != null) {
            for (i in 0 until elementsArr.length()) {
                elements.add(elementsArr.getString(i))
            }
        }
        return ScreenAnalysisResult(
            appName = root.optString("app_name", "Current View"),
            summary = root.optString("summary", "Visual analysis complete."),
            visibleElements = elements,
            suggestedAction = root.optString("suggested_action", ""),
            redactedSensitiveFields = true
        )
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
