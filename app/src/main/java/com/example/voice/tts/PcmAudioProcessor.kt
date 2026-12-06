package com.example.voice.tts

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Result of validating and parsing a RIFF/WAVE container.
 */
data class ParsedWavAudio(
    val pcmBytes: ByteArray,
    val sampleRateHertz: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
    val audioFormat: Int,
    val dataOffset: Int,
    val dataSize: Int,
    val extraChunksSkipped: List<String> = emptyList()
)

sealed class WavParseResult {
    data class Success(val audio: ParsedWavAudio) : WavParseResult()
    data class Error(val reason: String) : WavParseResult()
}

data class PcmSignalAnalysis(
    val sampleCount: Int,
    val peakAmplitude: Float,
    val rmsAmplitude: Float,
    val peakDbfs: Float,
    val rmsDbfs: Float,
    val clippingRatio: Float,
    val silentFrameRatio: Float,
    val estimatedSnrDb: Float
)

data class ProcessedPcmResult(
    val pcm16MonoBytes: ByteArray,
    val sampleRateHertz: Int,
    val inputAnalysis: PcmSignalAnalysis,
    val outputAnalysis: PcmSignalAnalysis,
    val appliedGainLinear: Float,
    val appliedGainDb: Float,
    val convertedFromStereo: Boolean,
    val resampledFromRate: Int? = null
)

/**
 * Genuine RIFF/WAVE container parser that walks arbitrary sub-chunks (fmt, LIST, INFO, JUNK,
 * fact, bext, data) with proper word alignment instead of slicing a hardcoded 44-byte offset.
 *
 * Enforces strict format validation:
 * - Only uncompressed linear PCM (audioFormat == 1), 16-bit signed little-endian, 1 or 2 channels,
 *   and 8000..48000 Hz are accepted.
 * - Rejects IEEE Float32 (audioFormat == 3), compressed codecs, 8/24/32-bit PCM, and malformed
 *   or unaligned payloads with clear diagnostic errors.
 */
object RiffWaveParser {

    const val WAVE_FORMAT_PCM = 1
    const val WAVE_FORMAT_IEEE_FLOAT = 3
    const val MIN_SAMPLE_RATE = 8_000
    const val MAX_SAMPLE_RATE = 48_000

    fun looksLikeRiffWav(bytes: ByteArray, length: Int = bytes.size): Boolean {
        return length >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() &&
            bytes[11] == 'E'.code.toByte()
    }

    /**
     * Parses a complete RIFF/WAVE payload or validates raw PCM16 if not a RIFF container.
     */
    fun parseWavOrRawPcm16(
        bytes: ByteArray,
        defaultSampleRate: Int = 24_000,
        defaultChannelCount: Int = 1
    ): WavParseResult {
        if (bytes.isEmpty()) {
            return WavParseResult.Error("Audio payload is empty.")
        }
        val startsWithRiff = bytes.size >= 4 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()

        return if (startsWithRiff) {
            parseRiffWave(bytes)
        } else {
            validateRawPcm16(bytes, defaultSampleRate, defaultChannelCount)
        }
    }

