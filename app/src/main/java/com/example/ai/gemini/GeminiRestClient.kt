package com.example.ai.gemini

import android.graphics.Bitmap
import android.util.Base64
import com.example.ai.provider.AiChatRequest
import com.example.ai.provider.AiCompletionResult
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiJsonRequest
import com.example.ai.provider.AiProviderClient
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.AiVisionRequest
import com.example.ai.provider.KeyValidationResult
import com.example.ai.provider.TokenUsage
import com.example.ai.provider.UrlSecurityValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Direct HTTPS REST client for the official Google Gemini Developer API (v1beta).
 * Zero Firebase dependencies — authenticates using the `x-goog-api-key` header, supports paginated
 * live model discovery (`GET /v1beta/models`), SSE streaming, structured JSON, vision, exact
 * `modelVersion` extraction, structured Google API error classification, and immediate OkHttp call
 * cancellation when coroutines cancel.
 */
class GeminiRestClient(
    private val httpClient: OkHttpClient = defaultHttpClient()
) : AiProviderClient {

    override val providerType: AiProviderType = AiProviderType.GEMINI

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        internal fun buildChatPayload(request: AiChatRequest): JSONObject {
            val contents = JSONArray()
            for (turn in request.history) {
                val role = if (turn.role == "user") "user" else "model"
                contents.put(
                    JSONObject().apply {
                        put("role", role)
                        put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
                    }
                )
            }
            contents.put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", request.userMessage)))
                }
            )
            return JSONObject().apply {
                if (request.systemInstruction.isNotBlank()) {
                    put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", request.systemInstruction)))
                    )
                }
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", request.temperature.coerceIn(0f, 2f).toDouble())
                        put("maxOutputTokens", request.maxOutputTokens.coerceIn(64, 8192))
                    }
                )
            }
        }

        internal fun buildJsonPayload(request: AiJsonRequest): JSONObject {
            val contents = JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", request.prompt)))
                }
            )
            return JSONObject().apply {
                if (request.systemInstruction.isNotBlank()) {
                    put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", request.systemInstruction)))
                    )
                }
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject().apply {
                        put("temperature", request.temperature.coerceIn(0f, 1.5f).toDouble())
                        put("maxOutputTokens", request.maxOutputTokens.coerceIn(128, 8192))
                        put("responseMimeType", "application/json")
                    }
                )
            }
        }

        internal data class ParsedGeminiBody(
            val text: String,
            val usage: TokenUsage,
            val actualModelVersion: String?
        )

        internal fun parseGenerateResponseFull(body: String): ParsedGeminiBody {
            val root = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, message = "Gemini returned invalid JSON.", cause = e)
            }
            val text = extractTextFromChunk(root)
            val usage = extractUsageMetadata(root)
            val modelVersion = extractModelVersion(root)
            return ParsedGeminiBody(text = text, usage = usage, actualModelVersion = modelVersion)
        }

        internal fun parseGenerateResponse(body: String): Pair<String, TokenUsage> {
            val parsed = parseGenerateResponseFull(body)
            return parsed.text to parsed.usage
        }

        internal fun extractTextFromChunk(root: JSONObject): String {
            val candidates = root.optJSONArray("candidates") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until candidates.length()) {
                val cand = candidates.optJSONObject(i) ?: continue
                val content = cand.optJSONObject("content") ?: continue
                val parts = content.optJSONArray("parts") ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            return sb.toString()
        }

        internal fun extractUsageMetadata(root: JSONObject): TokenUsage {
            val usage = root.optJSONObject("usageMetadata") ?: return TokenUsage()
            val prompt = usage.optInt("promptTokenCount", 0)
            val completion = usage.optInt("candidatesTokenCount", 0)
            val total = usage.optInt("totalTokenCount", prompt + completion)
            return TokenUsage(promptTokens = prompt, completionTokens = completion, totalTokens = total)
        }

        /**
         * Strictly extracts Google's server-reported `modelVersion` field from Gemini API JSON/SSE payloads.
         * Returns null when absent — never fabricates a version string.
         */
        internal fun extractModelVersion(root: JSONObject): String? {
            return root.optString("modelVersion", "").trim().ifBlank { null }
        }

        /**
         * Parses structured Google API error payloads (`error.code`, `error.status`, `error.message`,
         * `error.details`) to accurately classify failures without mis-disabling healthy API keys.
         */
        internal fun mapHttpError(
            code: Int,
            rawBody: String,
            retryAfterHeader: String? = null
        ): AiProviderException {
            var message = rawBody.take(260).ifBlank { "Unknown Gemini API error" }
            var apiStatus: String? = null
            var detailsText = ""
            var reasonToken = ""

            try {
                val root = JSONObject(rawBody)
                val errObj = root.optJSONObject("error")
                if (errObj != null) {
                    message = errObj.optString("message", message).ifBlank { message }
                    apiStatus = errObj.optString("status", "").trim().ifBlank { null }
                    val detailsArr = errObj.optJSONArray("details")
                    if (detailsArr != null && detailsArr.length() > 0) {
                        detailsText = detailsArr.toString()
                        for (i in 0 until detailsArr.length()) {
                            val d = detailsArr.optJSONObject(i) ?: continue
                            val r = d.optString("reason", "").trim()
                            if (r.isNotEmpty()) {
                                reasonToken = r
                                break
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Non-JSON error body; fall back to HTTP status + raw text
            }

            val lowerMsg = message.lowercase()
            val lowerStatus = apiStatus?.lowercase().orEmpty()
            val lowerDetails = detailsText.lowercase()
            val lowerReason = reasonToken.lowercase()

            val retryAfterMs = retryAfterHeader?.trim()?.toLongOrNull()?.let { it * 1000L }

            val isKeyInvalid = code == 401 ||
                lowerReason == "api_key_invalid" ||
                lowerReason == "api_key_not_found" ||
                "api key not valid" in lowerMsg ||
                "api_key_invalid" in lowerMsg ||
                "invalid api key" in lowerMsg ||
                "api key expired" in lowerMsg ||
                "api key not valid" in lowerDetails

            val isModelNotFound = code == 404 ||
                lowerStatus == "not_found" ||
                ("models/" in lowerMsg && ("not found" in lowerMsg || "is not found" in lowerMsg))

            val isUnsupportedOp = (code == 400 || code == 404) && (
                "not supported for generatecontent" in lowerMsg ||
                    "not supported for streamgeneratecontent" in lowerMsg ||
                    "unsupported" in lowerMsg ||
                    "does not support" in lowerMsg ||
                    "method is not supported" in lowerMsg
                )

            val isProjectQuota = ("quota" in lowerMsg || "quota" in lowerDetails || "quotafailure" in lowerDetails ||
                "limit: 0" in lowerMsg || "daily" in lowerMsg || "per_day" in lowerDetails ||
                "free_tier" in lowerDetails || "generaterequestsperday" in lowerDetails ||
                "resource_exhausted" == lowerStatus && ("quota" in lowerMsg || "exhausted" in lowerMsg))

            val isBillingOrPermission = code == 403 && !isKeyInvalid ||
                lowerStatus == "permission_denied" && !isKeyInvalid ||
                "billing" in lowerMsg ||
                "user location is not supported" in lowerMsg ||
                "country" in lowerMsg && "not supported" in lowerMsg

            val kind = when {
                isKeyInvalid -> AiErrorKind.INVALID_API_KEY
                isUnsupportedOp -> AiErrorKind.UNSUPPORTED_OPERATION
                isModelNotFound -> AiErrorKind.MODEL_NOT_FOUND
                isBillingOrPermission -> AiErrorKind.PERMISSION_RESTRICTED
                code == 429 && isProjectQuota -> AiErrorKind.QUOTA_EXCEEDED
                code == 429 || lowerStatus == "resource_exhausted" -> AiErrorKind.RATE_LIMITED
                code == 503 || lowerStatus == "unavailable" || "overloaded" in lowerMsg -> AiErrorKind.MODEL_UNAVAILABLE
                code == 408 || code == 504 || lowerStatus == "deadline_exceeded" -> AiErrorKind.TIMEOUT
                code in 500..599 -> AiErrorKind.SERVER_ERROR
                else -> AiErrorKind.BAD_REQUEST
            }

            return AiProviderException(
                kind = kind,
                httpCode = code,
                message = "Gemini HTTP $code${apiStatus?.let { " ($it)" } ?: ""}: $message",
                apiStatus = apiStatus,
                errorDetails = detailsText.take(300).ifBlank { null },
                isProjectLevelQuota = (kind == AiErrorKind.QUOTA_EXCEEDED && isProjectQuota),
                retryAfterMs = retryAfterMs
            )
        }
    }

    private fun resolveBaseUrl(customBaseUrl: String?): String {
        val raw = customBaseUrl?.trim().orEmpty().ifBlank { DEFAULT_BASE_URL }
        return UrlSecurityValidator.validateHttpsBaseUrl(raw)
    }

    /**
     * Fetches a single page of live Gemini Developer API models (`GET /v1beta/models`).
     */
    suspend fun listModels(
        apiKey: String,
        customBaseUrl: String? = null,
        pageToken: String? = null,
        pageSize: Int = 100
    ): GeminiModelsPage = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(customBaseUrl)
        val url = buildString {
            append("$baseUrl/v1beta/models?pageSize=${pageSize.coerceIn(1, 200)}")
            if (!pageToken.isNullOrBlank()) {
                append("&pageToken=")
                append(URLEncoder.encode(pageToken, "UTF-8"))
            }
        }
        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .get()
            .build()

        executeCallSafe(httpRequest) { response ->
            val body = response.body?.string().orEmpty()
            GeminiModelRegistry.parseModelsPageJson(body)
        }
    }

    override suspend fun streamChat(
        request: AiChatRequest,
        apiKey: String,
        onPartial: (String) -> Unit
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = GeminiModelRegistry.normalizeModelId(request.model).ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:streamGenerateContent?alt=sse"
        val payload = buildChatPayload(request).toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpRequest) { response ->
            val stream = response.body?.byteStream()
                ?: throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Empty Gemini stream body.")
            val fullBuffer = StringBuilder()
            var latestUsage = TokenUsage()
            var actualModelVersion: String? = null
            var lastEmittedLength = 0

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    currentCoroutineContext().ensureActive()
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isEmpty() || trimmed.startsWith(":") || !trimmed.startsWith("data:")) continue
                    val dataJson = trimmed.removePrefix("data:").trim()
                    if (dataJson.isEmpty() || dataJson == "[DONE]") continue
                    try {
                        val obj = JSONObject(dataJson)
                        val mv = extractModelVersion(obj)
                        if (!mv.isNullOrBlank()) actualModelVersion = mv

                        val delta = extractTextFromChunk(obj)
                        if (delta.isNotEmpty()) {
                            // Guard against duplicate full-chunk replays on SSE endpoints
                            if (fullBuffer.isEmpty() || !fullBuffer.toString().endsWith(delta) || delta.length < 16) {
                                fullBuffer.append(delta)
                            }
                            if (fullBuffer.length > lastEmittedLength) {
                                lastEmittedLength = fullBuffer.length
                                onPartial(fullBuffer.toString())
                            }
                        }
                        val u = extractUsageMetadata(obj)
                        if (u.totalTokens > 0) latestUsage = u
                    } catch (_: Exception) {
                        // Skip malformed SSE keepalive / partial frame gracefully without crashing
                    }
                }
            }

            val finalText = fullBuffer.toString().trim()
            if (finalText.isEmpty()) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, message = "Gemini stream returned empty text.")
            }
            AiCompletionResult(
                text = finalText,
                modelUsed = model,
                provider = AiProviderType.GEMINI,
                tokenUsage = latestUsage,
                actualModelVersion = actualModelVersion,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    override suspend fun generateStructuredJson(
        request: AiJsonRequest,
        apiKey: String
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = GeminiModelRegistry.normalizeModelId(request.model).ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:generateContent"
        val payload = buildJsonPayload(request).toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpRequest) { response ->
            val body = response.body?.string().orEmpty()
            val parsed = parseGenerateResponseFull(body)
            if (parsed.text.isBlank()) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Gemini returned an empty JSON body.")
            }
            AiCompletionResult(
                text = parsed.text.trim(),
                modelUsed = model,
                provider = AiProviderType.GEMINI,
                tokenUsage = parsed.usage,
                actualModelVersion = parsed.actualModelVersion,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    override suspend fun analyzeVision(
        request: AiVisionRequest,
        apiKey: String
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        if (request.bitmap.isRecycled) {
            throw AiProviderException(AiErrorKind.BAD_REQUEST, message = "Bitmap was recycled before vision request.")
        }
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = GeminiModelRegistry.normalizeModelId(request.model).ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:generateContent"

        val baos = ByteArrayOutputStream()
        request.bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val base64Jpeg = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val parts = JSONArray()
            .put(JSONObject().put("text", request.prompt))
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", base64Jpeg)
                )
            )

        val payload = JSONObject().apply {
            if (request.systemInstruction.isNotBlank()) {
                put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", request.systemInstruction)))
                )
            }
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", request.temperature.coerceIn(0f, 1.5f).toDouble())
                    put("maxOutputTokens", request.maxOutputTokens.coerceIn(256, 4096))
                    put("responseMimeType", "application/json")
                }
            )
        }.toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpRequest) { response ->
            val body = response.body?.string().orEmpty()
            val parsed = parseGenerateResponseFull(body)
            if (parsed.text.isBlank()) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Gemini Vision returned empty content.")
            }
            AiCompletionResult(
                text = parsed.text.trim(),
                modelUsed = model,
                provider = AiProviderType.GEMINI,
                tokenUsage = parsed.usage,
                actualModelVersion = parsed.actualModelVersion,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    override suspend fun validateApiKey(
        apiKey: String,
        customBaseUrl: String?
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        try {
            val page = listModels(apiKey = apiKey, customBaseUrl = customBaseUrl, pageSize = 50)
            val usableCount = page.models.count { !GeminiModelRegistry.isExcludedFromTextChat(it.modelId, it.description) }
            KeyValidationResult(
                isValid = true,
                message = "Gemini API key verified ($usableCount chat-capable models discovered).",
                httpCode = 200,
                discoveredModelCount = usableCount
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiProviderException) {
            KeyValidationResult(false, e.message, e.httpCode)
        } catch (e: Exception) {
            KeyValidationResult(false, "Validation failed: ${e.localizedMessage ?: "Network error"}")
        }
    }

    /**
     * Executes an OkHttp request asynchronously with immediate `call.cancel()` when the calling coroutine
     * is cancelled, preventing leaked sockets or zombie streaming requests.
     */
    private suspend fun <T> executeCallSafe(
        request: Request,
        onSuccess: suspend (Response) -> T
    ): T {
        val call = httpClient.newCall(request)
        val response = try {
            awaitResponseCancellable(call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw AiProviderException(AiErrorKind.TIMEOUT, message = "Gemini request timed out.", cause = e)
        } catch (e: UnknownHostException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "No internet connection to Gemini API.", cause = e)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "Network error communicating with Gemini: ${e.localizedMessage}", cause = e)
        }

        return response.use { resp ->
            if (!resp.isSuccessful) {
                val errBody = try {
                    resp.body?.string().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw mapHttpError(resp.code, errBody, resp.header("Retry-After"))
            }
            onSuccess(resp)
        }
    }

    private suspend fun awaitResponseCancellable(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Exception) {
                }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        try {
                            response.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            })
        }
}
