package com.example.voice.wakeword

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "OfflineWakeWord"

/**
 * Pluggable offline keyword-spotting backend interface.
 * Default implementation uses on-device PCM acoustic DSP + Dynamic Time Warping (DTW) against
 * user-enrolled wake-word templates (zero internet, zero cloud SpeechRecognizer, zero external license).
 * External TFLite/ONNX KWS models can also implement this interface cleanly.
 */
interface LocalWakeWordBackend {
    val isRunning: StateFlow<Boolean>
    val isPaused: StateFlow<Boolean>
    val enrolledTemplateCount: StateFlow<Int>
    val currentEnergyLevel: StateFlow<Float>
    fun startDetection(phrase: String, sensitivity: Float, onDetected: (confidence: Float) -> Unit, onError: (String) -> Unit)
    fun pause()
    fun resume()
    fun stop()
}

data class AcousticWakeTemplate(
    val phrase: String,
    val frames: List<FloatArray>,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * Pure Kotlin DSP acoustic feature extractor & Dynamic Time Warping (DTW) comparator
 * for genuine 100% offline wake-word spotting on 16kHz 16-bit mono PCM audio.
 */
object AcousticWakeDsp {
    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_SIZE = 400 // 25ms
    const val FRAME_HOP = 160 // 10ms
    val BAND_FREQUENCIES_HZ = floatArrayOf(250f, 450f, 700f, 1050f, 1500f, 2100f, 3000f, 4200f)

    /** Computes normalized RMS energy [0f..1f] of a PCM frame. */
    fun computeRms(pcm: ShortArray, offset: Int = 0, length: Int = pcm.size): Float {
        if (length <= 0) return 0f
        var sumSq = 0.0
        val end = min(offset + length, pcm.size)
        val count = (end - offset).coerceAtLeast(1)
        for (i in offset until end) {
            val s = pcm[i] / 32768.0
            sumSq += s * s
        }
        return sqrt(sumSq / count).toFloat().coerceIn(0f, 1f)
    }

    /** Extracts 8-band Goertzel log-magnitude spectral fingerprint vector (L2-normalized). */
    fun extractSpectralFrame(pcm: ShortArray, offset: Int = 0, length: Int = FRAME_SIZE): FloatArray {
        val n = min(length, pcm.size - offset).coerceAtLeast(1)
        val vector = FloatArray(BAND_FREQUENCIES_HZ.size)
        var normSq = 0.0
        for (b in BAND_FREQUENCIES_HZ.indices) {
            val freq = BAND_FREQUENCIES_HZ[b]
            val k = (0.5 + (n * freq / SAMPLE_RATE_HZ)).toInt()
            val omega = (2.0 * PI * k) / n
            val coeff = 2.0 * cos(omega)
            var q0: Double
            var q1 = 0.0
            var q2 = 0.0
            for (i in 0 until n) {
                val sample = pcm[offset + i] / 32768.0
                // Hann window reduces spectral leakage
                val window = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1).coerceAtLeast(1)))
                q0 = coeff * q1 - q2 + sample * window
                q2 = q1
                q1 = q0
            }
            val power = (q1 * q1 + q2 * q2 - q1 * q2 * coeff).coerceAtLeast(0.0)
            val mag = kotlin.math.ln(1.0 + sqrt(power) * 12.0).toFloat()
            vector[b] = mag
            normSq += mag * mag
        }
        val norm = sqrt(normSq).toFloat()
        if (norm > 1e-6f) {
            for (i in vector.indices) vector[i] /= norm
        }
        return vector
    }

    /** Extracts a sequence of acoustic frames from a voiced PCM utterance (capped to 90 frames for fast DTW). */
    fun extractFeatureSequence(pcm: ShortArray): List<FloatArray> {
        if (pcm.size < FRAME_SIZE) return emptyList()
        val frames = mutableListOf<FloatArray>()
        var idx = 0
        while (idx + FRAME_SIZE <= pcm.size) {
            frames.add(extractSpectralFrame(pcm, idx, FRAME_SIZE))
            idx += FRAME_HOP
        }
        if (frames.size <= 90) return frames
        val stride = frames.size.toFloat() / 90f
        return List(90) { i -> frames[(i * stride).toInt().coerceAtMost(frames.lastIndex)] }
    }

    /** Computes normalized Dynamic Time Warping cosine similarity [0f..1f] between two utterances. */
    fun computeDtwSimilarity(seqA: List<FloatArray>, seqB: List<FloatArray>): Float {
        if (seqA.isEmpty() || seqB.isEmpty()) return 0f
        val n = seqA.size
        val m = seqB.size
        // Reject utterances with drastically mismatched lengths (> 2.5x ratio)
        val ratio = maxOf(n, m).toFloat() / min(n, m).toFloat()
        if (ratio > 2.5f) return 0f

        val dp = Array(n + 1) { FloatArray(m + 1) { Float.POSITIVE_INFINITY } }
        dp[0][0] = 0f
        val band = maxOf(kotlin.math.abs(n - m), maxOf(n, m) / 3) + 4

        for (i in 1..n) {
            val jStart = maxOf(1, i - band)
            val jEnd = min(m, i + band)
            for (j in jStart..jEnd) {
                val dist = cosineDistance(seqA[i - 1], seqB[j - 1])
                val bestPrev = min(dp[i - 1][j], min(dp[i][j - 1], dp[i - 1][j - 1]))
                dp[i][j] = dist + bestPrev
            }
        }
        val pathCost = dp[n][m] / (n + m).toFloat()
        return (1f - pathCost * 2f).coerceIn(0f, 1f)
    }

    private fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        val len = min(a.size, b.size)
        for (i in 0 until len) dot += a[i] * b[i]
        return (1f - dot.coerceIn(-1f, 1f)).coerceAtLeast(0f)
    }

    /** Maps user sensitivity [0.3..1.0] to a DTW similarity threshold (higher sensitivity = lower threshold). */
    fun thresholdForSensitivity(sensitivity: Float): Float {
        val clamped = sensitivity.coerceIn(0.3f, 1.0f)
        return (0.90f - clamped * 0.24f).coerceIn(0.64f, 0.85f)
    }
}