    /**
     * Parses only the RIFF/WAVE header up to the start of the `data` chunk payload.
     * Used by progressive streaming to validate format metadata before the entire response arrives.
     * Returns null if more header bytes are still needed; returns [WavParseResult.Error] on invalid format.
     */
    fun tryParseStreamingHeader(bytes: ByteArray, validLength: Int = bytes.size): WavParseResult? {
        if (validLength < 12) return null
        if (!looksLikeRiffWav(bytes, validLength)) {
            return WavParseResult.Error("Malformed RIFF header: expected RIFF/WAVE container.")
        }

        var offset = 12
        var foundFmt = false
        var audioFormat = -1
        var channelCount = -1
        var sampleRate = -1
        var bitsPerSample = -1
        val skippedChunks = mutableListOf<String>()

        while (offset + 8 <= validLength) {
            val chunkId = asciiFourCc(bytes, offset)
            val chunkSize = readUInt32LE(bytes, offset + 4)
            if (chunkSize < 0) {
                return WavParseResult.Error("Corrupted WAV chunk size in '$chunkId'.")
            }
            val payloadStart = offset + 8

            when (chunkId) {
                "fmt " -> {
                    if (chunkSize < 16) {
                        return WavParseResult.Error("Invalid WAV 'fmt ' chunk size ($chunkSize < 16).")
                    }
                    if (payloadStart + chunkSize > validLength) return null // Wait for more bytes
                    audioFormat = readUInt16LE(bytes, payloadStart)
                    channelCount = readUInt16LE(bytes, payloadStart + 2)
                    sampleRate = readInt32LE(bytes, payloadStart + 4)
                    bitsPerSample = readUInt16LE(bytes, payloadStart + 14)
                    foundFmt = true
                }
                "data" -> {
                    if (!foundFmt) {
                        return WavParseResult.Error("Malformed WAV: 'data' chunk appeared before 'fmt ' chunk.")
                    }
                    val validationError = validateFormat(audioFormat, channelCount, sampleRate, bitsPerSample)
                    if (validationError != null) return WavParseResult.Error(validationError)
                    val availableData = (validLength - payloadStart).coerceAtLeast(0)
                    val sliceLen = if (chunkSize > 0 && chunkSize < Int.MAX_VALUE.toLong()) {
                        min(availableData, chunkSize.toInt())
                    } else {
                        availableData
                    }
                    val frameBytes = channelCount * 2
                    val alignedLen = (sliceLen / frameBytes) * frameBytes
                    return WavParseResult.Success(
                        ParsedWavAudio(
                            pcmBytes = if (alignedLen > 0) bytes.copyOfRange(payloadStart, payloadStart + alignedLen) else ByteArray(0),
                            sampleRateHertz = sampleRate,
                            channelCount = channelCount,
                            bitsPerSample = bitsPerSample,
                            audioFormat = audioFormat,
                            dataOffset = payloadStart,
                            dataSize = if (chunkSize in 1..Int.MAX_VALUE.toLong()) chunkSize.toInt() else -1,
                            extraChunksSkipped = skippedChunks.toList()
                        )
                    )
                }
                else -> {
                    skippedChunks.add(chunkId)
                    if (payloadStart + chunkSize > validLength) return null // Wait for chunk body
                }
            }

            // RIFF chunks are padded to even byte boundaries
            val paddedSize = chunkSize + (chunkSize and 1L)
            val nextOffset = payloadStart.toLong() + paddedSize
            if (nextOffset > Int.MAX_VALUE) {
                return WavParseResult.Error("WAV chunk offset overflow.")
            }
            offset = nextOffset.toInt()
        }
        return null
    }

    fun parseRiffWave(bytes: ByteArray): WavParseResult {
        if (bytes.size < 12) {
            return WavParseResult.Error("WAV payload too short (${bytes.size} bytes).")
        }
        if (!looksLikeRiffWav(bytes)) {
            return WavParseResult.Error("Invalid WAV container: missing RIFF/WAVE signature.")
        }

        val riffDeclaredSize = readUInt32LE(bytes, 4)
        // Note: streaming proxies sometimes write 0xFFFFFFFF or 0 for unknown length; only reject obviously corrupt negative values
        val effectiveLimit = if (riffDeclaredSize in 12L..bytes.size.toLong()) {
            min(bytes.size, (8L + riffDeclaredSize).toInt())
        } else {
            bytes.size
        }

        var offset = 12
        var foundFmt = false
        var audioFormat = -1
        var channelCount = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataSize = -1
        val skippedChunks = mutableListOf<String>()

        while (offset + 8 <= effectiveLimit) {
            val chunkId = asciiFourCc(bytes, offset)
            val chunkSize = readUInt32LE(bytes, offset + 4)
            val payloadStart = offset + 8

            if (chunkId == "data") {
                if (!foundFmt) {
                    return WavParseResult.Error("Malformed WAV: 'data' chunk appeared before 'fmt ' chunk.")
                }
                val validationError = validateFormat(audioFormat, channelCount, sampleRate, bitsPerSample)
                if (validationError != null) return WavParseResult.Error(validationError)

                val available = (bytes.size - payloadStart).coerceAtLeast(0)
                val resolvedSize = when {
                    chunkSize <= 0L || chunkSize == 0xFFFFFFFFL -> available
                    chunkSize > available.toLong() -> available
                    else -> chunkSize.toInt()
                }
                val frameBytes = channelCount * (bitsPerSample / 8)
                if (resolvedSize < frameBytes) {
                    return WavParseResult.Error("WAV 'data' chunk contains no complete audio frames.")
                }
                val alignedSize = (resolvedSize / frameBytes) * frameBytes
                dataOffset = payloadStart
                dataSize = alignedSize
                break
            }

            if (payloadStart + chunkSize > bytes.size) {
                return WavParseResult.Error("Truncated WAV chunk '$chunkId' (declared $chunkSize bytes).")
            }

            if (chunkId == "fmt ") {
                if (chunkSize < 16) {
                    return WavParseResult.Error("Invalid WAV 'fmt ' chunk size ($chunkSize bytes).")
                }
                audioFormat = readUInt16LE(bytes, payloadStart)
                channelCount = readUInt16LE(bytes, payloadStart + 2)
                sampleRate = readInt32LE(bytes, payloadStart + 4)
                bitsPerSample = readUInt16LE(bytes, payloadStart + 14)
                foundFmt = true
            } else {
                skippedChunks.add(chunkId)
            }

            val padded = chunkSize + (chunkSize and 1L)
            val next = payloadStart.toLong() + padded
            if (next > bytes.size.toLong()) break
            offset = next.toInt()
        }

        if (!foundFmt) {
            return WavParseResult.Error("Malformed WAV: missing 'fmt ' format chunk.")
        }
        if (dataOffset < 0 || dataSize <= 0) {
            return WavParseResult.Error("Malformed WAV: missing 'data' audio chunk.")
        }

        return WavParseResult.Success(
            ParsedWavAudio(
                pcmBytes = bytes.copyOfRange(dataOffset, dataOffset + dataSize),
                sampleRateHertz = sampleRate,
                channelCount = channelCount,
                bitsPerSample = bitsPerSample,
                audioFormat = audioFormat,
                dataOffset = dataOffset,
                dataSize = dataSize,
                extraChunksSkipped = skippedChunks
            )
        )
    }

