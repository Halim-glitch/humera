package com.example.voice.tts

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class CloudTtsAudioResult(
    val pcm16Bytes: ByteArray,
    val sampleRateHertz: Int,
    val channelCount: Int = 1,
    val voiceIdUsed: String,
    val firstByteLatencyMs: Long,
    val latencyMs: Long,
    val usedStreaming: Boolean = false
)

data class CloudTtsStreamSegment(
    val pcm16Bytes: ByteArray,
    val sampleRateHertz: Int,
    val channelCount: Int,
    val segmentIndex: Int,
    val firstByteLatencyMs: Long,
    val usedStreaming: Boolean
)

data class CloudTtsStreamSummary(
    val voiceIdUsed: String,
    val sampleRateHertz: Int,
    val channelCount: Int,
    val firstByteLatencyMs: Long,
    val totalLatencyMs: Long,
    val totalAudioBytes: Int,
    val segmentCount: Int,
    val usedStreaming: Boolean
)

data class CloudVoiceFetchResult(
    val voices: List<VoiceProfile>,
    val state: CloudTtsProxyState,
    val message: String
)

/**
 * Secure HTTPS-only client for a user-deployed Google Cloud Text-to-Speech Chirp 3 HD backend proxy.
 *
 * SECURITY & ARCHITECTURE:
 * - Zero GCP service account JSON or IAM credentials are ever shipped inside the Android APK.
 * - Uses a pooled, reusable OkHttpClient (HTTP/2 + keep-alive ConnectionPool) to minimize TLS handshakes.
 * - Strictly enforces VoiceCapabilities: NEVER sends unsupported speakingRate, pitch, or SSML to Chirp 3 HD.
 * - Supports genuine progressive audio streaming via POST {proxyBaseUrl}/v1/tts/stream (raw streaming
 *   PCM16/RIFF-WAV or NDJSON/SSE), falling back cleanly to POST {proxyBaseUrl}/v1/tts/synthesize when
 *   a proxy does not expose /stream (and honestly reporting usedStreaming = false).
 * - Replaces naive 44-byte WAV slicing with [RiffWaveParser], properly handling extra RIFF chunks,
 *   stereo channel metadata, and rejecting unsupported Float32/compressed formats cleanly.
 */