/**
 * Local file store for user-enrolled offline wake-word acoustic templates (excluded from cloud backup).
 */
class LocalWakeTemplateStore(private val storageFile: File) {
    fun loadTemplates(): List<AcousticWakeTemplate> {
        if (!storageFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(storageFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val phrase = obj.optString("phrase", "").trim()
                    val framesArr = obj.optJSONArray("frames") ?: continue
                    val frames = mutableListOf<FloatArray>()
                    for (f in 0 until framesArr.length()) {
                        val fArr = framesArr.optJSONArray(f) ?: continue
                        frames.add(FloatArray(fArr.length()) { idx -> fArr.optDouble(idx, 0.0).toFloat() })
                    }
                    if (phrase.isNotEmpty() && frames.isNotEmpty()) {
                        add(AcousticWakeTemplate(phrase, frames, obj.optLong("createdAt", 0L)))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read local wake templates", e)
            emptyList()
        }
    }

    fun saveTemplates(templates: List<AcousticWakeTemplate>) {
        val arr = JSONArray()
        for (tpl in templates) {
            val framesJson = JSONArray()
            for (frame in tpl.frames) {
                val fArr = JSONArray()
                for (v in frame) fArr.put(v.toDouble())
                framesJson.put(fArr)
            }
            arr.put(
                JSONObject().apply {
                    put("phrase", tpl.phrase)
                    put("createdAt", tpl.createdAt)
                    put("frames", framesJson)
                }
            )
        }
        storageFile.writeText(arr.toString())
    }

    fun clearAll() {
        if (storageFile.exists()) storageFile.delete()
    }
}

/**
 * Genuine 100% offline local keyword-spotting engine using Android AudioRecord + VAD + Goertzel-DTW.
 * Runs exclusively inside an active foreground microphone service with user-visible privacy indicator.
 */
class OfflineWakeWordDetector(
    private val context: Context,
    private val templateStore: LocalWakeTemplateStore = LocalWakeTemplateStore(
        File(context.filesDir, "humera_wake_templates.json")
    )
) : LocalWakeWordBackend {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureJob: Job? = null
    private val pausedFlag = AtomicBoolean(false)
    private val lastTriggerMs = AtomicLong(0L)

    private val _isRunning = MutableStateFlow(false)
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    override val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _enrolledTemplateCount = MutableStateFlow(templateStore.loadTemplates().size)
    override val enrolledTemplateCount: StateFlow<Int> = _enrolledTemplateCount.asStateFlow()

    private val _currentEnergyLevel = MutableStateFlow(0f)
    override val currentEnergyLevel: StateFlow<Float> = _currentEnergyLevel.asStateFlow()

    fun getTemplatesForPhrase(phrase: String): List<AcousticWakeTemplate> {
        return templateStore.loadTemplates().filter { it.phrase.equals(phrase.trim(), ignoreCase = true) }
    }

    fun clearEnrolledTemplates() {
        templateStore.clearAll()
        _enrolledTemplateCount.value = 0
    }

    /**
     * Records a 1.6-second local voice sample of [phrase] via AudioRecord and stores its acoustic
     * fingerprint locally for 100% offline keyword spotting.
     */
    @SuppressLint("MissingPermission")
    suspend fun enrollWakeSample(phrase: String): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false to "Microphone permission is required to enroll an offline wake phrase."
        }
        val minBuf = AudioRecord.getMinBufferSize(
            AcousticWakeDsp.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AcousticWakeDsp.FRAME_SIZE * 4)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                AcousticWakeDsp.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (e: Exception) {
            return false to "Unable to open microphone for enrollment: ${e.localizedMessage}"
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false to "AudioRecord failed to initialize on this device."
        }

        return try {
            val totalSamples = (AcousticWakeDsp.SAMPLE_RATE_HZ * 1.6f).toInt()
            val captured = ShortArray(totalSamples)
            var readSoFar = 0
            record.startRecording()
            while (readSoFar < totalSamples) {
                val n = record.read(captured, readSoFar, min(1024, totalSamples - readSoFar))
                if (n <= 0) break
                readSoFar += n
            }
            record.stop()

            val trimmed = trimSilence(captured.copyOf(readSoFar))
            if (trimmed.size < AcousticWakeDsp.SAMPLE_RATE_HZ / 4) {
                return false to "No clear voice detected. Speak \"$phrase\" clearly during recording."
            }
            val features = AcousticWakeDsp.extractFeatureSequence(trimmed)
            if (features.size < 8) {
                return false to "Sample too short. Please speak \"$phrase\" again."
            }

            val updated = templateStore.loadTemplates().toMutableList()
            updated.add(AcousticWakeTemplate(phrase = phrase.trim(), frames = features))
            // Keep up to 5 latest samples per phrase to bound CPU & storage
            val bounded = updated.groupBy { it.phrase.lowercase() }.values.flatMap { it.takeLast(5) }
            templateStore.saveTemplates(bounded)
            _enrolledTemplateCount.value = bounded.size
            true to "Enrolled offline voice sample for \"$phrase\" (${bounded.count { it.phrase.equals(phrase, ignoreCase = true) }} sample(s))."
        } catch (e: Exception) {
            false to "Enrollment failed: ${e.localizedMessage}"
        } finally {
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun startDetection(
        phrase: String,
        sensitivity: Float,
        onDetected: (confidence: Float) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("Microphone permission required for offline wake-word detection.")
            return
        }
        val templates = getTemplatesForPhrase(phrase)
        _enrolledTemplateCount.value = templateStore.loadTemplates().size
        if (templates.isEmpty()) {
            onError("Enroll at least 1 voice sample for \"$phrase\" in Settings -> Voice & Wake Word to enable 100% offline detection.")
            return
        }

        pausedFlag.set(false)
        _isPaused.value = false
        _isRunning.value = true

        captureJob = scope.launch {
            val minBuf = AudioRecord.getMinBufferSize(
                AcousticWakeDsp.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(AcousticWakeDsp.FRAME_SIZE * 4)

            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    AcousticWakeDsp.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (e: Exception) {
                _isRunning.value = false
                onError("Unable to start offline microphone listener: ${e.localizedMessage}")
                return@launch
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                _isRunning.value = false
                onError("Offline audio capture failed to initialize.")
                return@launch
            }

            val chunk = ShortArray(AcousticWakeDsp.FRAME_SIZE)
            val speechBuffer = ArrayList<Short>(AcousticWakeDsp.SAMPLE_RATE_HZ * 2)
            var noiseFloor = 0.015f
            var inSpeech = false
            var silenceFrames = 0
            val threshold = AcousticWakeDsp.thresholdForSensitivity(sensitivity)

            try {
                record.startRecording()
                while (isActive) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read <= 0) continue
                    if (pausedFlag.get()) {
                        _currentEnergyLevel.value = 0f
                        speechBuffer.clear()
                        inSpeech = false
                        continue
                    }

                    val rms = AcousticWakeDsp.computeRms(chunk, 0, read)
                    _currentEnergyLevel.value = (rms * 5f).coerceIn(0f, 1f)
                    val vadTrigger = (noiseFloor * 2.6f).coerceIn(0.025f, 0.14f)

                    if (rms > vadTrigger) {
                        inSpeech = true
                        silenceFrames = 0
                        if (speechBuffer.size < AcousticWakeDsp.SAMPLE_RATE_HZ * 2) {
                            for (i in 0 until read) speechBuffer.add(chunk[i])
                        }
                    } else {
                        // Slowly adapt background noise floor during silence
                        noiseFloor = noiseFloor * 0.96f + rms * 0.04f
                        if (inSpeech) {
                            silenceFrames++
                            if (speechBuffer.size < AcousticWakeDsp.SAMPLE_RATE_HZ * 2) {
                                for (i in 0 until read) speechBuffer.add(chunk[i])
                            }
                            // End of voiced utterance (~250ms silence or max 1.8s buffer)
                            if (silenceFrames >= 10 || speechBuffer.size >= (AcousticWakeDsp.SAMPLE_RATE_HZ * 1.8f).toInt()) {
                                val utterance = ShortArray(speechBuffer.size) { speechBuffer[it] }
                                speechBuffer.clear()
                                inSpeech = false
                                silenceFrames = 0

                                if (utterance.size >= AcousticWakeDsp.SAMPLE_RATE_HZ / 3) {
                                    val candidateFrames = AcousticWakeDsp.extractFeatureSequence(utterance)
                                    val bestScore = templates.maxOfOrNull { tpl ->
                                        AcousticWakeDsp.computeDtwSimilarity(candidateFrames, tpl.frames)
                                    } ?: 0f

                                    val now = System.currentTimeMillis()
                                    if (bestScore >= threshold && (now - lastTriggerMs.get()) >= 1500L) {
                                        lastTriggerMs.set(now)
                                        onDetected(bestScore)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    Log.w(TAG, "Offline wake-word loop ended", e)
                    onError("Offline wake-word interrupted: ${e.localizedMessage}")
                }
            } finally {
                _currentEnergyLevel.value = 0f
                _isRunning.value = false
                try {
                    record.stop()
                } catch (_: Exception) {
                }
                try {
                    record.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun pause() {
        pausedFlag.set(true)
        _isPaused.value = true
    }

    override fun resume() {
        pausedFlag.set(false)
        _isPaused.value = false
    }

    override fun stop() {
        captureJob?.cancel()
        captureJob = null
        pausedFlag.set(false)
        _isPaused.value = false
        _isRunning.value = false
        _currentEnergyLevel.value = 0f
    }

    private fun trimSilence(pcm: ShortArray): ShortArray {
        val frameSize = AcousticWakeDsp.FRAME_SIZE
        var start = 0
        while (start + frameSize < pcm.size && AcousticWakeDsp.computeRms(pcm, start, frameSize) < 0.02f) {
            start += frameSize
        }
        var end = pcm.size
        while (end - frameSize > start && AcousticWakeDsp.computeRms(pcm, end - frameSize, frameSize) < 0.02f) {
            end -= frameSize
        }
        return if (end > start) pcm.copyOfRange(start, end) else ShortArray(0)
    }
}
