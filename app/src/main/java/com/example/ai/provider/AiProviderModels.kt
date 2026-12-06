package com.example.ai.provider

import android.graphics.Bitmap
import java.net.URI

enum class AiProviderType(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val suggestedModels: List<String>
) {
    GEMINI(
        id = "GEMINI",
        displayName = "Google Gemini API",
        defaultBaseUrl = "https://generativelanguage.googleapis.com",
        defaultModel = "gemini-2.5-flash",
        suggestedModels = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite",
            "gemini-4-hydrogen",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-pro",
            "gemini-2.0-flash"
        )
    ),
    GROQ(
        id = "GROQ",
        displayName = "Groq (OpenAI-Compatible)",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModel = "llama-3.3-70b-versatile",
        suggestedModels = listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-8b-instant",
            "meta-llama/llama-4-scout-17b-16e-instruct"
        )
    ),
    OPENAI_COMPATIBLE(
        id = "OPENAI_COMPATIBLE",
        displayName = "OpenAI-Compatible / Proxy",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        suggestedModels = listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "gpt-4.1-mini"
        )
    );

    companion object {
        fun fromId(id: String): AiProviderType =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GEMINI
    }
}

enum class GeminiOperationType(val requiredMethod: String) {
    GENERATE_CONTENT("generateContent"),
    STREAM_GENERATE_CONTENT("streamGenerateContent"),
    VISION_GENERATE_CONTENT("generateContent")
}

enum class AiErrorKind {
    INVALID_API_KEY,
    QUOTA_EXCEEDED,
    RATE_LIMITED,
    MODEL_NOT_FOUND,
    UNSUPPORTED_OPERATION,
    MODEL_UNAVAILABLE,
    PERMISSION_RESTRICTED,
    NETWORK_UNAVAILABLE,
    TIMEOUT,
    BAD_REQUEST,
    SERVER_ERROR,
    MALFORMED_RESPONSE,
    NO_ACTIVE_KEYS
}

class AiProviderException(
    val kind: AiErrorKind,
    val httpCode: Int? = null,
    override val message: String,
    override val cause: Throwable? = null,
    val apiStatus: String? = null,
    val errorDetails: String? = null,
    val isProjectLevelQuota: Boolean = false,
    val retryAfterMs: Long? = null
) : Exception(message, cause)

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = promptTokens + completionTokens
)

data class AiTurn(
    val role: String, // "user" or "assistant"
    val text: String
)

data class AiChatRequest(
    val model: String,
    val systemInstruction: String,
    val history: List<AiTurn>,
    val userMessage: String,
    val temperature: Float = 0.7f,
    val maxOutputTokens: Int = 2048,
    val customBaseUrl: String? = null
)

data class AiJsonRequest(
    val model: String,
    val systemInstruction: String,
    val prompt: String,
    val temperature: Float = 0.2f,
    val maxOutputTokens: Int = 2048,
    val geminiResponseSchemaJson: String? = null,
    val customBaseUrl: String? = null
)

data class AiVisionRequest(
    val model: String,
    val systemInstruction: String,
    val prompt: String,
    val bitmap: Bitmap,
    val temperature: Float = 0.3f,
    val maxOutputTokens: Int = 2048,
    val customBaseUrl: String? = null
)

data class GeminiResponseMetadata(
    val requestedModelId: String = "",
    val actualModelVersion: String? = null,
    val provider: AiProviderType = AiProviderType.GEMINI,
    val apiKeyLabel: String = "",
    val fallbackReason: String? = null,
    val attemptsCount: Int = 1,
    val latencyMs: Long = 0L,
    val tokenUsage: TokenUsage = TokenUsage(),
    val succeeded: Boolean = true,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val displayActualModelVersion: String
        get() = actualModelVersion?.trim().takeUnless { it.isNullOrBlank() }
            ?: "Actual model version unavailable"
}

enum class FailoverStage {
    CONNECTING,
    CHECKING_MODEL,
    MODEL_AVAILABLE,
    TRYING_PRIMARY,
    SWITCHING_MODEL,
    SWITCHING_KEY,
    GENERATING,
    COMPLETED,
    FAILED
}

data class FailoverStatusUpdate(
    val stage: FailoverStage,
    val message: String,
    val candidateModelId: String = "",
    val keyLabel: String = "",
    val attemptNumber: Int = 1,
    val totalCandidates: Int = 1
)

data class AiCompletionResult(
    val text: String,
    val modelUsed: String,
    val provider: AiProviderType,
    val tokenUsage: TokenUsage = TokenUsage(),
    val keyLabelUsed: String = "",
    val actualModelVersion: String? = null,
    val latencyMs: Long = 0L,
    val fallbackReason: String? = null,
    val attemptsCount: Int = 1,
    val metadata: GeminiResponseMetadata = GeminiResponseMetadata(
        requestedModelId = modelUsed,
        actualModelVersion = actualModelVersion,
        provider = provider,
        apiKeyLabel = keyLabelUsed,
        fallbackReason = fallbackReason,
        attemptsCount = attemptsCount,
        latencyMs = latencyMs,
        tokenUsage = tokenUsage,
        succeeded = true
    )
) {
    val displayModelVersion: String
        get() = actualModelVersion?.trim().takeUnless { it.isNullOrBlank() }
            ?: "Actual model version unavailable"
}

data class KeyValidationResult(
    val isValid: Boolean,
    val message: String,
    val httpCode: Int? = null,
    val discoveredModelCount: Int = 0
)

interface AiProviderClient {
    val providerType: AiProviderType

    suspend fun streamChat(
        request: AiChatRequest,
        apiKey: String,
        onPartial: (String) -> Unit
    ): AiCompletionResult

    suspend fun generateStructuredJson(
        request: AiJsonRequest,
        apiKey: String
    ): AiCompletionResult

    suspend fun analyzeVision(
        request: AiVisionRequest,
        apiKey: String
    ): AiCompletionResult

    suspend fun validateApiKey(
        apiKey: String,
        customBaseUrl: String? = null
    ): KeyValidationResult
}

/**
 * Validates custom HTTPS endpoints for OpenAI-compatible and backend-proxy providers.
 * Prevents insecure cleartext HTTP and blocks loopback / private / cloud metadata hosts.
 */
object UrlSecurityValidator {
    private val PRIVATE_IPV4_PREFIXES = listOf(
        "127.", "10.", "169.254.", "192.168.", "0."
    )

    fun validateHttpsBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Provider base URL cannot be empty.")
        }
        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Invalid provider base URL format.", cause = e)
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Only HTTPS endpoints are permitted for AI providers.")
        }
        val host = uri.host?.lowercase().orEmpty()
        if (host.isBlank() || host == "localhost" || host == "::1" || host.endsWith(".local")) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Loopback or local network hosts are not allowed.")
        }
        if (PRIVATE_IPV4_PREFIXES.any { host.startsWith(it) } || is172PrivateRange(host)) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Private or metadata IP ranges are blocked.")
        }
        return trimmed
    }

    private fun is172PrivateRange(host: String): Boolean {
        if (!host.startsWith("172.")) return false
        val parts = host.split('.')
        val second = parts.getOrNull(1)?.toIntOrNull() ?: return false
        return second in 16..31
    }
}
