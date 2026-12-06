package com.example.ai.provider

import android.graphics.Bitmap
import android.util.Base64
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
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Provider client for Groq, OpenAI-compatible REST endpoints, and secure HTTPS Backend Proxies.
 * Validates all custom base URLs through [UrlSecurityValidator] and cancels OkHttp calls on coroutine cancel.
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

        internal data class ParsedOpenAiBody(
            val text: String,
            val usage: TokenUsage,
            val actualModelVersion: String?
        )

        internal fun parseNonStreamingCompletionFull(body: String): ParsedOpenAiBody {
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
            val serverModel = root.optString("model", "").trim().ifBlank { null }
            return ParsedOpenAiBody(content, usage, serverModel)
        }

        internal fun parseNonStreamingCompletion(body: String): Pair<String, TokenUsage> {
            val parsed = parseNonStreamingCompletionFull(body)
            return parsed.text to parsed.usage
        }

        internal fun mapHttpError(provider: AiProviderType, code: Int, rawBody: String): AiProviderException {
            val msg = try {
                JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty().ifBlank { rawBody.take(240) }
            } catch (_: Exception) {
                rawBody.take(240).ifBlank { "HTTP $code error" }
            }
            val lower = msg.lowercase()
            val kind = when {
                code == 401 -> AiErrorKind.INVALID_API_KEY
                code == 403 && ("api key" in lower || "invalid" in lower) -> AiErrorKind.INVALID_API_KEY
                code == 403 -> AiErrorKind.PERMISSION_RESTRICTED
                code == 404 -> AiErrorKind.MODEL_NOT_FOUND
                code == 429 && ("quota" in lower || "billing" in lower || "insufficient" in lower) -> AiErrorKind.QUOTA_EXCEEDED
                code == 429 -> AiErrorKind.RATE_LIMITED
                code == 503 -> AiErrorKind.MODEL_UNAVAILABLE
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

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpReq) { response ->
            val stream = response.body?.byteStream()
                ?: throw AiProviderException(AiErrorKind.MALFORMED_RESPONSE, response.code, "Empty stream response.")
            val fullBuffer = StringBuilder()
            var usage = TokenUsage()
            var serverModel: String? = null

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    currentCoroutineContext().ensureActive()
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isEmpty() || trimmed.startsWith(":") || !trimmed.startsWith("data:")) continue
                    val data = trimmed.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    try {
                        val obj = JSONObject(data)
                        val m = obj.optString("model", "").trim()
                        if (m.isNotEmpty()) serverModel = m
                        val choices = obj.optJSONArray("choices")
                        val delta = choices?.optJSONObject(0)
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
            AiCompletionResult(
                text = finalText,
                modelUsed = model,
                provider = providerType,
                tokenUsage = usage,
                actualModelVersion = serverModel,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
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

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpReq) { response ->
            val body = response.body?.string().orEmpty()
            val parsed = parseNonStreamingCompletionFull(body)
            val cleaned = parsed.text
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            AiCompletionResult(
                text = cleaned,
                modelUsed = model,
                provider = providerType,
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

        val startMs = System.currentTimeMillis()
        executeCallSafe(httpReq) { response ->
            val body = response.body?.string().orEmpty()
            val parsed = parseNonStreamingCompletionFull(body)
            AiCompletionResult(
                text = parsed.text,
                modelUsed = model,
                provider = providerType,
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
            val baseUrl = resolveBaseUrl(customBaseUrl)
            val req = Request.Builder()
                .url("$baseUrl/models")
                .addHeader("Authorization", "Bearer $apiKey")
                .get()
                .build()
            executeCallSafe(req) { response ->
                KeyValidationResult(true, "${providerType.displayName} key verified.", response.code)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiProviderException) {
            KeyValidationResult(false, e.message, e.httpCode)
        } catch (e: Exception) {
            KeyValidationResult(false, "Validation failed: ${e.localizedMessage ?: "Network error"}")
        }
    }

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
            throw AiProviderException(AiErrorKind.TIMEOUT, message = "${providerType.displayName} request timed out.", cause = e)
        } catch (e: UnknownHostException) {
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "No internet connection to ${providerType.displayName}.", cause = e)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw AiProviderException(AiErrorKind.NETWORK_UNAVAILABLE, message = "Network error: ${e.localizedMessage}", cause = e)
        }

        return response.use { resp ->
            if (!resp.isSuccessful) {
                val errBody = try {
                    resp.body?.string().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw mapHttpError(providerType, resp.code, errBody)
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