class CloudChirpTtsClient(
    private val httpClient: OkHttpClient = defaultSharedHttpClient(),
    private val allowLoopbackHttpForTests: Boolean = false,
    private val maxTransientRetries: Int = 1
) {

    companion object {
        private const val STREAM_SEGMENT_TARGET_BYTES = 4800 // ~100ms mono PCM16 at 24kHz
        private const val MAX_WAV_HEADER_SCAN_BYTES = 65_536

        fun defaultSharedHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    private val streamUnsupportedHosts = ConcurrentHashMap.newKeySet<String>()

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
            val call = httpClient.newCall(requestBuilder.build())
            executeWithCancellation(call) { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@executeWithCancellation CloudVoiceFetchResult(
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
        } catch (e: CancellationException) {
            throw e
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
     * NEVER sends unsupported speakingRate, pitch, or SSML fields to Chirp 3 HD voices.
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
        return JSONObject().apply {
            put("text", text)
            put("voiceName", voiceName)
            put("languageCode", normalizedLang)
            put("audioEncoding", "LINEAR16")
            put("sampleRateHertz", sampleRateHertz)
            if (capabilities.supportsSpeakingRate) {
                put("speakingRate", speakingRate.coerceIn(0.6f, 1.6f).toDouble())
            }
        }
    }

    /**
     * Progressive streaming synthesis:
     * - Prefers POST {proxyBaseUrl}/v1/tts/stream when supported by voice capabilities and proxy.
     * - Consumes raw streaming PCM16 / WAV or NDJSON/SSE incrementally from [BufferedSource] and
     *   emits validated audio segments via [onSegment] immediately without waiting for full download.
     * - Falls back cleanly to POST {proxyBaseUrl}/v1/tts/synthesize if /stream returns 404/405.
     * - Performs at most [maxTransientRetries] retry on transient 502/503/504/IOException before any
     *   audio segment has been emitted (never duplicates audio mid-stream).
     */
    suspend fun synthesizeStream(
        proxyBaseUrl: String,
        authToken: String = "",
        text: String,
        voiceName: String,
        languageCode: String,
        capabilities: VoiceCapabilities = VoiceCapabilities.CHIRP3_HD,
        speakingRate: Float = 1.0f,
        preferStreamingEndpoint: Boolean = true,
        onSegment: suspend (CloudTtsStreamSegment) -> Unit
    ): Result<CloudTtsStreamSummary> = withContext(Dispatchers.IO) {
        val (valid, normalizedOrError) = validateProxyBaseUrl(proxyBaseUrl)
        if (!valid) {
            return@withContext Result.failure(IllegalStateException(normalizedOrError))
        }
        if (text.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Cannot synthesize empty text."))
        }

        val payloadJson = buildSynthesizePayload(
            text = text,
            voiceName = voiceName,
            languageCode = languageCode,
            capabilities = capabilities,
            speakingRate = speakingRate
        ).toString()

        val tryStreamFirst = preferStreamingEndpoint &&
            capabilities.supportsStreaming &&
            !streamUnsupportedHosts.contains(normalizedOrError)
        var useStreamEndpoint = tryStreamFirst
        var attempt = 0
        var lastException: Exception? = null

        while (attempt <= maxTransientRetries.coerceIn(0, 2)) {
            if (!coroutineContext.isActive) {
                return@withContext Result.failure(CancellationException("TTS request cancelled."))
            }
            val endpoint = if (useStreamEndpoint) {
                "$normalizedOrError/v1/tts/stream"
            } else {
                "$normalizedOrError/v1/tts/synthesize"
            }
            val requestBuilder = Request.Builder()
                .url(endpoint)
                .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header(
                    "Accept",
                    if (useStreamEndpoint) {
                        "audio/L16, audio/pcm, audio/wav, application/x-ndjson, text/event-stream, application/json"
                    } else {
                        "audio/wav, audio/L16, application/json"
                    }
                )
            if (authToken.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer ${authToken.trim()}")
            }

            val requestStartMs = System.currentTimeMillis()
            var emittedAnySegment = false

            try {
                val call = httpClient.newCall(requestBuilder.build())
                val outcome = executeWithCancellation(call) { response ->
                    if (useStreamEndpoint && (response.code == 404 || response.code == 405)) {
                        streamUnsupportedHosts.add(normalizedOrError)
                        return@executeWithCancellation StreamAttemptOutcome.FallbackToSynthesize
                    }
                    if (!response.isSuccessful) {
                        val transient = response.code in listOf(429, 502, 503, 504)
                        val ex = IOException("Cloud TTS synthesis failed with HTTP ${response.code}")
                        return@executeWithCancellation if (transient) {
                            StreamAttemptOutcome.TransientFailure(ex)
                        } else {
                            StreamAttemptOutcome.TerminalFailure(ex)
                        }
                    }

                    val body = response.body
                        ?: return@executeWithCancellation StreamAttemptOutcome.TerminalFailure(
                            IOException("Empty audio response body from Cloud TTS proxy.")
                        )
                    val contentType = response.header("Content-Type").orEmpty().lowercase()
                    val headerRate = response.header("X-Audio-Sample-Rate")?.toIntOrNull()
                        ?.takeIf { it in RiffWaveParser.MIN_SAMPLE_RATE..RiffWaveParser.MAX_SAMPLE_RATE }
                        ?: parseRateFromContentType(contentType)
                        ?: 24_000
                    val headerChannels = response.header("X-Audio-Channels")?.toIntOrNull()?.coerceIn(1, 2) ?: 1

                    val summary = when {
                        contentType.contains("ndjson") || contentType.contains("event-stream") -> {
                            consumeNdjsonStream(
                                source = body.source(),
                                voiceName = voiceName,
                                defaultSampleRate = headerRate,
                                defaultChannels = headerChannels,
                                requestStartMs = requestStartMs,
                                onSegment = { seg ->
                                    emittedAnySegment = true
                                    onSegment(seg)
                                }
                            )
                        }
                        contentType.contains("application/json") -> {
                            consumeSingleJsonResponse(
                                source = body.source(),
                                voiceName = voiceName,
                                defaultSampleRate = headerRate,
                                defaultChannels = headerChannels,
                                requestStartMs = requestStartMs,
                                onSegment = { seg ->
                                    emittedAnySegment = true
                                    onSegment(seg)
                                }
                            )
                        }
                        else -> {
                            consumeBinaryAudioStream(
                                source = body.source(),
                                voiceName = voiceName,
                                defaultSampleRate = headerRate,
                                defaultChannels = headerChannels,
                                requestStartMs = requestStartMs,
                                usedStreaming = useStreamEndpoint,
                                onSegment = { seg ->
                                    emittedAnySegment = true
                                    onSegment(seg)
                                }
                            )
                        }
                    }
                    StreamAttemptOutcome.Success(summary)
                }

                when (outcome) {
                    is StreamAttemptOutcome.Success -> return@withContext Result.success(outcome.summary)
                    is StreamAttemptOutcome.FallbackToSynthesize -> {
                        useStreamEndpoint = false
                        continue
                    }
                    is StreamAttemptOutcome.TerminalFailure -> return@withContext Result.failure(outcome.error)
                    is StreamAttemptOutcome.TransientFailure -> {
                        lastException = outcome.error
                        if (emittedAnySegment || attempt >= maxTransientRetries) {
                            return@withContext Result.failure(outcome.error)
                        }
                        attempt++
                        delay(180L * attempt)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (emittedAnySegment || attempt >= maxTransientRetries) {
                    return@withContext Result.failure(e)
                }
                attempt++
                delay(180L * attempt)
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
        }

        Result.failure(lastException ?: IOException("Cloud TTS synthesis failed after retries."))
    }

    /**
     * Backward-compatible buffered synthesis method backed by [RiffWaveParser] (validates RIFF chunks,
     * bit depth, channel count, and sample rate cleanly instead of blind 44-byte slicing).
     */
    suspend fun synthesize(
        proxyBaseUrl: String,
        authToken: String = "",
        text: String,
        voiceName: String,
        languageCode: String,
        capabilities: VoiceCapabilities = VoiceCapabilities.CHIRP3_HD,
        speakingRate: Float = 1.0f
    ): Result<CloudTtsAudioResult> = withContext(Dispatchers.IO) {
        val collected = ByteArrayOutputStream()
        val streamRes = synthesizeStream(
            proxyBaseUrl = proxyBaseUrl,
            authToken = authToken,
            text = text,
            voiceName = voiceName,
            languageCode = languageCode,
            capabilities = capabilities,
            speakingRate = speakingRate,
            preferStreamingEndpoint = false
        ) { seg ->
            collected.write(seg.pcm16Bytes)
        }
        streamRes.map { summary ->
            CloudTtsAudioResult(
                pcm16Bytes = collected.toByteArray(),
                sampleRateHertz = summary.sampleRateHertz,
                channelCount = summary.channelCount,
                voiceIdUsed = summary.voiceIdUsed,
                firstByteLatencyMs = summary.firstByteLatencyMs,
                latencyMs = summary.totalLatencyMs,
                usedStreaming = summary.usedStreaming
            )
        }
    }

    private sealed class StreamAttemptOutcome {
        data class Success(val summary: CloudTtsStreamSummary) : StreamAttemptOutcome()
        data object FallbackToSynthesize : StreamAttemptOutcome()
        data class TransientFailure(val error: Exception) : StreamAttemptOutcome()
        data class TerminalFailure(val error: Exception) : StreamAttemptOutcome()
    }

    private suspend fun <T> executeWithCancellation(
        call: Call,
        block: suspend (okhttp3.Response) -> T
    ): T {
        val job = coroutineContext[kotlinx.coroutines.Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause != null) {
                try {
                    call.cancel()
                } catch (_: Exception) {
                }
            }
        }
        return try {
            call.execute().use { response ->
                block(response)
            }
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun consumeNdjsonStream(
        source: BufferedSource,
        voiceName: String,
        defaultSampleRate: Int,
        defaultChannels: Int,
        requestStartMs: Long,
        onSegment: suspend (CloudTtsStreamSegment) -> Unit
    ): CloudTtsStreamSummary {
        var firstByteMs = -1L
        var sampleRate = defaultSampleRate
        var channels = defaultChannels
        var segmentIdx = 0
        var totalBytes = 0

        while (coroutineContext.isActive) {
            val rawLine = source.readUtf8Line() ?: break
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed == "data: [DONE]") continue
            val jsonLine = if (trimmed.startsWith("data:")) trimmed.removePrefix("data:").trim() else trimmed
            if (jsonLine.isEmpty()) continue

            val obj = JSONObject(jsonLine)
            val b64 = obj.optString("audioContent", obj.optString("audioChunk", ""))
            if (b64.isBlank()) continue

            val decoded = decodeBase64Flexible(b64)
            if (decoded.isEmpty()) continue
            val declaredRate = obj.optInt("sampleRateHertz", sampleRate)
                .takeIf { it in RiffWaveParser.MIN_SAMPLE_RATE..RiffWaveParser.MAX_SAMPLE_RATE } ?: sampleRate
            val declaredChannels = obj.optInt("channelCount", channels).coerceIn(1, 2)

            val parsed = when (val res = RiffWaveParser.parseWavOrRawPcm16(decoded, declaredRate, declaredChannels)) {
                is WavParseResult.Success -> res.audio
                is WavParseResult.Error -> throw IOException(res.reason)
            }

            if (firstByteMs < 0L) {
                firstByteMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L)
            }
            sampleRate = parsed.sampleRateHertz
            channels = parsed.channelCount
            totalBytes += parsed.pcmBytes.size

            onSegment(
                CloudTtsStreamSegment(
                    pcm16Bytes = parsed.pcmBytes,
                    sampleRateHertz = sampleRate,
                    channelCount = channels,
                    segmentIndex = segmentIdx++,
                    firstByteLatencyMs = firstByteMs,
                    usedStreaming = true
                )
            )
        }

        if (segmentIdx == 0 || totalBytes == 0) {
            throw IOException("Streaming NDJSON TTS response contained no audio segments.")
        }
        return CloudTtsStreamSummary(
            voiceIdUsed = voiceName,
            sampleRateHertz = sampleRate,
            channelCount = channels,
            firstByteLatencyMs = firstByteMs.coerceAtLeast(1L),
            totalLatencyMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L),
            totalAudioBytes = totalBytes,
            segmentCount = segmentIdx,
            usedStreaming = true
        )
    }

    private suspend fun consumeSingleJsonResponse(
        source: BufferedSource,
        voiceName: String,
        defaultSampleRate: Int,
        defaultChannels: Int,
        requestStartMs: Long,
        onSegment: suspend (CloudTtsStreamSegment) -> Unit
    ): CloudTtsStreamSummary {
        val rawBody = source.readUtf8()
        val firstByteMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L)
        val json = JSONObject(rawBody)
        val b64 = json.optString("audioContent", "")
        if (b64.isBlank()) {
            throw IOException("Missing audioContent in Cloud TTS JSON response.")
        }
        val decoded = decodeBase64Flexible(b64)
        val declaredRate = json.optInt("sampleRateHertz", defaultSampleRate)
            .takeIf { it in RiffWaveParser.MIN_SAMPLE_RATE..RiffWaveParser.MAX_SAMPLE_RATE } ?: defaultSampleRate
        val declaredChannels = json.optInt("channelCount", defaultChannels).coerceIn(1, 2)

        val parsed = when (val res = RiffWaveParser.parseWavOrRawPcm16(decoded, declaredRate, declaredChannels)) {
            is WavParseResult.Success -> res.audio
            is WavParseResult.Error -> throw IOException(res.reason)
        }
        if (parsed.pcmBytes.isEmpty()) {
            throw IOException("Decoded Cloud TTS audio was empty.")
        }

        onSegment(
            CloudTtsStreamSegment(
                pcm16Bytes = parsed.pcmBytes,
                sampleRateHertz = parsed.sampleRateHertz,
                channelCount = parsed.channelCount,
                segmentIndex = 0,
                firstByteLatencyMs = firstByteMs,
                usedStreaming = false
            )
        )

        return CloudTtsStreamSummary(
            voiceIdUsed = voiceName,
            sampleRateHertz = parsed.sampleRateHertz,
            channelCount = parsed.channelCount,
            firstByteLatencyMs = firstByteMs,
            totalLatencyMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L),
            totalAudioBytes = parsed.pcmBytes.size,
            segmentCount = 1,
            usedStreaming = false
        )
    }

    private suspend fun consumeBinaryAudioStream(
        source: BufferedSource,
        voiceName: String,
        defaultSampleRate: Int,
        defaultChannels: Int,
        requestStartMs: Long,
        usedStreaming: Boolean,
        onSegment: suspend (CloudTtsStreamSegment) -> Unit
    ): CloudTtsStreamSummary {
        val headerAccumulator = ByteArrayOutputStream()
        var headerResolved = false
        var isRiffStream = false
        var sampleRate = defaultSampleRate
        var channels = defaultChannels
        var remainingDataBytes = Long.MAX_VALUE
        var frameBytes = channels * 2

        val pendingPcm = ByteArrayOutputStream()
        var firstByteMs = -1L
        var segmentIdx = 0
        var totalBytes = 0

        suspend fun flushPcmBuffer(forceAll: Boolean) {
            val buffered = pendingPcm.toByteArray()
            if (buffered.isEmpty()) return
            val threshold = if (forceAll) frameBytes else STREAM_SEGMENT_TARGET_BYTES
            if (buffered.size < threshold) return

            val alignedLen = (buffered.size / frameBytes) * frameBytes
            if (alignedLen <= 0) return

            val toEmit = buffered.copyOfRange(0, alignedLen)
            val leftover = buffered.size - alignedLen
            pendingPcm.reset()
            if (leftover > 0) {
                pendingPcm.write(buffered, alignedLen, leftover)
            }

            totalBytes += toEmit.size
            onSegment(
                CloudTtsStreamSegment(
                    pcm16Bytes = toEmit,
                    sampleRateHertz = sampleRate,
                    channelCount = channels,
                    segmentIndex = segmentIdx++,
                    firstByteLatencyMs = firstByteMs.coerceAtLeast(1L),
                    usedStreaming = usedStreaming
                )
            )
        }

        val readBuf = ByteArray(4096)
        while (coroutineContext.isActive) {
            val n = source.read(readBuf, 0, readBuf.size)
            if (n < 0) break
            if (n == 0) continue

            if (firstByteMs < 0L) {
                firstByteMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L)
            }

            if (!headerResolved) {
                headerAccumulator.write(readBuf, 0, n)
                val accBytes = headerAccumulator.toByteArray()
                if (accBytes.size < 12) continue

                isRiffStream = accBytes[0] == 'R'.code.toByte() &&
                    accBytes[1] == 'I'.code.toByte() &&
                    accBytes[2] == 'F'.code.toByte() &&
                    accBytes[3] == 'F'.code.toByte()

                if (!isRiffStream) {
                    val rawCheck = RiffWaveParser.validateRawPcm16(accBytes, sampleRate, channels)
                    if (rawCheck is WavParseResult.Error) throw IOException(rawCheck.reason)
                    headerResolved = true
                    frameBytes = channels * 2
                    pendingPcm.write(accBytes)
                    headerAccumulator.reset()
                    flushPcmBuffer(forceAll = false)
                } else {
                    when (val hdr = RiffWaveParser.tryParseStreamingHeader(accBytes, accBytes.size)) {
                        null -> {
                            if (accBytes.size > MAX_WAV_HEADER_SCAN_BYTES) {
                                throw IOException("WAV header exceeded safe 64KB limit without locating 'data' chunk.")
                            }
                            continue
                        }
                        is WavParseResult.Error -> throw IOException(hdr.reason)
                        is WavParseResult.Success -> {
                            headerResolved = true
                            sampleRate = hdr.audio.sampleRateHertz
                            channels = hdr.audio.channelCount
                            frameBytes = channels * 2
                            val rawTailStart = hdr.audio.dataOffset
                            val availableTail = (accBytes.size - rawTailStart).coerceAtLeast(0)
                            val declaredDataSize = if (hdr.audio.dataSize > 0) hdr.audio.dataSize.toLong() else Long.MAX_VALUE
                            val take = minOf(availableTail.toLong(), declaredDataSize).toInt()
                            if (take > 0) {
                                pendingPcm.write(accBytes, rawTailStart, take)
                            }
                            remainingDataBytes = if (declaredDataSize == Long.MAX_VALUE) Long.MAX_VALUE else (declaredDataSize - take).coerceAtLeast(0L)
                            headerAccumulator.reset()
                            flushPcmBuffer(forceAll = false)
                        }
                    }
                }
            } else {
                val toTake = if (remainingDataBytes == Long.MAX_VALUE) n else minOf(n.toLong(), remainingDataBytes).toInt()
                if (toTake > 0) {
                    pendingPcm.write(readBuf, 0, toTake)
                    if (remainingDataBytes != Long.MAX_VALUE) {
                        remainingDataBytes = (remainingDataBytes - toTake).coerceAtLeast(0L)
                    }
                    flushPcmBuffer(forceAll = false)
                }
                if (remainingDataBytes == 0L) break
            }
        }

        if (!headerResolved) {
            val accBytes = headerAccumulator.toByteArray()
            if (accBytes.isEmpty()) {
                throw IOException("Empty binary audio payload from Cloud TTS proxy.")
            }
            when (val res = RiffWaveParser.parseWavOrRawPcm16(accBytes, sampleRate, channels)) {
                is WavParseResult.Error -> throw IOException(res.reason)
                is WavParseResult.Success -> {
                    sampleRate = res.audio.sampleRateHertz
                    channels = res.audio.channelCount
                    frameBytes = channels * 2
                    pendingPcm.write(res.audio.pcmBytes)
                }
            }
        }

        flushPcmBuffer(forceAll = true)

        if (totalBytes == 0) {
            throw IOException("Cloud TTS binary stream produced zero valid PCM16 audio frames.")
        }

        return CloudTtsStreamSummary(
            voiceIdUsed = voiceName,
            sampleRateHertz = sampleRate,
            channelCount = channels,
            firstByteLatencyMs = firstByteMs.coerceAtLeast(1L),
            totalLatencyMs = (System.currentTimeMillis() - requestStartMs).coerceAtLeast(1L),
            totalAudioBytes = totalBytes,
            segmentCount = segmentIdx,
            usedStreaming = usedStreaming
        )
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

            val genderStr = item.optString("ssmlGender", item.optString("gender", "")).trim()
            val gender = if (genderStr.isBlank()) VoiceGender.UNKNOWN else VoiceGender.fromId(genderStr)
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
                    supportsStreaming = item.optBoolean("supportsStreaming", true),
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

    private fun parseRateFromContentType(contentType: String): Int? {
        val match = Regex("rate=(\\d{4,5})").find(contentType) ?: return null
        return match.groupValues[1].toIntOrNull()
            ?.takeIf { it in RiffWaveParser.MIN_SAMPLE_RATE..RiffWaveParser.MAX_SAMPLE_RATE }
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

    /**
     * Retained internal helper backed by [RiffWaveParser] so callers and tests verify proper RIFF
     * chunk parsing instead of naive fixed 44-byte offset slicing.
     */
    internal fun stripWavHeaderIfPresent(bytes: ByteArray, defaultSampleRate: Int): Pair<ByteArray, Int> {
        return when (val parsed = RiffWaveParser.parseWavOrRawPcm16(bytes, defaultSampleRate, 1)) {
            is WavParseResult.Success -> parsed.audio.pcmBytes to parsed.audio.sampleRateHertz
            is WavParseResult.Error -> bytes to defaultSampleRate
        }
    }
}