    fun validateRawPcm16(
        bytes: ByteArray,
        sampleRateHertz: Int,
        channelCount: Int = 1
    ): WavParseResult {
        if (bytes.isEmpty()) {
            return WavParseResult.Error("Raw PCM16 payload is empty.")
        }
        val err = validateFormat(WAVE_FORMAT_PCM, channelCount, sampleRateHertz, 16)
        if (err != null) return WavParseResult.Error(err)

        val frameBytes = channelCount * 2
        if (bytes.size < frameBytes) {
            return WavParseResult.Error("Raw PCM16 payload smaller than one audio frame (${bytes.size} bytes).")
        }
        val alignedSize = (bytes.size / frameBytes) * frameBytes
        val cleanBytes = if (alignedSize == bytes.size) bytes else bytes.copyOf(alignedSize)
        return WavParseResult.Success(
            ParsedWavAudio(
                pcmBytes = cleanBytes,
                sampleRateHertz = sampleRateHertz,
                channelCount = channelCount,
                bitsPerSample = 16,
                audioFormat = WAVE_FORMAT_PCM,
                dataOffset = 0,
                dataSize = alignedSize
            )
        )
    }

    private fun validateFormat(
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bitsPerSample: Int
    ): String? {
        if (audioFormat == WAVE_FORMAT_IEEE_FLOAT) {
            return "Unsupported IEEE Float32 WAV format (audioFormat=3); expected 16-bit Linear PCM (LINEAR16)."
        }
        if (audioFormat != WAVE_FORMAT_PCM) {
            return "Unsupported WAV audioFormat=$audioFormat; expected uncompressed PCM (1)."
        }
        if (bitsPerSample != 16) {
            return "Unsupported PCM bit depth ($bitsPerSample-bit); expected 16-bit PCM."
        }
        if (channelCount !in 1..2) {
            return "Unsupported WAV channel count ($channelCount); expected mono (1) or stereo (2)."
        }
        if (sampleRate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE) {
            return "Unsupported WAV sample rate (${sampleRate}Hz); expected $MIN_SAMPLE_RATE..$MAX_SAMPLE_RATE Hz."
        }
        return null
    }

    private fun asciiFourCc(bytes: ByteArray, offset: Int): String {
        return String(bytes, offset, 4, Charsets.US_ASCII)
    }

    private fun readUInt16LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readInt32LE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readUInt32LE(bytes: ByteArray, offset: Int): Long {
        return readInt32LE(bytes, offset).toLong() and 0xFFFFFFFFL
    }
}

/**
 * Safe PCM16 speech signal analyzer, stereo-to-mono mixer, linear resampler,
 * loudness normalizer, noise-gated gain controller, and soft-knee peak limiter.
 *
 * Designed specifically for neural speech output:
 * - Never blindly boosts silence/noise floors.
 * - Never hard-clips peaks (soft-knee limiter keeps output strictly below ceiling).
 * - Never speeds up or pitch-shifts neural audio.
 * - Adds micro fade-in/fade-out ramps at chunk boundaries to eliminate inter-chunk clicks.
 */
