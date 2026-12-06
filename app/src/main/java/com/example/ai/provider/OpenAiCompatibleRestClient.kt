package com.example.ai.provider

import android.graphics.Bitmap
import android.util.Base64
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
 * Provider client for Groq, OpenAI-compatible REST endpoints, and future secure Backend Proxies.
 * Validates all custom base URLs through [UrlSecurityValidator] before any outbound HTTPS request.
 */
class OpenAiCompatibleRestClient(
    override val providerType: AiProviderType,
    private val httpClient: OkHttpClient = defaultHttpClient()
) : AiProviderClient {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        internal fun parseNonStreamingCompletion(body: String): Pair<String, TokenUsage> {
            val root = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, message = "Provider returned invalid JSON.", cause = e)
            }
            val choices = root.optJSONArray("choices")
            val content = choices?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
                .trim()
            val usageObj = root.optJSONObject("usage")
            val usage = if (usageObj != null) {
                val p = usageObj.optInt("prompt_tokens", 0)
                val c = usageObj.optInt("completion_tokens", 0)
                val t = usageObj.optInt("total_tokens", p + c)
                TokenUsage(p, c, t)
            } else TokenUsage()
            return content to usage
        }

        internal fun mapHttpError(provider: AiProviderType, code: Int, rawBody: String): AiProviderException {
            val msg = try {
                JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty().ifBlank { rawBody.take(240) }
            } catch (_: Exception) {
                rawBody.take(240).ifBlank { "HTTP $code error" }
            }
            val lower = msg.lowercase()
            val kind = when {
                code == 401 || code == 403 -> AiErrorKind.INVALID_API_KEY
                code == 429 && ("quota" in lower || "billing" in lower || "insufficient" in lower) -> AiErrorKind.QUOTA_EXCEEDED
                code == 429 -> AiErrorKind.RATE_LIMITED
                code == 408 || code == 504 -> AiErrorKind.TIMEOUT
                code in 500..599 -> AiErrorKind.SERVER_ERROR
                else -> AiErrorKind.BAD_REQUEST
            }
            return AiProviderException(kind, code, "${provider.displayName} HTTP $code: $msg")
        }
    }

    private fun resolveBaseUrl(customBaseUrl: String?): String {
        val raw = customBaseUrl?.trim().orEmpty().ifBlank { providerType.defaultBaseUrl }
        return UrlSecurityValidator.validateHttpsBaseUrl(raw)
    }

    override suspend fun streamChat(
        request: AiChatRequest,
        apiKey: String,
        onPartial: (String) -> Unit
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = request.model.trim().ifBlank { providerType.defaultModel }
        val messages = JSONArray()
        if (request.systemInstruction.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", request.systemInstruction))
        }
        for (turn in request.history) {
            messages.put(JSONObject().put("role", if (turn.role == "user") "user" else "assistant").put("content", turn.text))
        }
        messages.put(JSONObject().put("role", "user").put("content", request.userMessage))

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", request.temperature.coerceIn(0f, 2f).toDouble())
            put("max_tokens", request.maxOutputTokens.coerceIn(64, 8192))
            put("stream", true)
        }.toString()

        val httpReq = Request.Builder()
            .url("$baseUrl/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Accept", "text/event-stream")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpReq) { response ->
            val stream = response.body?.byteStream()
                ?: throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Empty response stream.")
            val fullBuffer = StringBuilder()
            var usage = TokenUsage()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    currentCoroutineContext().ensureActive()
                    val trimmed = line?.trim().orEmpty()
                    if (!trimmed.startsWith("data:")) continue
                    val data = trimmed.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    try {
                        val obj = JSONObject(data)
                        val delta = obj.optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("delta")
                            ?.optString("content", "")
                            .orEmpty()
                        if (delta.isNotEmpty()) {
                            fullBuffer.append(delta)
                            onPartial(fullBuffer.toString())
                        }
                        val u = obj.optJSONObject("usage")
                        if (u != null) {
                            usage = TokenUsage(
                                promptTokens = u.optInt("prompt_tokens", 0),
                                completionTokens = u.optInt("completion_tokens", 0),
                                totalTokens = u.optInt("total_tokens", 0)
                            )
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            val finalText = fullBuffer.toString().trim()
            if (finalText.isEmpty()) {
                throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, message = "${providerType.displayName} returned empty text.")
            }
            AiCompletionResult(finalText, model, providerType, usage)
        }
    }

    override suspend fun generateStructuredJson(
        request: AiJsonRequest,
        apiKey: String
    ): AiCompletionResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(request.customBaseUrl)
        val model = request.model.trim().ifBlank { providerType.defaultModel }
        val messages = JSONArray()
        if (request.systemInstruction.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", request.systemInstruction))
        }
        messages.put(JSONObject().put("role", "user").put("content", request.prompt))

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", request.temperature.coerceIn(0f, 1.5f).toDouble())
            put("max_tokens", request.maxOutputTokens.coerceIn(128, 8192))
            put("response_format", JSONObject().put("type", "json_object"))
        }.toString()

        val httpReq = Request.Builder()
            .url("$baseUrl/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpReq) { response ->
            val body = response.body?.string().orEmpty()
            val (content, usage) = parseNonStreamingCompletion(body)
            val cleaned = content
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            AiCompletionResult(cleaned, model, providerType, usage)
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
        val model = request.model.trim().ifBlank { providerType.defaultModel }
        val baos = ByteArrayOutputStream()
        request.bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val userContent = JSONArray()
            .put(JSONObject().put("type", "text").put("text", request.prompt))
            .put(
                JSONObject().put("type", "image_url").put(
                    "image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$b64")
                )
            )

        val messages = JSONArray()
        if (request.systemInstruction.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", request.systemInstruction))
        }
        messages.put(JSONObject().put("role", "user").put("content", userContent))

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("temperature", request.temperature.coerceIn(0f, 1.5f).toDouble())
            put("max_tokens", request.maxOutputTokens.coerceIn(256, 4096))
            put("response_format", JSONObject().put("type", "json_object"))
        }.toString()

        val httpReq = Request.Builder()
            .url("$baseUrl/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeCallSafe(httpReq) { response ->
            val body = response.body?.string().orEmpty()
            val (content, usage) = parseNonStreamingCompletion(body)
            val cleaned = content
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            AiCompletionResult(cleaned, model, providerType, usage)
        }
    }

    override suspend fun validateApiKey(
        apiKey: String,
        customBaseUrl: String?
    ): KeyValidationResult = withContext(Dispatchers.IO) {
        try {
            val baseUrl = resolveBaseUrl(customBaseUrl)
            val httpReq = Request.Builder()
                .url("$baseUrl/models")
                .addHeader("Authorization", "Bearer $apiKey")
                .get()
                .build()
            httpClient.newCall(httpReq).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    KeyValidationResult(true, "Verified with ${providerType.displayName}.", response.code)
                } else {
                    val err = mapHttpError(providerType, response.code, body)
                    KeyValidationResult(false, err.message, response.code)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            KeyValidationResult(false, e.localizedMessage ?: "Network error while validating key.")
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
                    val body = response.body?.string().orEmpty()
                    throw mapHttpError(providerType, response.code, body)
                }
                return onSuccess(response)
            }
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: AiProviderException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw AiProviderException(AiErrorKind.TIMEOUT, message = "${providerType.displayName} request timed out.", cause = e)
        } catch (e: UnknownHostException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "No internet connection.", cause = e)
        } catch (e: IOException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "Network I/O error: ${e.localizedMessage}", cause = e)
        }
    }
}
