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
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Direct HTTPS REST client for the official Google Gemini Developer API (v1beta).
 * Strictly zero Firebase dependencies — authenticates using the `x-goog-api-key` header
 * (never embedding keys in query parameters or logs) and supports SSE streaming, structured JSON,
 * multimodal vision, token usage reporting, and API key validation.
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

        internal fun parseGenerateResponse(body: String): Pair<String, TokenUsage> {
            val root = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, message = "Gemini returned invalid JSON.", cause = e)
            }
            val text = extractTextFromChunk(root)
            val usage = extractUsageMetadata(root)
            return text to usage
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

        internal fun mapHttpError(code: Int, rawBody: String): AiProviderException {
            val msg = extractErrorMessage(rawBody)
            val lower = msg.lowercase()
            val kind = when {
                code == 401 || (code == 403 && ("api key" in lower || "invalid" in lower || "permission" in lower)) ->
                    AiErrorKind.INVALID_API_KEY
                code == 400 && ("api key not valid" in lower || "api_key_invalid" in lower) ->
                    AiErrorKind.INVALID_API_KEY
                code == 429 && ("quota" in lower || "exhausted" in lower || "daily" in lower) ->
                    AiErrorKind.QUOTA_EXCEEDED
                code == 429 -> AiErrorKind.RATE_LIMITED
                code == 408 || code == 504 -> AiErrorKind.TIMEOUT
                code in 500..599 -> AiErrorKind.SERVER_ERROR
                else -> AiErrorKind.BAD_REQUEST
            }
            return AiProviderException(kind = kind, httpCode = code, message = "Gemini HTTP $code: $msg")
        }

        private fun extractErrorMessage(rawBody: String): String {
            return try {
                val root = JSONObject(rawBody)
                root.optJSONObject("error")?.optString("message").orEmpty().ifBlank { rawBody.take(240) }
            } catch (_: Exception) {
                rawBody.take(240).ifBlank { "Unknown Gemini API error" }
            }
        }
    }

    private fun resolveBaseUrl(customBaseUrl: String?): String {
        val raw = customBaseUrl?.trim().orEmpty().ifBlank { DEFAULT_BASE_URL }
        return UrlSecurityValidator.validateHttpsBaseUrl(raw)
    }

    override suspend fun streamChat(
        request: AiChatRequest,
        apiKey: String,
        onPartial: (String) -> Unit
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = request.model.trim().ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:streamGenerateContent?alt=sse"
        val payload = buildChatPayload(request).toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Accept", "text/event-stream")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpRequest) { response ->
            val stream = response.body?.byteStream()
                ?: throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Empty Gemini stream body.")
            val fullBuffer = StringBuilder()
            var latestUsage = TokenUsage()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    currentCoroutineContext().ensureActive()
                    val trimmed = line?.trim().orEmpty()
                    if (!trimmed.startsWith("data:")) continue
                    val dataJson = trimmed.removePrefix("data:").trim()
                    if (dataJson.isEmpty() || dataJson == "[DONE]") continue
                    try {
                        val obj = JSONObject(dataJson)
                        val delta = extractTextFromChunk(obj)
                        if (delta.isNotEmpty()) {
                            fullBuffer.append(delta)
                            onPartial(fullBuffer.toString())
                        }
                        val u = extractUsageMetadata(obj)
                        if (u.totalTokens > 0) latestUsage = u
                    } catch (_: Exception) {
                        // Skip non-JSON SSE keepalive comments gracefully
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
                tokenUsage = latestUsage
            )
        }
    }

    override suspend fun generateStructuredJson(
        request: AiJsonRequest,
        apiKey: String
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = request.model.trim().ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:generateContent"
        val payload = buildJsonPayload(request).toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpRequest) { response ->
            val body = response.body?.string().orEmpty()
            val (text, usage) = parseGenerateResponse(body)
            AiCompletionResult(
                text = stripCodeFences(text),
                modelUsed = model,
                provider = AiProviderType.GEMINI,
                tokenUsage = usage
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
        val model = request.model.trim().ifBlank { AiProviderType.GEMINI.defaultModel }
        val url = "$baseUrl/v1beta/models/$model:generateContent"

        val base64Jpeg = encodeBitmapToJpegBase64(request.bitmap)
        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", base64Jpeg)
                    }
                )
            )
            .put(JSONObject().put("text", request.prompt))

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
                    put("maxOutputTokens", request.maxOutputTokens.coerceIn(256, 8192))
                    put("responseMimeType", "application/json")
                }
            )
        }.toString()

        val httpRequest = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpRequest) { response ->
            val body = response.body?.string().orEmpty()
            val (text, usage) = parseGenerateResponse(body)
            AiCompletionResult(
                text = stripCodeFences(text),
                modelUsed = model,
                provider = AiProviderType.GEMINI,
                tokenUsage = usage
            )
        }
    }

    override suspend fun validateApiKey(
        apiKey: String,
        customBaseUrl: String?
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        try {
            val baseUrl = resolveBaseUrl(customBaseUrl)
            val request = Request.Builder()
                .url("$baseUrl/v1beta/models?pageSize=1")
                .addHeader("x-goog-api-key", apiKey)
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    KeyValidationResult(true, "Verified with Google Gemini API.", response.code)
                } else {
                    val err = mapHttpError(response.code, body)
                    KeyValidationResult(false, err.message, response.code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KeyValidationResult(false, e.localizedMessage ?: "Network error while validating Gemini key.")
        }
    }

    private suspend fun <T> executeCallSafe(
        request: Request,
        onSuccess: suspend (okhttp3.Response) -> T
    ): T {
        val call = httpClient.newCall(request)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string().orEmpty()
                    throw mapHttpError(response.code, errorBody)
                }
                return onSuccess(response)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: AiProviderException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw AiProviderException(AiErrorKind.TIMEOUT, message = "Gemini request timed out.", cause = e)
        } catch (e: UnknownHostException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "No internet connection to Gemini API.", cause = e)
        } catch (e: IOException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "Network I/O error: ${e.localizedMessage}", cause = e)
        }
    }

    private fun encodeBitmapToJpegBase64(bitmap: Bitmap): String {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    }

    private fun stripCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        return trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
    }
}