object PcmAudioProcessor {

    const val DEFAULT_TARGET_SPEECH_RMS = 0.16f // ~ -15.9 dBFS: clear, natural voice loudness
    const val DEFAULT_MAX_GAIN_LINEAR = 2.8f    // Up to +8.9 dB safe loudness lift
    const val DEFAULT_SOFT_CEILING = 0.94f      // Headroom below 0 dBFS to prevent DAC inter-sample clipping
    private const val NOISE_GATE_RMS = 0.004f   // ~ -48 dBFS: never amplify near-silent frames
    private const val SILENT_FRAME_RMS = 0.008f // ~ -42 dBFS
    private const val CLIP_THRESHOLD_SAMPLE = 32_760

    /**
     * Converts interleaved 16-bit stereo PCM (L0, R0, L1, R1...) to mono PCM16 via safe (L + R) / 2 averaging.
     */
    fun stereoToMonoPcm16(stereoBytes: ByteArray): ByteArray {
        val frameCount = stereoBytes.size / 4
        if (frameCount <= 0) return ByteArray(0)
        val mono = ByteArray(frameCount * 2)
        var inIdx = 0
        var outIdx = 0
        for (i in 0 until frameCount) {
            val left = readSampleLE(stereoBytes, inIdx).toInt()
            val right = readSampleLE(stereoBytes, inIdx + 2).toInt()
            val mixed = ((left + right) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            writeSampleLE(mono, outIdx, mixed.toShort())
            inIdx += 4
            outIdx += 2
        }
        return mono
    }

    /**
     * Linearly resamples mono 16-bit PCM from [sourceRate] to [targetRate] while preserving exact pitch & timing.
     */
    fun resampleMonoPcm16(pcmBytes: ByteArray, sourceRate: Int, targetRate: Int): ByteArray {
        if (sourceRate <= 0 || targetRate <= 0 || sourceRate == targetRate) return pcmBytes
        val srcSamples = pcmBytes.size / 2
        if (srcSamples < 2) return pcmBytes
        val dstSamples = ((srcSamples.toLong() * targetRate.toLong()) / sourceRate.toLong()).toInt().coerceAtLeast(1)
        val out = ByteArray(dstSamples * 2)
        val ratio = (srcSamples - 1).toDouble() / (dstSamples - 1).coerceAtLeast(1).toDouble()

        for (i in 0 until dstSamples) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, srcSamples - 1)
            val idx1 = (idx0 + 1).coerceAtMost(srcSamples - 1)
            val frac = pos - idx0
            val s0 = readSampleLE(pcmBytes, idx0 * 2).toDouble()
            val s1 = readSampleLE(pcmBytes, idx1 * 2).toDouble()
            val interp = (s0 + (s1 - s0) * frac).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            writeSampleLE(out, i * 2, interp.toShort())
        }
        return out
    }

    /**
     * Measures Peak, RMS, dBFS, clipping ratio, silent-frame ratio, and estimated speech-to-noise-floor SNR.
     */
    fun analyzeMonoPcm16(pcmBytes: ByteArray, sampleRateHertz: Int = 24_000): PcmSignalAnalysis {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) {
            return PcmSignalAnalysis(
                sampleCount = 0,
                peakAmplitude = 0f,
                rmsAmplitude = 0f,
                peakDbfs = -96f,
                rmsDbfs = -96f,
                clippingRatio = 0f,
                silentFrameRatio = 1f,
                estimatedSnrDb = 0f
            )
        }

        var peakAbs = 0
        var sumSq = 0.0
        var clippedCount = 0

        val frameLen = (sampleRateHertz / 50).coerceIn(160, 960) // ~20ms analysis window
        var totalFrames = 0
        var silentFrames = 0
        val frameRmsValues = ArrayList<Float>((sampleCount / frameLen) + 1)

        var idx = 0
        while (idx < sampleCount) {
            val end = min(idx + frameLen, sampleCount)
            var frameSumSq = 0.0
            for (sIdx in idx until end) {
                val sample = readSampleLE(pcmBytes, sIdx * 2).toInt()
                val absVal = abs(sample)
                if (absVal > peakAbs) peakAbs = absVal
                if (absVal >= CLIP_THRESHOLD_SAMPLE) clippedCount++
                val norm = sample / 32768.0
                val sq = norm * norm
                sumSq += sq
                frameSumSq += sq
            }
            val frameRms = sqrt(frameSumSq / (end - idx).coerceAtLeast(1)).toFloat()
            frameRmsValues.add(frameRms)
            totalFrames++
            if (frameRms < SILENT_FRAME_RMS) silentFrames++
            idx = end
        }

        val peakNorm = (peakAbs / 32768.0).toFloat().coerceIn(0f, 1f)
        val rmsNorm = sqrt(sumSq / sampleCount).toFloat().coerceIn(0f, 1f)
        val clippingRatio = clippedCount.toFloat() / sampleCount.toFloat()
        val silentRatio = if (totalFrames > 0) silentFrames.toFloat() / totalFrames.toFloat() else 1f

        val snrDb = if (frameRmsValues.size >= 4) {
            val sorted = frameRmsValues.sorted()
            val noiseFloor = sorted[(sorted.size * 0.15).toInt().coerceIn(0, sorted.lastIndex)].coerceAtLeast(1e-5f)
            val speechLevel = sorted[(sorted.size * 0.85).toInt().coerceIn(0, sorted.lastIndex)].coerceAtLeast(noiseFloor)
            (20.0 * log10(speechLevel.toDouble() / noiseFloor.toDouble())).toFloat().coerceIn(0f, 96f)
        } else 0f

        return PcmSignalAnalysis(
            sampleCount = sampleCount,
            peakAmplitude = peakNorm,
            rmsAmplitude = rmsNorm,
            peakDbfs = amplitudeToDbfs(peakNorm),
            rmsDbfs = amplitudeToDbfs(rmsNorm),
            clippingRatio = clippingRatio,
            silentFrameRatio = silentRatio,
            estimatedSnrDb = snrDb
        )
    }

    /**
     * Full safe PCM pipeline:
     * 1) Converts stereo to mono properly if needed.
     * 2) Resamples cleanly if [targetSampleRate] differs from [sourceSampleRate].
     * 3) Measures input loudness & noise floor.
     * 4) Applies safe speech loudness normalization + smooth gain envelope + soft-knee peak limiting.
     * 5) Applies subtle boundary fade ramps to prevent clicks between chunks.
     */
    fun processForPlayback(
        pcmBytes: ByteArray,
        sourceSampleRate: Int,
        channelCount: Int = 1,
        targetSampleRate: Int = sourceSampleRate,
        userGainMultiplier: Float = 1.0f,
        targetRms: Float = DEFAULT_TARGET_SPEECH_RMS,
        maxGainLinear: Float = DEFAULT_MAX_GAIN_LINEAR,
        ceiling: Float = DEFAULT_SOFT_CEILING,
        applyBoundaryRamp: Boolean = true
    ): ProcessedPcmResult {
        val convertedStereo = channelCount == 2
        val monoBytes = if (convertedStereo) stereoToMonoPcm16(pcmBytes) else pcmBytes
        val resampledFrom = if (targetSampleRate != sourceSampleRate && targetSampleRate > 0) sourceSampleRate else null
        val workingBytes = if (resampledFrom != null) {
            resampleMonoPcm16(monoBytes, sourceSampleRate, targetSampleRate)
        } else {
            monoBytes
        }
        val finalRate = if (resampledFrom != null) targetSampleRate else sourceSampleRate
        val inputAnalysis = analyzeMonoPcm16(workingBytes, finalRate)

        val sampleCount = workingBytes.size / 2
        if (sampleCount <= 0) {
            return ProcessedPcmResult(
                pcm16MonoBytes = ByteArray(0),
                sampleRateHertz = finalRate,
                inputAnalysis = inputAnalysis,
                outputAnalysis = inputAnalysis,
                appliedGainLinear = 1f,
                appliedGainDb = 0f,
                convertedFromStereo = convertedStereo,
                resampledFromRate = resampledFrom
            )
        }

        // Compute active-speech RMS so long pauses don't cause excessive gain
        val activeRms = computeActiveSpeechRms(workingBytes, sampleCount, finalRate)
        val clampedUserGain = userGainMultiplier.coerceIn(0.25f, 1.5f)
        val desiredGain = if (activeRms < NOISE_GATE_RMS || inputAnalysis.silentFrameRatio > 0.96f) {
            // Do NOT amplify near-silent/noise-only segments
            1.0f
        } else {
            ((targetRms / activeRms) * clampedUserGain).coerceIn(0.35f, maxGainLinear)
        }

        val outBytes = ByteArray(sampleCount * 2)
        val kneeStart = (ceiling * 0.85f).coerceIn(0.5f, ceiling)
        val kneeRange = (ceiling - kneeStart).coerceAtLeast(0.05f)
        val rampSamples = if (applyBoundaryRamp) ((finalRate * 0.003f).toInt()).coerceIn(16, sampleCount / 4) else 0

        // Smooth gain ramp over first 8ms to prevent any step-change pop
        val gainSmoothSamples = ((finalRate * 0.008f).toInt()).coerceIn(1, sampleCount)

        for (i in 0 until sampleCount) {
            val rawNorm = readSampleLE(workingBytes, i * 2) / 32768.0
            val smoothAlpha = if (i < gainSmoothSamples) {
                i.toDouble() / gainSmoothSamples.toDouble()
            } else 1.0
            val currentGain = 1.0 + (desiredGain.toDouble() - 1.0) * smoothAlpha

            var scaled = rawNorm * currentGain

            // Soft-knee peak limiter: linear below kneeStart, smoothly compressed below ceiling (zero hard clip)
            val absScaled = abs(scaled)
            if (absScaled > kneeStart) {
                val excess = (absScaled - kneeStart) / kneeRange
                val limited = kneeStart + kneeRange * tanh(excess)
                scaled = if (scaled >= 0.0) limited else -limited
            }

            // Micro fade-in / fade-out at chunk boundaries to avoid inter-chunk clicks
            if (rampSamples > 0) {
                if (i < rampSamples) {
                    scaled *= (i.toDouble() / rampSamples.toDouble())
                } else if (i >= sampleCount - rampSamples) {
                    val remaining = (sampleCount - 1 - i).coerceAtLeast(0)
                    scaled *= (remaining.toDouble() / rampSamples.toDouble())
                }
            }

            val finalInt = (scaled * 32767.0).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt() + 1, Short.MAX_VALUE.toInt() - 1)
            writeSampleLE(outBytes, i * 2, finalInt.toShort())
        }

        val outputAnalysis = analyzeMonoPcm16(outBytes, finalRate)
        val appliedGainDb = (20.0 * log10(desiredGain.toDouble().coerceAtLeast(1e-4))).toFloat()

        return ProcessedPcmResult(
            pcm16MonoBytes = outBytes,
            sampleRateHertz = finalRate,
            inputAnalysis = inputAnalysis,
            outputAnalysis = outputAnalysis,
            appliedGainLinear = desiredGain,
            appliedGainDb = appliedGainDb,
            convertedFromStereo = convertedStereo,
            resampledFromRate = resampledFrom
        )
    }

    private fun computeActiveSpeechRms(pcmBytes: ByteArray, sampleCount: Int, sampleRate: Int): Float {
        val frameLen = (sampleRate / 50).coerceIn(160, 960)
        var activeSumSq = 0.0
        var activeSamples = 0
        var idx = 0
        while (idx < sampleCount) {
            val end = min(idx + frameLen, sampleCount)
            var frameSumSq = 0.0
            for (s in idx until end) {
                val n = readSampleLE(pcmBytes, s * 2) / 32768.0
                frameSumSq += n * n
            }
            val frameRms = sqrt(frameSumSq / (end - idx).coerceAtLeast(1))
            if (frameRms >= SILENT_FRAME_RMS) {
                activeSumSq += frameSumSq
                activeSamples += (end - idx)
            }
            idx = end
        }
        return if (activeSamples > 0) {
            sqrt(activeSumSq / activeSamples).toFloat()
        } else {
            analyzeMonoPcm16(pcmBytes, sampleRate).rmsAmplitude
        }
    }

    fun amplitudeToDbfs(amplitude: Float): Float {
        if (amplitude <= 1e-5f) return -96f
        return (20.0 * ln(amplitude.toDouble()) / ln(10.0)).toFloat().coerceIn(-96f, 0f)
    }

    fun readSampleLE(bytes: ByteArray, offset: Int): Short {
        val lo = bytes[offset].toInt() and 0xFF
        val hi = bytes[offset + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }

    fun writeSampleLE(bytes: ByteArray, offset: Int, sample: Short) {
        val v = sample.toInt()
        bytes[offset] = (v and 0xFF).toByte()
        bytes[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
}
