package com.example.voice.tts

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CloudTtsAudioResult(
    val pcm16Bytes: ByteArray,
    val sampleRateHertz: Int,
    val voiceIdUsed: String,
    val latencyMs: Long
)

data class CloudVoiceFetchResult(
    val voices: List<VoiceProfile>,
    val state: CloudTtsProxyState,
    val message: String
)

/**
 * Secure HTTPS-only client for a user-deployed Google Cloud Text-to-Speech Chirp 3 HD backend proxy.
 *
 * SECURITY DESIGN:
 * - Zero GCP service account JSON or IAM credentials are ever shipped inside the Android APK.
 * - Requires an explicit HTTPS backend proxy URL configured by the user in Voice Studio.
 * - Strictly enforces VoiceCapabilities: never sends unsupported speakingRate, pitch, or SSML
 *   parameters to Chirp 3 HD voices.
 *
 * Expected HTTPS proxy contract:
 * 1) GET  {proxyBaseUrl}/v1/tts/voices[?languageCode=hi-IN]
 *    -> { "voices": [ { "name": "hi-IN-Chirp3-HD-Kore", "displayName": "Kore (Hindi)",
 *                       "languageCodes": ["hi-IN"], "ssmlGender": "FEMALE" } ] }
 * 2) POST {proxyBaseUrl}/v1/tts/synthesize
 *    Body: { "text": "...", "voiceName": "hi-IN-Chirp3-HD-Kore", "languageCode": "hi-IN",
 *            "audioEncoding": "LINEAR16", "sampleRateHertz": 24000 }
 *    -> Either raw WAV/PCM16 bytes (audio/wav or audio/L16) OR JSON { "audioContent": "<base64>", "sampleRateHertz": 24000 }.
 */
class CloudChirpTtsClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build(),
    private val allowLoopbackHttpForTests: Boolean = false
) {

    fun validateProxyBaseUrl(rawUrl: String): Pair<Boolean, String> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return false to "Cloud TTS backend proxy URL is not configured."
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return false to "Invalid proxy URL format."
        val isHttps = parsed.scheme.equals("https", ignoreCase = true)
        val isTestLoopback = allowLoopbackHttpForTests &&
            parsed.scheme.equals("http", ignoreCase = true) &&
            (parsed.host == "localhost" || parsed.host == "127.0.0.1")
        if (!isHttps && !isTestLoopback) {
            return false to "Cloud TTS proxy must use HTTPS for secure voice synthesis."
        }
        return true to trimmed
    }

    suspend fun fetchAvailableVoices(
        proxyBaseUrl: String,
        authToken: String = "",
        languageFilter: String? = null
    ): CloudVoiceFetchResult = withContext(Dispatchers.IO) {
        val (valid, normalizedOrError) = validateProxyBaseUrl(proxyBaseUrl)
        if (!valid) {
            return@withContext CloudVoiceFetchResult(
                voices = emptyList(),
                state = if (proxyBaseUrl.isBlank()) CloudTtsProxyState.NOT_CONFIGURED else CloudTtsProxyState.ERROR,
                message = normalizedOrError
            )
        }

        val endpoint = buildString {
            append(normalizedOrError)
            append("/v1/tts/voices")
            if (!languageFilter.isNullOrBlank()) {
                append("?languageCode=")
                append(VoiceLanguageDetector.normalizeBcp47(languageFilter))
            }
        }

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .get()
            .header("Accept", "application/json")
        if (authToken.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${authToken.trim()}")
        }

        try {
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext CloudVoiceFetchResult(
                        voices = emptyList(),
                        state = CloudTtsProxyState.ERROR,
                        message = "Cloud TTS proxy returned HTTP ${response.code}."
                    )
                }
                val voices = parseVoicesJson(bodyStr)
                if (voices.isEmpty()) {
                    CloudVoiceFetchResult(
                        voices = emptyList(),
                        state = CloudTtsProxyState.ERROR,
                        message = "Cloud TTS proxy responded without any usable voices."
                    )
                } else {
                    CloudVoiceFetchResult(
                        voices = voices,
                        state = CloudTtsProxyState.READY,
                        message = "Loaded ${voices.size} live Chirp 3 HD neural voices from HTTPS proxy."
                    )
                }
            }
        } catch (e: IOException) {
            CloudVoiceFetchResult(
                voices = emptyList(),
                state = CloudTtsProxyState.OFFLINE,
                message = "Could not reach Cloud TTS proxy (${e.localizedMessage ?: "network error"})."
            )
        } catch (e: Exception) {
            CloudVoiceFetchResult(
                voices = emptyList(),
                state = CloudTtsProxyState.ERROR,
                message = "Cloud TTS voice discovery error: ${e.localizedMessage ?: "unexpected response"}."
            )
        }
    }

    /**
     * Builds the exact JSON payload sent to the backend proxy, strictly respecting VoiceCapabilities.
     * Exposed internally for unit tests to verify Chirp 3 HD never receives unsupported pitch/rate/SSML fields.
     */
    fun buildSynthesizePayload(
        text: String,
        voiceName: String,
        languageCode: String,
        capabilities: VoiceCapabilities,
        speakingRate: Float = 1.0f,
        sampleRateHertz: Int = 24000
    ): JSONObject {
        val normalizedLang = VoiceLanguageDetector.normalizeBcp47(languageCode)
        val payload = JSONObject().apply {
            put("text", text)
            put("voiceName", voiceName)
            put("languageCode", normalizedLang)
            put("audioEncoding", "LINEAR16")
            put("sampleRateHertz", sampleRateHertz)
            // Strict capability guard: NEVER send unsupported speakingRate/pitch/ssml to Chirp 3 HD!
            if (capabilities.supportsSpeakingRate) {
                put("speakingRate", speakingRate.coerceIn(0.6f, 1.6f).toDouble())
            }
        }
        return payload
    }

    suspend fun synthesize(
        proxyBaseUrl: String,
        authToken: String = "",
        text: String,
        voiceName: String,
        languageCode: String,
        capabilities: VoiceCapabilities = VoiceCapabilities.CHIRP3_HD,
        speakingRate: Float = 1.0f
    ): Result<CloudTtsAudioResult> = withContext(Dispatchers.IO) {
        val (valid, normalizedOrError) = validateProxyBaseUrl(proxyBaseUrl)
        if (!valid) {
            return@withContext Result.failure(IllegalStateException(normalizedOrError))
        }
        if (text.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Cannot synthesize empty text."))
        }

        val startMs = System.currentTimeMillis()
        val payload = buildSynthesizePayload(
            text = text,
            voiceName = voiceName,
            languageCode = languageCode,
            capabilities = capabilities,
            speakingRate = speakingRate
        )

        val requestBuilder = Request.Builder()
            .url("$normalizedOrError/v1/tts/synthesize")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Accept", "application/json, audio/wav, audio/L16")
        if (authToken.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${authToken.trim()}")
        }

        try {
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IOException("Cloud TTS synthesis failed with HTTP ${response.code}")
                    )
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                val rawBytes = response.body?.bytes()
                    ?: return@withContext Result.failure(IOException("Empty audio payload from Cloud TTS proxy."))

                val (pcmBytes, sampleRate) = if (contentType.contains("application/json")) {
                    val json = JSONObject(String(rawBytes, Charsets.UTF_8))
                    val b64 = json.optString("audioContent", "")
                    if (b64.isBlank()) {
                        return@withContext Result.failure(IOException("Missing audioContent in Cloud TTS response."))
                    }
                    val decoded = decodeBase64Flexible(b64)
                    val sr = json.optInt("sampleRateHertz", 24000).coerceIn(8000, 48000)
                    stripWavHeaderIfPresent(decoded, sr)
                } else {
                    stripWavHeaderIfPresent(rawBytes, 24000)
                }

                if (pcmBytes.isEmpty()) {
                    return@withContext Result.failure(IOException("Decoded Cloud TTS audio was empty."))
                }

                Result.success(
                    CloudTtsAudioResult(
                        pcm16Bytes = pcmBytes,
                        sampleRateHertz = sampleRate,
                        voiceIdUsed = voiceName,
                        latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal fun parseVoicesJson(rawJson: String): List<VoiceProfile> {
        if (rawJson.isBlank()) return emptyList()
        val root = JSONObject(rawJson)
        val array = root.optJSONArray("voices") ?: JSONArray()
        val results = mutableListOf<VoiceProfile>()

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val name = item.optString("name", "").trim()
            if (name.isEmpty()) continue

            val langCodes = item.optJSONArray("languageCodes")
            val primaryLang = if (langCodes != null && langCodes.length() > 0) {
                VoiceLanguageDetector.normalizeBcp47(langCodes.optString(0))
            } else {
                VoiceLanguageDetector.normalizeBcp47(item.optString("languageCode", "en-IN"))
            }

            val genderStr = item.optString("ssmlGender", item.optString("gender", "FEMALE"))
            val gender = VoiceGender.fromId(genderStr)
            val isChirp3 = name.contains("Chirp3", ignoreCase = true) ||
                name.contains("Chirp-HD", ignoreCase = true)

            val friendlyShort = item.optString("displayName", "").ifBlank {
                val suffix = name.substringAfterLast('-')
                "$suffix (${VoiceLanguageDetector.languageLabelFor(primaryLang)})"
            }

            val caps = if (isChirp3) {
                VoiceCapabilities.CHIRP3_HD
            } else {
                VoiceCapabilities(
                    supportsSpeakingRate = item.optBoolean("supportsSpeakingRate", true),
                    supportsPitch = item.optBoolean("supportsPitch", false),
                    supportsSsml = item.optBoolean("supportsSsml", false),
                    supportsStreaming = true,
                    capabilityNote = "Cloud neural voice served via HTTPS proxy."
                )
            }

            results.add(
                VoiceProfile(
                    id = name,
                    displayName = friendlyShort,
                    provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    gender = gender,
                    localeTag = primaryLang,
                    languageLabel = VoiceLanguageDetector.languageLabelFor(primaryLang),
                    qualityTier = if (isChirp3) VoiceQualityTier.CHIRP3_HD_NEURAL else VoiceQualityTier.SYSTEM_HIGH_QUALITY,
                    capabilities = caps,
                    isInstalledLocally = false,
                    isNetworkRequired = true,
                    description = if (isChirp3) "Google Cloud Chirp 3 HD Neural Voice" else "Cloud Neural Voice"
                )
            )
        }
        return results
    }

    private fun decodeBase64Flexible(b64: String): ByteArray {
        return try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                java.util.Base64.getDecoder().decode(b64)
            } else {
                ByteArray(0)
            }
        }
    }

    internal fun stripWavHeaderIfPresent(bytes: ByteArray, defaultSampleRate: Int): Pair<ByteArray, Int> {
        if (bytes.size > 44 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            val sr = ((bytes[24].toInt() and 0xFF)) or
                ((bytes[25].toInt() and 0xFF) shl 8) or
                ((bytes[26].toInt() and 0xFF) shl 16) or
                ((bytes[27].toInt() and 0xFF) shl 24)
            val validSr = if (sr in 8000..48000) sr else defaultSampleRate
            return bytes.copyOfRange(44, bytes.size) to validSr
        }
        return bytes to defaultSampleRate
    }
}
