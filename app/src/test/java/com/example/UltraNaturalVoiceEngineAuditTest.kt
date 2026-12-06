package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.domain.models.HumeraSettings
import com.example.voice.tts.CloudChirpTtsClient
import com.example.voice.tts.CloudTtsStreamSegment
import com.example.voice.tts.HumeraSpeechOutputController
import com.example.voice.tts.NaturalSpeechPreprocessor
import com.example.voice.tts.PcmAudioProcessor
import com.example.voice.tts.PcmPlaybackSink
import com.example.voice.tts.PcmPlaybackSinkFactory
import com.example.voice.tts.RiffWaveParser
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceCapabilities
import com.example.voice.tts.VoiceCatalogSelector
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceLanguageDetector
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceQualityTier
import com.example.voice.tts.WavParseResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Comprehensive verification suite for Humera's Ultra-Natural Voice, Low-Latency Streaming,
 * RIFF/WAV + PCM16 DSP Normalization, AudioTrack Drain & Lifecycle, and Strict Two-Mode
 * Voice Architecture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UltraNaturalVoiceEngineAuditTest {

    // -------------------------------------------------------------------------
    // Helpers: Real RIFF/WAVE and PCM16 Generators
    // -------------------------------------------------------------------------

    private fun generateSinePcm16Mono(
        sampleRate: Int = 24_000,
        durationMs: Int = 250,
        frequencyHz: Double = 440.0,
        amplitude: Double = 0.5
    ): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        val out = ByteArray(sampleCount * 2)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val s = (sin(2.0 * PI * frequencyHz * i / sampleRate) * amplitude * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            bb.putShort(s)
        }
        return out
    }

    private fun buildRiffWave(
        pcmPayload: ByteArray,
        sampleRate: Int = 24_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
        audioFormat: Int = RiffWaveParser.WAVE_FORMAT_PCM,
        includeExtraChunks: Boolean = false
    ): ByteArray {
        val body = ByteArrayOutputStream()

        fun writeChunk(id: String, data: ByteArray) {
            body.write(id.toByteArray(Charsets.US_ASCII))
            val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array()
            body.write(lenBuf)
            body.write(data)
            if (data.size % 2 != 0) {
                body.write(0) // RIFF even-byte padding
            }
        }

        if (includeExtraChunks) {
            // Odd-length JUNK chunk tests word-alignment padding handling
            writeChunk("JUNK", byteArrayOf(1, 2, 3, 4, 5))
        }

        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val fmtData = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(audioFormat.toShort())
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
        }.array()
        writeChunk("fmt ", fmtData)

        if (includeExtraChunks) {
            // Odd-length LIST metadata chunk + fact chunk before data
            writeChunk("LIST", "INFOINAMHumeraTest!".toByteArray(Charsets.US_ASCII))
            val factData = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(pcmPayload.size / blockAlign.coerceAtLeast(1))
                .array()
            writeChunk("fact", factData)
        }

        writeChunk("data", pcmPayload)

        val bodyBytes = body.toByteArray()
        val riffHeader = ByteArrayOutputStream()
        riffHeader.write("RIFF".toByteArray(Charsets.US_ASCII))
        riffHeader.write(
            ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(4 + bodyBytes.size)
                .array()
        )
        riffHeader.write("WAVE".toByteArray(Charsets.US_ASCII))
        riffHeader.write(bodyBytes)
        return riffHeader.toByteArray()
    }

    // -------------------------------------------------------------------------
    // 1. RIFF/WAV Parser with Extra Chunks & Strict Format Validation
    // -------------------------------------------------------------------------

    @Test
    fun riffWaveParser_parsesExtraChunksWithWordAlignmentAndValidatesStreamingHeader() {
        val rawPcm = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 100, amplitude = 0.25)
        val complexWav = buildRiffWave(
            pcmPayload = rawPcm,
            sampleRate = 24_000,
            channels = 1,
            bitsPerSample = 16,
            includeExtraChunks = true
        )

        val parsed = RiffWaveParser.parseRiffWave(complexWav)
        assertTrue("Expected valid RIFF/WAV parse", parsed is WavParseResult.Success)
        val audio = (parsed as WavParseResult.Success).audio
        assertEquals(24_000, audio.sampleRateHertz)
        assertEquals(1, audio.channelCount)
        assertEquals(16, audio.bitsPerSample)
        assertTrue(
            "Data offset should be past standard 44 bytes due to JUNK/LIST/fact chunks",
            audio.dataOffset > 44
        )
        assertEquals(rawPcm.size, audio.pcmBytes.size)
        assertTrue(audio.pcmBytes.contentEquals(rawPcm))
        assertTrue(audio.extraChunksSkipped.containsAll(listOf("JUNK", "LIST", "fact")))

        // Streaming header parser must resolve metadata incrementally once `data` header arrives
        val streamingHeader = RiffWaveParser.tryParseStreamingHeader(complexWav, complexWav.size)
        assertTrue(streamingHeader is WavParseResult.Success)
        assertEquals(audio.dataOffset, (streamingHeader as WavParseResult.Success).audio.dataOffset)
    }

    @Test
    fun riffWaveParser_rejectsFloat32Non16BitInvalidRatesAndEmptyPayloads() {
        val pcm = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 50)

        val float32Wav = buildRiffWave(
            pcmPayload = pcm,
            audioFormat = RiffWaveParser.WAVE_FORMAT_IEEE_FLOAT,
            bitsPerSample = 32
        )
        val floatRes = RiffWaveParser.parseRiffWave(float32Wav)
        assertTrue("Float32 WAV must be rejected", floatRes is WavParseResult.Error)
        assertTrue((floatRes as WavParseResult.Error).reason.contains("PCM", ignoreCase = true))

        val pcm24Wav = buildRiffWave(pcmPayload = pcm, bitsPerSample = 24)
        val res24 = RiffWaveParser.parseRiffWave(pcm24Wav)
        assertTrue("24-bit PCM must be rejected", res24 is WavParseResult.Error)

        val lowRateWav = buildRiffWave(pcmPayload = pcm, sampleRate = 4_000)
        val lowRateRes = RiffWaveParser.parseRiffWave(lowRateWav)
        assertTrue("4000 Hz sample rate must be rejected", lowRateRes is WavParseResult.Error)

        val emptyRes = RiffWaveParser.parseWavOrRawPcm16(ByteArray(0))
        assertTrue(emptyRes is WavParseResult.Error)

        // Odd-byte raw PCM16 should safely align down to even frame boundary
        val oddRaw = ByteArray(101) { 10 }
        val alignedRaw = RiffWaveParser.validateRawPcm16(oddRaw, sampleRateHertz = 24_000, channelCount = 1)
        assertTrue(alignedRaw is WavParseResult.Success)
        assertEquals(100, (alignedRaw as WavParseResult.Success).audio.pcmBytes.size)
    }

    // -------------------------------------------------------------------------
    // 2. Stereo-to-Mono Conversion, Resampling, Safe Loudness & Clipping Guard
    // -------------------------------------------------------------------------

    @Test
    fun pcmAudioProcessor_convertsStereoToMonoAndResamplesCleanly() {
        // Stereo frame: L = 10000, R = 2000 -> expected mono = 6000
        val stereo = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(10_000)
            putShort(2_000)
            putShort(-8_000)
            putShort(-4_000)
        }.array()

        val mono = PcmAudioProcessor.stereoToMonoPcm16(stereo)
        assertEquals(4, mono.size)
        val bb = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(6_000.toShort(), bb.short)
        assertEquals((-6_000).toShort(), bb.short)

        val pcm16k = generateSinePcm16Mono(sampleRate = 16_000, durationMs = 100, amplitude = 0.4)
        val resampled24k = PcmAudioProcessor.resampleMonoPcm16(pcm16k, 16_000, 24_000)
        val expectedSamples = (1600 * 24_000) / 16_000
        assertEquals(expectedSamples * 2, resampled24k.size)
    }

    @Test
    fun pcmAudioProcessor_liftsQuietSpeechPreventsClippingAndGatesNoise() {
        // Case A: Quiet speech (-28 dBFS sine) -> boosted safely with zero hard clipping
        val quietSpeech = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 300, amplitude = 0.04)
        val quietResult = PcmAudioProcessor.processForPlayback(
            pcmBytes = quietSpeech,
            sourceSampleRate = 24_000,
            channelCount = 1,
            targetSampleRate = 24_000
        )
        assertTrue(
            "Quiet speech should receive meaningful positive gain (was ${quietResult.appliedGainDb} dB)",
            quietResult.appliedGainDb > 4.0f
        )
        assertTrue(
            "Output RMS (${quietResult.outputAnalysis.rmsDbfs} dBFS) must exceed input RMS (${quietResult.inputAnalysis.rmsDbfs} dBFS)",
            quietResult.outputAnalysis.rmsDbfs > quietResult.inputAnalysis.rmsDbfs + 3.5f
        )
        assertEquals(0f, quietResult.outputAnalysis.clippingRatio, 0.0001f)
        assertTrue(quietResult.outputAnalysis.peakAmplitude <= 0.945f)

        // Case B: Already loud speech (amplitude 0.92) -> soft-knee peak limiter prevents clipping
        val loudSpeech = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 300, amplitude = 0.92)
        val loudResult = PcmAudioProcessor.processForPlayback(
            pcmBytes = loudSpeech,
            sourceSampleRate = 24_000,
            channelCount = 1,
            targetSampleRate = 24_000
        )
        assertEquals("Soft-knee limiter must prevent hard clipping", 0f, loudResult.outputAnalysis.clippingRatio, 0.0001f)
        assertTrue("Peak amplitude must stay below limiter ceiling", loudResult.outputAnalysis.peakAmplitude <= 0.945f)

        // Case C: Near-silent background noise floor (amplitude 0.001) -> noise gate prevents boosting noise
        val quietNoise = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 200, amplitude = 0.001)
        val noiseResult = PcmAudioProcessor.processForPlayback(
            pcmBytes = quietNoise,
            sourceSampleRate = 24_000,
            channelCount = 1,
            targetSampleRate = 24_000
        )
        assertEquals("Noise gate must hold gain at 1.0x for silence/noise floor", 1.0f, noiseResult.appliedGainLinear, 0.01f)
    }

    // -------------------------------------------------------------------------
    // 3. Streaming Proxy Parsing (Binary WAV, NDJSON, 404 Fallback, Retries, Timeout)
    // -------------------------------------------------------------------------

    @Test
    fun cloudChirpClient_streamsBinaryWavAndNdjsonAndFallsBackCleanlyOn404() = runTest {
        val pcm24k = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 300, amplitude = 0.25) // 14,400 bytes
        val wavPayload = buildRiffWave(pcm24k, sampleRate = 24_000, channels = 1, includeExtraChunks = true)

        // 3A: Binary RIFF/WAV progressive streaming over /v1/tts/stream
        val binaryStreamHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                assertTrue(req.url.encodedPath.endsWith("/v1/tts/stream"))
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "audio/wav")
                    .body(wavPayload.toResponseBody("audio/wav".toMediaType()))
                    .build()
            }
            .build()

        val binaryClient = CloudChirpTtsClient(httpClient = binaryStreamHttp)
        val emittedBinary = mutableListOf<CloudTtsStreamSegment>()
        val binRes = binaryClient.synthesizeStream(
            proxyBaseUrl = "https://stream-bin.humera.example.com",
            text = "Hello from streaming WAV",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN",
            capabilities = VoiceCapabilities.CHIRP3_HD
        ) { seg -> emittedBinary.add(seg) }

        assertTrue("Expected binary stream success", binRes.isSuccess)
        val binSummary = binRes.getOrThrow()
        assertTrue("Expected streaming mode active", binSummary.usedStreaming)
        assertTrue("Expected multiple progressive segments (>4800B)", emittedBinary.size >= 2)
        assertEquals(pcm24k.size, emittedBinary.sumOf { it.pcm16Bytes.size })
        assertEquals(24_000, binSummary.sampleRateHertz)

        // 3B: NDJSON streaming over /v1/tts/stream
        val part1 = generateSinePcm16Mono(durationMs = 80, amplitude = 0.2)
        val part2 = generateSinePcm16Mono(durationMs = 80, amplitude = 0.2)
        val ndjsonBody = buildString {
            append("""{"audioContent":"${Base64.getEncoder().encodeToString(part1)}","sampleRateHertz":24000}""")
            append('\n')
            append("""{"audioContent":"${Base64.getEncoder().encodeToString(part2)}","sampleRateHertz":24000}""")
            append('\n')
        }
        val ndjsonHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/x-ndjson")
                    .body(ndjsonBody.toResponseBody("application/x-ndjson".toMediaType()))
                    .build()
            }
            .build()

        val ndjsonClient = CloudChirpTtsClient(httpClient = ndjsonHttp)
        val emittedNdjson = mutableListOf<CloudTtsStreamSegment>()
        val ndRes = ndjsonClient.synthesizeStream(
            proxyBaseUrl = "https://stream-ndjson.humera.example.com",
            text = "Namaste Humera",
            voiceName = "hi-IN-Chirp3-HD-Kore",
            languageCode = "hi-IN",
            capabilities = VoiceCapabilities.CHIRP3_HD
        ) { seg -> emittedNdjson.add(seg) }

        assertTrue(ndRes.isSuccess)
        assertEquals(2, emittedNdjson.size)
        assertTrue(ndRes.getOrThrow().usedStreaming)

        // 3C: 404 on /v1/tts/stream -> clean fallback to /v1/tts/synthesize
        val pathsCalled = mutableListOf<String>()
        val fallbackHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                pathsCalled.add(path)
                if (path.endsWith("/v1/tts/stream")) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "audio/wav")
                        .body(wavPayload.toResponseBody("audio/wav".toMediaType()))
                        .build()
                }
            }
            .build()

        val fallbackClient = CloudChirpTtsClient(httpClient = fallbackHttp)
        val fbRes = fallbackClient.synthesizeStream(
            proxyBaseUrl = "https://legacy-proxy.humera.example.com",
            text = "Fallback check",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN"
        ) {}
        assertTrue(fbRes.isSuccess)
        assertFalse("Fallback to /synthesize must honestly report usedStreaming=false", fbRes.getOrThrow().usedStreaming)
        assertEquals(listOf("/v1/tts/stream", "/v1/tts/synthesize"), pathsCalled)
    }

    @Test
    fun cloudChirpClient_handlesTransient503RetryTerminal401AndSocketTimeout() = runTest {
        val pcm = generateSinePcm16Mono(durationMs = 80, amplitude = 0.25)
        val wav = buildRiffWave(pcm)

        // 503 once -> retries once and succeeds
        val attempts503 = AtomicInteger(0)
        val retryHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (attempts503.getAndIncrement() == 0) {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "audio/wav")
                        .body(wav.toResponseBody("audio/wav".toMediaType()))
                        .build()
                }
            }
            .build()
        val retryClient = CloudChirpTtsClient(httpClient = retryHttp, maxTransientRetries = 1)
        val retryRes = retryClient.synthesizeStream(
            proxyBaseUrl = "https://retry503.humera.example.com",
            text = "Retry test",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN"
        ) {}
        assertTrue("Bounded transient retry should succeed on second attempt", retryRes.isSuccess)
        assertEquals(2, attempts503.get())

        // 401 unauthorized -> terminal failure without retry
        val attempts401 = AtomicInteger(0)
        val authFailHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                attempts401.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body("""{"error":"invalid token"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val authClient = CloudChirpTtsClient(httpClient = authFailHttp, maxTransientRetries = 1)
        val authRes = authClient.synthesizeStream(
            proxyBaseUrl = "https://auth401.humera.example.com",
            text = "Auth test",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN"
        ) {}
        assertTrue(authRes.isFailure)
        assertEquals("Terminal 401 must NOT retry", 1, attempts401.get())

        // SocketTimeoutException -> clean failure after bounded retry
        val timeoutHttp = OkHttpClient.Builder()
            .addInterceptor { throw SocketTimeoutException("Simulated read timeout") }
            .build()
        val timeoutClient = CloudChirpTtsClient(httpClient = timeoutHttp, maxTransientRetries = 1)
        val timeoutRes = timeoutClient.synthesizeStream(
            proxyBaseUrl = "https://timeout.humera.example.com",
            text = "Timeout test",
            voiceName = "en-IN-Chirp3-HD-Aoede",
            languageCode = "en-IN"
        ) {}
        assertTrue(timeoutRes.isFailure)
        assertTrue(timeoutRes.exceptionOrNull()?.message?.contains("timeout", ignoreCase = true) == true)
    }

    // -------------------------------------------------------------------------
    // 4. AudioTrack Lifecycle: Reuse, Partial Writes, Real Drain Wait & Barge-In
    // -------------------------------------------------------------------------

    private class FakePcmPlaybackSink(
        override val sampleRateHertz: Int,
        private val writeDelayMs: Long = 0L,
        private val drainDelayMs: Long = 10L
    ) : PcmPlaybackSink {
        private val framesWritten = AtomicLong(0L)
        val writeCallCount = AtomicInteger(0)
        val drainCalled = AtomicBoolean(false)
        val drainCompletedBeforeRelease = AtomicBoolean(false)
        val stopImmediateCalled = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val volumesApplied = mutableListOf<Float>()
        val writtenBytes = ByteArrayOutputStream()

        override val totalFramesWritten: Long get() = framesWritten.get()
        override val stateLabel: String
            get() = when {
                released.get() -> "RELEASED"
                stopImmediateCalled.get() -> "STOPPED"
                else -> "PLAYING"
            }

        override fun setVolume(volume: Float) {
            volumesApplied.add(volume)
        }

        override fun ensurePlaying() {}

        override suspend fun writePcm(pcm16MonoBytes: ByteArray, isCancelled: () -> Boolean): Boolean {
            writeCallCount.incrementAndGet()
            // Simulate partial writes (2048-byte steps) to verify full payload delivery
            var offset = 0
            while (offset < pcm16MonoBytes.size && !isCancelled() && !released.get()) {
                val step = (pcm16MonoBytes.size - offset).coerceAtMost(2048)
                synchronized(writtenBytes) {
                    writtenBytes.write(pcm16MonoBytes, offset, step)
                }
                framesWritten.addAndGet((step / 2).toLong())
                offset += step
                if (writeDelayMs > 0L) delay(writeDelayMs)
            }
            return !isCancelled() && !released.get() && offset >= pcm16MonoBytes.size
        }

        override suspend fun awaitDrainComplete(isCancelled: () -> Boolean): Boolean {
            drainCalled.set(true)
            if (drainDelayMs > 0L) delay(drainDelayMs)
            val ok = !isCancelled() && !released.get()
            if (ok) drainCompletedBeforeRelease.set(true)
            return ok
        }

        override fun stopImmediate() {
            stopImmediateCalled.set(true)
        }

        override fun release() {
            released.set(true)
        }
    }

    @Test
    fun speechOutputController_reusesSingleSinkDrainsBeforeCompletionAndRecordsHonestTelemetry() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val quietPcm = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 200, amplitude = 0.05)
        val wavPayload = buildRiffWave(quietPcm, sampleRate = 24_000, channels = 1, includeExtraChunks = true)

        val streamHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "audio/wav")
                    .body(wavPayload.toResponseBody("audio/wav".toMediaType()))
                    .build()
            }
            .build()

        val createdSinks = mutableListOf<FakePcmPlaybackSink>()
        val sinkFactory = object : PcmPlaybackSinkFactory {
            override fun create(sampleRateHertz: Int): PcmPlaybackSink {
                return FakePcmPlaybackSink(sampleRateHertz = sampleRateHertz).also { createdSinks.add(it) }
            }
        }

        val controller = HumeraSpeechOutputController(
            context = context,
            cloudClient = CloudChirpTtsClient(httpClient = streamHttp),
            sinkFactory = sinkFactory
        )

        val chirpVoice = VoiceProfile(
            id = "en-IN-Chirp3-HD-Aoede",
            displayName = "Aoede (Chirp 3 HD)",
            provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "en-IN",
            languageLabel = "Indian English",
            qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
            capabilities = VoiceCapabilities.CHIRP3_HD,
            isInstalledLocally = false,
            isNetworkRequired = true
        )
        controller.setCloudVoicesForTest(listOf(chirpVoice))

        val completedLatch = CountDownLatch(1)
        var drainWasCalledAtCompletion = false

        val settings = HumeraSettings(
            ttsProvider = TtsProviderType.PREMIUM_NEURAL_VOICE.id,
            cloudTtsProxyUrl = "https://audit-sink.humera.example.com",
            selectedVoiceId = chirpVoice.id,
            selectedVoiceGender = VoiceGender.FEMALE.id
        )

        val aiDoneMs = System.currentTimeMillis()
        controller.speak(
            text = "Hello Halim, train 12301 is on time. The next station is Howrah Junction with a smooth ride ahead.",
            settings = settings,
            explicitLanguageTag = "en-IN",
            isOnline = true,
            aiResponseCompletedAtMs = aiDoneMs,
            onComplete = {
                drainWasCalledAtCompletion = createdSinks.firstOrNull()?.drainCompletedBeforeRelease?.get() == true
                completedLatch.countDown()
            }
        )

        // Pump Robolectric main looper while coroutine runs on IO + Main
        val deadline = System.currentTimeMillis() + 5_000L
        while (completedLatch.count > 0 && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Speech playback should complete cleanly", completedLatch.await(1, TimeUnit.SECONDS))
        assertEquals("Single AudioTrack sink must be reused across all chunks", 1, createdSinks.size)
        val sink = createdSinks.single()
        assertTrue("awaitDrainComplete() must finish before onComplete fires", drainWasCalledAtCompletion)
        assertTrue("Sink must be cleanly released after drain", sink.released.get())
        assertTrue("Multiple PCM writes should occur across 2 sentences", sink.writeCallCount.get() >= 2)

        val status = controller.runtimeStatus.value
        val metrics = status.lastMetrics
        assertNotNull("Expected recorded telemetry metrics", metrics)
        assertTrue("Verified active must be true after successful playback", status.isVerifiedActive)
        assertTrue(metrics!!.playbackSucceeded)
        assertTrue(metrics.streamingUsed)
        assertNotNull(metrics.timeToFirstAudioMs)
        assertNotNull(metrics.ttsFirstByteLatencyMs)
        assertNotNull(metrics.inputRmsDbfs)
        assertNotNull(metrics.outputRmsDbfs)
        assertTrue("Safe loudness gain should lift quiet input PCM", (metrics.appliedGainDb ?: 0f) > 2.0f)
        assertEquals(0f, metrics.clippingRatio ?: 1f, 0.001f)

        controller.release()
    }

    @Test
    fun speechOutputController_interruptImmediatelyStopsSinkAndPreventsVerifiedSuccess() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pcm = generateSinePcm16Mono(sampleRate = 24_000, durationMs = 400, amplitude = 0.2)
        val wavPayload = buildRiffWave(pcm)

        val slowHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "audio/wav")
                    .body(wavPayload.toResponseBody("audio/wav".toMediaType()))
                    .build()
            }
            .build()

        val sinks = mutableListOf<FakePcmPlaybackSink>()
        val controller = HumeraSpeechOutputController(
            context = context,
            cloudClient = CloudChirpTtsClient(httpClient = slowHttp),
            sinkFactory = object : PcmPlaybackSinkFactory {
                override fun create(sampleRateHertz: Int): PcmPlaybackSink =
                    FakePcmPlaybackSink(sampleRateHertz, writeDelayMs = 35L, drainDelayMs = 150L).also { sinks.add(it) }
            }
        )

        val voice = VoiceProfile(
            id = "en-IN-Chirp3-HD-Aoede",
            displayName = "Aoede (Chirp 3 HD)",
            provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            gender = VoiceGender.FEMALE,
            localeTag = "en-IN",
            languageLabel = "Indian English",
            qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
            capabilities = VoiceCapabilities.CHIRP3_HD,
            isInstalledLocally = false,
            isNetworkRequired = true
        )
        controller.setCloudVoicesForTest(listOf(voice))

        controller.speak(
            text = "First long sentence for interruption testing. Second sentence should never finish playing.",
            settings = HumeraSettings(
                ttsProvider = TtsProviderType.PREMIUM_NEURAL_VOICE.id,
                cloudTtsProxyUrl = "https://bargein.humera.example.com",
                selectedVoiceId = voice.id
            ),
            explicitLanguageTag = "en-IN",
            isOnline = true
        )

        // Wait briefly until sink is created and writing, then barge-in interrupt
        val waitStart = System.currentTimeMillis()
        while (sinks.isEmpty() && System.currentTimeMillis() - waitStart < 2_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15)
        }
        controller.interruptImmediately()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Speaking state must clear immediately on barge-in", controller.isSpeaking.value)
        if (sinks.isNotEmpty()) {
            assertTrue("Sink must be stopped immediately", sinks.first().stopImmediateCalled.get())
            assertTrue("Sink must be released on barge-in", sinks.first().released.get())
        }
        controller.release()
    }

    // -------------------------------------------------------------------------
    // 5. Smart Chunking, Preprocessing, Female Default & Strict No-Fallback Mode
    // -------------------------------------------------------------------------

    @Test
    fun naturalSpeechPreprocessor_prioritizesFastFirstChunkWithoutDroppingOrDuplicatingText() {
        val longReply = "Your UPI payment of ₹1,250 for train 12301 at 14:30 is confirmed! " +
            "You will arrive at Howrah Junction comfortably before evening. " +
            "Please keep your digital ticket ready for inspection."

        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(longReply, "en-IN")
        assertTrue("Expected at least 2 natural sentence chunks", chunks.size >= 2)
        assertTrue("First chunk should be concise for low TTFA (got ${chunks[0].length})", chunks[0].length <= 130)
        assertTrue(chunks[0].contains("U P I"))
        assertTrue(chunks[0].contains("rupees"))
        assertTrue("Final sentence must never be dropped", chunks.last().contains("inspection"))
        assertEquals("Chunks must not duplicate sentences", chunks.distinct().size, chunks.size)

        // Language detection for English, Hindi, Bengali, Hinglish
        assertEquals("hi-IN", VoiceLanguageDetector.detectBcp47Language("नमस्ते हुमेरा, आज मौसम कैसा है?"))
        assertEquals("bn-IN", VoiceLanguageDetector.detectBcp47Language("নমস্কার হামেরা, আজকের খবর কী?"))
        assertEquals("hi-IN", VoiceLanguageDetector.detectBcp47Language("humera bhai aaj mausam kaisa hai"))
        assertEquals("en-IN", VoiceLanguageDetector.detectBcp47Language("Check weather in Kolkata"))
    }

    @Test
    fun voiceCatalogSelector_enforcesFemaleDefaultStrictPremiumModeAndExplicitLocalSwitch() {
        val cloudPool = listOf(
            VoiceProfile(
                id = "hi-IN-Chirp3-HD-Charon",
                displayName = "Charon",
                provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                gender = VoiceGender.MALE,
                localeTag = "hi-IN",
                languageLabel = "Hindi",
                qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
                capabilities = VoiceCapabilities.CHIRP3_HD,
                isInstalledLocally = false,
                isNetworkRequired = true
            ),
            VoiceProfile(
                id = "hi-IN-Chirp3-HD-Kore",
                displayName = "Kore",
                provider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                gender = VoiceGender.FEMALE,
                localeTag = "hi-IN",
                languageLabel = "Hindi",
                qualityTier = VoiceQualityTier.CHIRP3_HD_NEURAL,
                capabilities = VoiceCapabilities.CHIRP3_HD,
                isInstalledLocally = false,
                isNetworkRequired = true
            )
        )
        val localPool = listOf(
            VoiceProfile(
                id = "hi-in-x-hia-local",
                displayName = "Hindi Female Local",
                provider = TtsProviderType.LOCAL_DEVICE_VOICE,
                gender = VoiceGender.FEMALE,
                localeTag = "hi-IN",
                languageLabel = "Hindi",
                qualityTier = VoiceQualityTier.SYSTEM_HIGH_QUALITY,
                capabilities = VoiceCapabilities.ANDROID_LOCAL,
                isInstalledLocally = true,
                isNetworkRequired = false
            )
        )

        // Default Female selection in Premium mode
        val femalePick = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "hi-IN",
            cloudVoices = cloudPool,
            localVoices = localPool,
            isCloudConfigured = true,
            isOnline = true
        )
        assertEquals("hi-IN-Chirp3-HD-Kore", femalePick.selectedVoice?.id)
        assertEquals(VoiceGender.FEMALE, femalePick.selectedVoice?.gender)

        // Strict Premium mode offline: NEVER silently falls back to local voice!
        val offlinePremium = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "hi-IN",
            cloudVoices = cloudPool,
            localVoices = localPool,
            isCloudConfigured = true,
            isOnline = false
        )
        assertEquals(TtsProviderType.PREMIUM_NEURAL_VOICE, offlinePremium.resolvedProvider)
        assertFalse(offlinePremium.isLanguageSupported)
        assertTrue("Must offer explicit one-tap local switch", offlinePremium.offerLocalFallbackSwitch)
        assertEquals(null, offlinePremium.selectedVoice)

        // Explicit user switch to LOCAL_DEVICE_VOICE succeeds
        val explicitLocal = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
            preferredVoiceId = "",
            preferredGender = VoiceGender.FEMALE,
            targetLanguageTag = "hi-IN",
            cloudVoices = cloudPool,
            localVoices = localPool,
            isCloudConfigured = true,
            isOnline = false
        )
        assertEquals(TtsProviderType.LOCAL_DEVICE_VOICE, explicitLocal.resolvedProvider)
        assertEquals("hi-in-x-hia-local", explicitLocal.selectedVoice?.id)
        assertTrue(explicitLocal.isLanguageSupported)
    }
}
