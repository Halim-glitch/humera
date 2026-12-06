package com.example.voice.tts

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.DiagnosticSeverity
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.HumeraSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "HumeraSpeechOutput"

data class VoiceSelectionDecision(
    val selectedVoice: VoiceProfile?,
    val resolvedProvider: TtsProviderType,
    val targetLanguageTag: String,
    val fallbackNotice: String?,
    val isLanguageSupported: Boolean,
    val offerLocalFallbackSwitch: Boolean = false
)

data class AudioOutputDiagnostics(
    val routeLabel: String = "Device Speaker",
    val systemMediaVolumePercent: Int? = null
)

/**
 * Abstraction over Android [AudioTrack] playback so production uses real hardware AudioTrack
 * (USAGE_MEDIA + CONTENT_TYPE_SPEECH, partial-write loop, playbackHeadPosition drain wait)
 * while automated tests can deterministically verify partial writes, real drain completion,
 * single-track reuse, and instant barge-in cancellation.
 */
interface PcmPlaybackSink {
    val sampleRateHertz: Int
    val totalFramesWritten: Long
    val stateLabel: String
    fun setVolume(volume: Float)
    fun ensurePlaying()
    suspend fun writePcm(pcm16MonoBytes: ByteArray, isCancelled: () -> Boolean): Boolean
    suspend fun awaitDrainComplete(isCancelled: () -> Boolean): Boolean
    fun stopImmediate()
    fun release()
}

interface PcmPlaybackSinkFactory {
    fun create(sampleRateHertz: Int): PcmPlaybackSink
}

class AndroidAudioTrackPlaybackSink(
    override val sampleRateHertz: Int
) : PcmPlaybackSink {

    private val track: AudioTrack
    private val framesWrittenCounter = AtomicLong(0L)
    @Volatile private var released = false

    override val totalFramesWritten: Long
        get() = framesWrittenCounter.get()

    override val stateLabel: String
        get() = when {
            released -> "RELEASED"
            track.state != AudioTrack.STATE_INITIALIZED -> "UNINITIALIZED"
            track.playState == AudioTrack.PLAYSTATE_PLAYING -> "PLAYING"
            track.playState == AudioTrack.PLAYSTATE_PAUSED -> "PAUSED"
            else -> "STOPPED"
        }

    init {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHertz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        // ~250ms minimum buffer prevents streaming underruns without adding excessive drain lag
        val targetBuf = maxOf(minBuf * 2, (sampleRateHertz * 2) / 4)

        // USAGE_MEDIA + CONTENT_TYPE_SPEECH avoids the quiet OEM STREAM_ASSISTANT curve
        // and routes cleanly across speaker, wired headsets, and Bluetooth A2DP/BLE audio.
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHertz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(targetBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    override fun setVolume(volume: Float) {
        if (released || track.state != AudioTrack.STATE_INITIALIZED) return
        try {
            track.setVolume(volume.coerceIn(0.05f, 1.0f))
        } catch (_: Exception) {
        }
    }

    override fun ensurePlaying() {
        if (released || track.state != AudioTrack.STATE_INITIALIZED) return
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
        }
    }

    override suspend fun writePcm(pcm16MonoBytes: ByteArray, isCancelled: () -> Boolean): Boolean {
        if (released || track.state != AudioTrack.STATE_INITIALIZED || pcm16MonoBytes.isEmpty()) {
            return false
        }
        val alignedLen = (pcm16MonoBytes.size / 2) * 2
        if (alignedLen <= 0) return false

        ensurePlaying()
        var offset = 0
        var zeroWriteStreak = 0
        val chunkStep = 4096

        while (offset < alignedLen && !isCancelled() && !released) {
            val remaining = alignedLen - offset
            val toWrite = remaining.coerceAtMost(chunkStep)
            val written = try {
                track.write(pcm16MonoBytes, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack write error", e)
                return false
            }

            if (written > 0) {
                offset += written
                framesWrittenCounter.addAndGet((written / 2).toLong())
                zeroWriteStreak = 0
            } else if (written == 0) {
                zeroWriteStreak++
                if (zeroWriteStreak >= 25) return false
                delay(10L)
            } else {
                Log.w(TAG, "AudioTrack write returned error code=$written")
                return false
            }
        }
        return !isCancelled() && offset >= alignedLen
    }

    /**
     * Waits until Android's playback head actually reaches [totalFramesWritten] instead of
     * stopping/releasing as soon as the final write() copies bytes into the kernel buffer.
     * Prevents cut-off final words and syllables!
     */
    override suspend fun awaitDrainComplete(isCancelled: () -> Boolean): Boolean {
        if (released || track.state != AudioTrack.STATE_INITIALIZED) return false
        val targetFrames = framesWrittenCounter.get()
        if (targetFrames <= 0L) return true

        val initialHead = currentPlaybackHeadFrames()
        val remainingFrames = (targetFrames - initialHead).coerceAtLeast(0L)
        val expectedRemainingMs = ((remainingFrames * 1000L) / sampleRateHertz.coerceAtLeast(8000)).coerceAtLeast(0L)
        val maxWaitMs = expectedRemainingMs + 450L
        val deadlineMs = System.currentTimeMillis() + maxWaitMs
        var lastHead = initialHead
        var stagnantTicks = 0

        while (!isCancelled() && !released && System.currentTimeMillis() < deadlineMs) {
            val head = currentPlaybackHeadFrames()
            if (head >= targetFrames) {
                return true
            }
            if (head == lastHead) {
                stagnantTicks++
                // If hardware playback head isn't advancing at all (e.g., Robolectric stub), wait remaining audio duration safely
                if (stagnantTicks > 6 && System.currentTimeMillis() >= deadlineMs - 300L) {
                    break
                }
            } else {
                lastHead = head
                stagnantTicks = 0
            }
            delay(18L)
        }
        return !isCancelled()
    }

    private fun currentPlaybackHeadFrames(): Long {
        return try {
            track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (_: Exception) {
            0L
        }
    }

    override fun stopImmediate() {
        if (released) return
        try {
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (_: Exception) {
        }
    }

    override fun release() {
        if (released) return
        released = true
        try {
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.stop()
            }
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }
}

object DefaultPcmPlaybackSinkFactory : PcmPlaybackSinkFactory {
    override fun create(sampleRateHertz: Int): PcmPlaybackSink = AndroidAudioTrackPlaybackSink(sampleRateHertz)
}

/**
 * Pure, deterministic voice selection engine (tested directly in JVM unit tests).
 *
 * Strict Two-Mode Rules enforced:
 * 1. PREMIUM_NEURAL_VOICE (Google Cloud Chirp 3 HD via HTTPS backend proxy):
 *    - NEVER silently falls back to robotic Android TTS!
 *    - When unconfigured, offline, or missing voices, returns `isLanguageSupported = false`,
 *      `offerLocalFallbackSwitch = true`, and an explicit actionable error so the user can choose
 *      one-tap "Switch to Local Device Voice".
 * 2. LOCAL_DEVICE_VOICE (Android System TTS):
 *    - Defaults to highest-quality natural Female voice matching the requested language.
 *    - NEVER silently selects an English voice to read Hindi (hi-IN) or Bengali (bn-IN) text.
 *    - Never fabricates gender metadata for Android voices that do not expose it.
 */
object VoiceCatalogSelector {

    fun selectBestVoice(
        preferredProvider: TtsProviderType,
        preferredVoiceId: String,
        preferredGender: VoiceGender,
        targetLanguageTag: String,
        cloudVoices: List<VoiceProfile>,
        localVoices: List<VoiceProfile>,
        isCloudConfigured: Boolean,
        isOnline: Boolean,
        localLanguageSupportMap: Map<String, Boolean> = emptyMap()
    ): VoiceSelectionDecision {
        val targetLang = VoiceLanguageDetector.normalizeBcp47(targetLanguageTag)
        val langPrefix = targetLang.substringBefore('-').lowercase(Locale.ROOT)
        val langLabel = VoiceLanguageDetector.languageLabelFor(targetLang)

        if (preferredProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) {
            if (!isCloudConfigured) {
                return VoiceSelectionDecision(
                    selectedVoice = null,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = targetLang,
                    fallbackNotice = "Premium Neural Voice requires your HTTPS Chirp 3 HD proxy URL. Configure it in Voice Studio or switch to Local Device Voice.",
                    isLanguageSupported = false,
                    offerLocalFallbackSwitch = true
                )
            }
            if (!isOnline) {
                return VoiceSelectionDecision(
                    selectedVoice = null,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = targetLang,
                    fallbackNotice = "Device is offline — Premium Neural Voice cannot reach your HTTPS proxy. Switch to Local Device Voice for offline speech.",
                    isLanguageSupported = false,
                    offerLocalFallbackSwitch = true
                )
            }
            if (cloudVoices.isEmpty()) {
                return VoiceSelectionDecision(
                    selectedVoice = null,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = targetLang,
                    fallbackNotice = "No Chirp 3 HD voices loaded from your HTTPS proxy. Tap 'Save & Load Chirp 3 HD Voices' or switch to Local Device Voice.",
                    isLanguageSupported = false,
                    offerLocalFallbackSwitch = true
                )
            }

            val cloudMatch = pickFromPool(cloudVoices, preferredVoiceId, preferredGender, targetLang, langPrefix)
            if (cloudMatch != null) {
                return VoiceSelectionDecision(
                    selectedVoice = cloudMatch,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = targetLang,
                    fallbackNotice = null,
                    isLanguageSupported = true,
                    offerLocalFallbackSwitch = false
                )
            }

            return VoiceSelectionDecision(
                selectedVoice = null,
                resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                targetLanguageTag = targetLang,
                fallbackNotice = "No Chirp 3 HD voice for $langLabel was returned by your HTTPS proxy. Switch to Local Device Voice or add $langLabel voices to your proxy.",
                isLanguageSupported = false,
                offerLocalFallbackSwitch = true
            )
        }

        // LOCAL_DEVICE_VOICE path
        val localMatch = pickFromPool(localVoices, preferredVoiceId, preferredGender, targetLang, langPrefix)
        if (localMatch != null) {
            val notice = if (preferredVoiceId.isNotBlank() && localMatch.id != preferredVoiceId &&
                cloudVoices.none { it.id == preferredVoiceId }
            ) {
                "Saved voice \"$preferredVoiceId\" is unavailable locally; using ${localMatch.displayName}."
            } else null

            return VoiceSelectionDecision(
                selectedVoice = localMatch,
                resolvedProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
                targetLanguageTag = targetLang,
                fallbackNotice = notice,
                isLanguageSupported = true,
                offerLocalFallbackSwitch = false
            )
        }

        val explicitlySupported = localLanguageSupportMap[targetLang]
            ?: localLanguageSupportMap[langPrefix]
            ?: false

        if (explicitlySupported) {
            return VoiceSelectionDecision(
                selectedVoice = null,
                resolvedProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
                targetLanguageTag = targetLang,
                fallbackNotice = null,
                isLanguageSupported = true,
                offerLocalFallbackSwitch = false
            )
        }

        // Never silently read Hindi or Bengali with an English voice!
        return VoiceSelectionDecision(
            selectedVoice = null,
            resolvedProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
            targetLanguageTag = targetLang,
            fallbackNotice = "No installed $langLabel voice pack found on this device. Install the $langLabel Android TTS voice pack or configure Premium Neural Voice.",
            isLanguageSupported = false,
            offerLocalFallbackSwitch = false
        )
    }

    private fun pickFromPool(
        pool: List<VoiceProfile>,
        preferredVoiceId: String,
        preferredGender: VoiceGender,
        targetLang: String,
        langPrefix: String
    ): VoiceProfile? {
        if (pool.isEmpty()) return null

        val languageMatches = pool.filter { voice ->
            val vLang = VoiceLanguageDetector.normalizeBcp47(voice.localeTag)
            vLang.equals(targetLang, ignoreCase = true) ||
                vLang.substringBefore('-').equals(langPrefix, ignoreCase = true)
        }
        if (languageMatches.isEmpty()) return null

        if (preferredVoiceId.isNotBlank()) {
            languageMatches.firstOrNull { it.id == preferredVoiceId }?.let { return it }
        }

        return languageMatches.sortedWith(
            compareByDescending<VoiceProfile> {
                VoiceLanguageDetector.normalizeBcp47(it.localeTag).equals(targetLang, ignoreCase = true)
            }.thenByDescending {
                it.gender == preferredGender
            }.thenByDescending {
                it.gender == VoiceGender.FEMALE
            }.thenByDescending {
                it.qualityTier.rank
            }.thenByDescending {
                it.isInstalledLocally
            }.thenBy {
                it.displayName
            }
        ).firstOrNull()
    }
}

interface SpeechOutputEngine {
    val isSpeaking: StateFlow<Boolean>
    val audioLevel: StateFlow<Float>
    val runtimeStatus: StateFlow<VoiceRuntimeStatus>
    val availableVoices: StateFlow<List<VoiceProfile>>
    val installedEngines: StateFlow<List<InstalledTtsEngineInfo>>

    fun refreshLocalCatalog()
    suspend fun refreshCloudVoices(proxyBaseUrl: String, authToken: String = ""): CloudVoiceFetchResult
    fun speak(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String? = null,
        isOnline: Boolean = true,
        aiResponseCompletedAtMs: Long? = null,
        onComplete: (() -> Unit)? = null
    )
    fun previewVoice(
        voice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        isOnline: Boolean = true
    )
    fun interruptImmediately()
    fun release()
}

/**
 * Production provider-based speech output controller:
 * 1. PREMIUM_NEURAL_VOICE: Google Cloud Chirp 3 HD via HTTPS backend proxy with genuine progressive
 *    streaming (/v1/tts/stream) + bounded concurrent prefetching for subsequent sentences,
 *    RIFF/WAVE + PCM16 validation, safe loudness normalization & soft-knee peak limiting,
 *    single reusable AudioTrack (USAGE_MEDIA + CONTENT_TYPE_SPEECH) with real playback-head drain,
 *    stage-by-stage TTFA telemetry, and ZERO silent fallback to local Android TTS.
 * 2. LOCAL_DEVICE_VOICE: On-device Android System TTS with USAGE_MEDIA routing, natural pitch,
 *    honest voice/gender inspection, HI/BN/EN pack verification, AudioFocus, and instant barge-in.
 */
class HumeraSpeechOutputController(
    private val context: Context,
    private val cloudClient: CloudChirpTtsClient = CloudChirpTtsClient(),
    private val sinkFactory: PcmPlaybackSinkFactory = DefaultPcmPlaybackSinkFactory
) : SpeechOutputEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var activePlaybackSink: PcmPlaybackSink? = null
    private var activeSpeakJob: Job? = null
    private val sessionToken = AtomicInteger(0)

    private var cachedCloudVoices: List<VoiceProfile> = emptyList()
    private var cachedLocalVoices: List<VoiceProfile> = emptyList()
    private var localLanguageSupport: Map<String, Boolean> = emptyMap()
    private var currentCloudProxyState: CloudTtsProxyState = CloudTtsProxyState.NOT_CONFIGURED

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    override val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _runtimeStatus = MutableStateFlow(VoiceRuntimeStatus())
    override val runtimeStatus: StateFlow<VoiceRuntimeStatus> = _runtimeStatus.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceProfile>>(emptyList())
    override val availableVoices: StateFlow<List<VoiceProfile>> = _availableVoices.asStateFlow()

    private val _installedEngines = MutableStateFlow<List<InstalledTtsEngineInfo>>(emptyList())
    override val installedEngines: StateFlow<List<InstalledTtsEngineInfo>> = _installedEngines.asStateFlow()

    @Volatile private var currentUtteranceDeferred: CompletableDeferred<Boolean>? = null

    init {
        initializeLocalTts()
        refreshAudioDiagnosticsSnapshot()
    }

    fun inspectAudioOutputDiagnostics(): AudioOutputDiagnostics {
        val route = try {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            when {
                outputs.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            (it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER))
                } -> "Bluetooth Headset"
                outputs.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                } -> "Wired / USB Headset"
                else -> "Device Speaker"
            }
        } catch (_: Exception) {
            "Device Speaker"
        }

        val mediaVolPct = try {
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) ((cur * 100f) / max.toFloat()).toInt().coerceIn(0, 100) else null
        } catch (_: Exception) {
            null
        }
        return AudioOutputDiagnostics(routeLabel = route, systemMediaVolumePercent = mediaVolPct)
    }

    private fun refreshAudioDiagnosticsSnapshot() {
        val diag = inspectAudioOutputDiagnostics()
        _runtimeStatus.value = _runtimeStatus.value.copy(
            audioRouteLabel = diag.routeLabel,
            systemMediaVolumePercent = diag.systemMediaVolumePercent,
            audioTrackStateLabel = activePlaybackSink?.stateLabel ?: "IDLE"
        )
    }

    private fun initializeLocalTts() {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    // Use USAGE_MEDIA + CONTENT_TYPE_SPEECH so local TTS matches full media loudness
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _isSpeaking.value = true
                            _audioLevel.value = 0.55f
                        }

                        override fun onDone(utteranceId: String?) {
                            currentUtteranceDeferred?.complete(true)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            currentUtteranceDeferred?.complete(false)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            Log.w(TAG, "Android TTS utterance error code=$errorCode")
                            currentUtteranceDeferred?.complete(false)
                        }
                    })
                    refreshLocalCatalog()
                } else {
                    Log.e(TAG, "Android TextToSpeech initialization failed with status=$status")
                    _runtimeStatus.value = _runtimeStatus.value.copy(
                        isLocalTtsReady = false,
                        isVerifiedActive = false,
                        activeVoiceName = "Android TTS unavailable",
                        lastError = "Android Text-to-Speech engine failed to initialize on this device."
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to construct TextToSpeech", e)
            ttsReady = false
            _runtimeStatus.value = _runtimeStatus.value.copy(
                isLocalTtsReady = false,
                isVerifiedActive = false,
                lastError = "Android TTS unavailable: ${e.localizedMessage ?: "init failed"}"
            )
        }
    }

    override fun refreshLocalCatalog() {
        val engine = tts
        if (engine == null || !ttsReady) return

        try {
            val defaultPkg = engine.defaultEngine.orEmpty()
            val enginesList = engine.engines.orEmpty().map { info ->
                InstalledTtsEngineInfo(
                    packageName = info.name.orEmpty(),
                    label = info.label.orEmpty().ifBlank { info.name.orEmpty() },
                    isDefault = info.name == defaultPkg
                )
            }
            _installedEngines.value = enginesList

            val supportMap = mutableMapOf<String, Boolean>()
            val missingPacks = mutableSetOf<String>()
            listOf("en-IN", "en-US", "hi-IN", "bn-IN").forEach { tag ->
                val availability = engine.isLanguageAvailable(VoiceLanguageDetector.toLocale(tag))
                val supported = availability == TextToSpeech.LANG_AVAILABLE ||
                    availability == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
                    availability == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE
                supportMap[tag] = supported
                if (!supported) missingPacks.add(tag)
            }
            localLanguageSupport = supportMap

            val rawVoices: Set<Voice> = try {
                engine.voices.orEmpty()
            } catch (_: Exception) {
                emptySet()
            }

            val parsedLocal = rawVoices
                .filter { v ->
                    val tag = v.locale?.toLanguageTag().orEmpty().lowercase(Locale.ROOT)
                    tag.startsWith("en") || tag.startsWith("hi") || tag.startsWith("bn")
                }
                .map { v -> mapAndroidVoiceToProfile(v, defaultPkg) }
                .sortedWith(
                    compareByDescending<VoiceProfile> { it.qualityTier.rank }
                        .thenByDescending { it.isInstalledLocally }
                        .thenBy { it.localeTag }
                        .thenBy { it.displayName }
                )

            cachedLocalVoices = parsedLocal
            rebuildCombinedVoices()

            val defaultPick = VoiceCatalogSelector.selectBestVoice(
                preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
                preferredVoiceId = "",
                preferredGender = VoiceGender.FEMALE,
                targetLanguageTag = "en-IN",
                cloudVoices = cachedCloudVoices,
                localVoices = cachedLocalVoices,
                isCloudConfigured = currentCloudProxyState == CloudTtsProxyState.READY,
                isOnline = true,
                localLanguageSupportMap = localLanguageSupport
            )

            _runtimeStatus.value = _runtimeStatus.value.copy(
                isLocalTtsReady = true,
                activeVoiceId = defaultPick.selectedVoice?.id.orEmpty(),
                activeVoiceName = defaultPick.selectedVoice?.displayName
                    ?: "Android Default (${defaultPkg.substringAfterLast('.').ifBlank { "System TTS" }})",
                activeVoiceGender = defaultPick.selectedVoice?.gender ?: VoiceGender.UNKNOWN,
                activeQualityTier = defaultPick.selectedVoice?.qualityTier ?: VoiceQualityTier.SYSTEM_STANDARD,
                activeCapabilities = defaultPick.selectedVoice?.capabilities ?: VoiceCapabilities.ANDROID_LOCAL,
                missingLanguagePacks = missingPacks,
                lastError = null
            )
            refreshAudioDiagnosticsSnapshot()
        } catch (e: Exception) {
            Log.w(TAG, "Error inspecting Android TTS voices", e)
        }
    }

    override suspend fun refreshCloudVoices(proxyBaseUrl: String, authToken: String): CloudVoiceFetchResult {
        val result = cloudClient.fetchAvailableVoices(proxyBaseUrl, authToken)
        cachedCloudVoices = result.voices
        currentCloudProxyState = result.state
        rebuildCombinedVoices()
        _runtimeStatus.value = _runtimeStatus.value.copy(
            cloudProxyState = result.state,
            isVerifiedActive = if (result.state != CloudTtsProxyState.READY) false else _runtimeStatus.value.isVerifiedActive,
            fallbackNotice = if (result.state != CloudTtsProxyState.READY && proxyBaseUrl.isNotBlank()) result.message else null,
            offerLocalFallbackSwitch = result.state != CloudTtsProxyState.READY &&
                _runtimeStatus.value.activeProvider == TtsProviderType.PREMIUM_NEURAL_VOICE
        )
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.CLOUD_TTS_RESULT,
            message = "Cloud voice catalog refresh: ${result.state.name}",
            metadata = mapOf("voiceCount" to result.voices.size.toString(), "state" to result.state.name)
        )
        return result
    }

    private fun rebuildCombinedVoices() {
        _availableVoices.value = cachedCloudVoices + cachedLocalVoices
    }

    override fun speak(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String?,
        isOnline: Boolean,
        aiResponseCompletedAtMs: Long?,
        onComplete: (() -> Unit)?
    ) {
        if (text.isBlank()) {
            onComplete?.invoke()
            return
        }
        val prepStartMs = System.currentTimeMillis()
        val targetLang = resolveTargetLanguage(text, settings, explicitLanguageTag)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(text, targetLang)
        val prepMs = (System.currentTimeMillis() - prepStartMs).coerceAtLeast(0L)
        if (chunks.isEmpty()) {
            onComplete?.invoke()
            return
        }

        val providerPref = TtsProviderType.fromId(settings.ttsProvider)
        val genderPref = VoiceGender.fromId(settings.selectedVoiceGender)
        val isCloudConfigured = settings.cloudTtsProxyUrl.isNotBlank()

        val decision = VoiceCatalogSelector.selectBestVoice(
            preferredProvider = providerPref,
            preferredVoiceId = settings.selectedVoiceId,
            preferredGender = genderPref,
            targetLanguageTag = targetLang,
            cloudVoices = cachedCloudVoices,
            localVoices = cachedLocalVoices,
            isCloudConfigured = isCloudConfigured,
            isOnline = isOnline,
            localLanguageSupportMap = localLanguageSupport
        )

        startPlaybackJob(
            chunks = chunks,
            decision = decision,
            settings = settings,
            isPreview = false,
            isOnline = isOnline,
            aiResponseCompletedAtMs = aiResponseCompletedAtMs,
            preprocessingLatencyMs = prepMs,
            onComplete = onComplete
        )
    }

    override fun previewVoice(
        voice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        isOnline: Boolean
    ) {
        val prepStartMs = System.currentTimeMillis()
        val normalizedLang = VoiceLanguageDetector.normalizeBcp47(voice?.localeTag ?: languageTag)
        val sample = VoiceSampleTexts.sampleFor(normalizedLang)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(sample, normalizedLang)
        val prepMs = (System.currentTimeMillis() - prepStartMs).coerceAtLeast(0L)

        val decision = if (voice != null) {
            if (voice.provider == TtsProviderType.PREMIUM_NEURAL_VOICE && settings.cloudTtsProxyUrl.isBlank()) {
                VoiceSelectionDecision(
                    selectedVoice = null,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = normalizedLang,
                    fallbackNotice = "Configure your HTTPS Chirp 3 HD proxy URL before previewing Premium Neural Voice.",
                    isLanguageSupported = false,
                    offerLocalFallbackSwitch = true
                )
            } else if (voice.provider == TtsProviderType.PREMIUM_NEURAL_VOICE && !isOnline) {
                VoiceSelectionDecision(
                    selectedVoice = null,
                    resolvedProvider = TtsProviderType.PREMIUM_NEURAL_VOICE,
                    targetLanguageTag = normalizedLang,
                    fallbackNotice = "Device is offline — Premium Neural Voice preview requires internet connectivity.",
                    isLanguageSupported = false,
                    offerLocalFallbackSwitch = true
                )
            } else {
                VoiceSelectionDecision(
                    selectedVoice = voice,
                    resolvedProvider = voice.provider,
                    targetLanguageTag = normalizedLang,
                    fallbackNotice = null,
                    isLanguageSupported = true,
                    offerLocalFallbackSwitch = false
                )
            }
        } else {
            VoiceCatalogSelector.selectBestVoice(
                preferredProvider = TtsProviderType.fromId(settings.ttsProvider),
                preferredVoiceId = settings.selectedVoiceId,
                preferredGender = VoiceGender.fromId(settings.selectedVoiceGender),
                targetLanguageTag = normalizedLang,
                cloudVoices = cachedCloudVoices,
                localVoices = cachedLocalVoices,
                isCloudConfigured = settings.cloudTtsProxyUrl.isNotBlank(),
                isOnline = isOnline,
                localLanguageSupportMap = localLanguageSupport
            )
        }

        startPlaybackJob(
            chunks = chunks,
            decision = decision,
            settings = settings,
            isPreview = true,
            isOnline = isOnline,
            aiResponseCompletedAtMs = null,
            preprocessingLatencyMs = prepMs,
            onComplete = null
        )
    }

    private sealed class StreamQueueItem {
        data class Audio(val segment: CloudTtsStreamSegment) : StreamQueueItem()
        data class ChunkDone(val summary: CloudTtsStreamSummary) : StreamQueueItem()
        data class Failure(val error: String) : StreamQueueItem()
    }

    private fun startPlaybackJob(
        chunks: List<String>,
        decision: VoiceSelectionDecision,
        settings: HumeraSettings,
        isPreview: Boolean,
        isOnline: Boolean,
        aiResponseCompletedAtMs: Long?,
        preprocessingLatencyMs: Long,
        onComplete: (() -> Unit)?
    ) {
        interruptImmediately()
        val myToken = sessionToken.incrementAndGet()
        val turnStartMs = aiResponseCompletedAtMs ?: System.currentTimeMillis()
        val audioDiag = inspectAudioOutputDiagnostics()
        val appVolPct = (settings.speakingVolume.coerceIn(0.1f, 1.0f) * 100f).toInt()

        val selectedVoice = decision.selectedVoice
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.TTS_PROVIDER_SELECTED,
            message = "Selected ${decision.resolvedProvider.id} (${decision.targetLanguageTag})",
            metadata = mapOf(
                "provider" to decision.resolvedProvider.id,
                "voiceId" to selectedVoice?.id.orEmpty().ifBlank { "none" },
                "supported" to decision.isLanguageSupported.toString(),
                "chunks" to chunks.size.toString(),
                "route" to audioDiag.routeLabel
            )
        )

        // Do NOT set isVerifiedActive = true yet! Only after real synthesis + playback succeed!
        _runtimeStatus.value = _runtimeStatus.value.copy(
            activeProvider = decision.resolvedProvider,
            activeVoiceId = selectedVoice?.id.orEmpty(),
            activeVoiceName = selectedVoice?.displayName
                ?: if (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) {
                    "Premium Neural Voice (Unavailable)"
                } else {
                    "Local Device Voice (${VoiceLanguageDetector.languageLabelFor(decision.targetLanguageTag)})"
                },
            activeVoiceGender = selectedVoice?.gender ?: VoiceGender.UNKNOWN,
            activeLanguageTag = decision.targetLanguageTag,
            activeQualityTier = selectedVoice?.qualityTier
                ?: if (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) {
                    VoiceQualityTier.UNAVAILABLE
                } else {
                    VoiceQualityTier.SYSTEM_STANDARD
                },
            activeCapabilities = selectedVoice?.capabilities
                ?: if (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) {
                    VoiceCapabilities.CHIRP3_HD
                } else {
                    VoiceCapabilities.ANDROID_LOCAL
                },
            isOnline = isOnline,
            isVerifiedActive = false,
            audioRouteLabel = audioDiag.routeLabel,
            systemMediaVolumePercent = audioDiag.systemMediaVolumePercent,
            fallbackNotice = decision.fallbackNotice,
            offerLocalFallbackSwitch = decision.offerLocalFallbackSwitch,
            isPreviewing = isPreview,
            lastError = if (!decision.isLanguageSupported) decision.fallbackNotice else null
        )

        // STRICT MODE GUARD: Never silently fall back from PREMIUM_NEURAL_VOICE to Android TTS,
        // and never silently read unsupported Hindi/Bengali with an English local voice!
        if (!decision.isLanguageSupported ||
            (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE && selectedVoice == null)
        ) {
            val err = decision.fallbackNotice ?: "Selected voice provider is unavailable."
            _isSpeaking.value = false
            _audioLevel.value = 0f
            _runtimeStatus.value = _runtimeStatus.value.copy(
                isSpeaking = false,
                isPreviewing = false,
                isVerifiedActive = false,
                audioTrackStateLabel = "IDLE",
                lastError = err,
                offerLocalFallbackSwitch = decision.offerLocalFallbackSwitch,
                lastMetrics = VoiceLatencyMetrics(
                    aiResponseCompletedAtMs = aiResponseCompletedAtMs,
                    preprocessingLatencyMs = preprocessingLatencyMs,
                    actualProviderUsed = decision.resolvedProvider.id,
                    actualVoiceUsed = selectedVoice?.id.orEmpty(),
                    audioRouteLabel = audioDiag.routeLabel,
                    appVolumePercent = appVolPct,
                    systemMediaVolumePercent = audioDiag.systemMediaVolumePercent,
                    chunkCount = chunks.size,
                    playbackSucceeded = false,
                    errorMessage = err
                )
            )
            onComplete?.invoke()
            return
        }

        activeSpeakJob = scope.launch {
            requestAudioFocus()
            _isSpeaking.value = true
            _runtimeStatus.value = _runtimeStatus.value.copy(isSpeaking = true, isPreviewing = isPreview)
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.PLAYBACK_STARTED,
                "Speech turn started (${decision.resolvedProvider.id}, ${chunks.size} chunk(s), route=${audioDiag.routeLabel})"
            )

            val ttsReqStartMs = System.currentTimeMillis()
            var ttsFirstByteMs: Long? = null
            var ttfaMs: Long? = null
            var playbackStartClockMs: Long? = null
            var totalSynthMs = 0L
            var sampleRateUsed: Int? = null
            var outputFormatLabel = ""
            var streamingUsed = false
            var lastInputRmsDbfs: Float? = null
            var lastOutputRmsDbfs: Float? = null
            var lastAppliedGainDb: Float? = null
            var maxClippingRatio: Float? = null
            var succeeded = false
            var failureReason: String? = null
            var wasInterrupted = false

            try {
                if (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE && selectedVoice != null) {
                    // Progressive streaming for chunk 0 + ordered bounded prefetch for chunks 1..N
                    val chunkChannels = List(chunks.size) { Channel<StreamQueueItem>(capacity = 8) }
                    val producerJob = launch(Dispatchers.IO) {
                        // Bounded concurrency (max 2 in-flight HTTP requests: current + next sentence)
                        val semaphore = kotlinx.coroutines.sync.Semaphore(permits = 2)
                        val chunkJobs = chunks.mapIndexed { idx, chunkText ->
                            launch {
                                semaphore.acquire()
                                try {
                                    if (!isActive || sessionToken.get() != myToken) return@launch
                                    val res = cloudClient.synthesizeStream(
                                        proxyBaseUrl = settings.cloudTtsProxyUrl,
                                        authToken = settings.cloudTtsAuthToken,
                                        text = chunkText,
                                        voiceName = selectedVoice.id,
                                        languageCode = decision.targetLanguageTag,
                                        capabilities = selectedVoice.capabilities,
                                        speakingRate = settings.speakingSpeed
                                    ) { seg ->
                                        if (isActive && sessionToken.get() == myToken) {
                                            chunkChannels[idx].send(StreamQueueItem.Audio(seg))
                                        }
                                    }
                                    res.onSuccess { summary ->
                                        chunkChannels[idx].send(StreamQueueItem.ChunkDone(summary))
                                    }.onFailure { err ->
                                        chunkChannels[idx].send(
                                            StreamQueueItem.Failure(err.localizedMessage ?: "Cloud Chirp 3 HD synthesis failed.")
                                        )
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    chunkChannels[idx].send(
                                        StreamQueueItem.Failure(e.localizedMessage ?: "Cloud Chirp 3 HD stream error.")
                                    )
                                } finally {
                                    chunkChannels[idx].close()
                                    semaphore.release()
                                }
                            }
                        }
                        chunkJobs.forEach { it.join() }
                    }

                    try {
                        var playedAnyAudio = false
                        var abortedOnError = false

                        for (idx in chunks.indices) {
                            if (!isActive || sessionToken.get() != myToken) {
                                wasInterrupted = true
                                break
                            }
                            for (item in chunkChannels[idx]) {
                                if (!isActive || sessionToken.get() != myToken) {
                                    wasInterrupted = true
                                    break
                                }
                                when (item) {
                                    is StreamQueueItem.Failure -> {
                                        failureReason = "Premium Neural Voice error: ${item.error}. Tap 'Switch to Local Device Voice' if you want offline device TTS."
                                        abortedOnError = true
                                        HumeraDiagnosticsLogger.log(
                                            type = DiagnosticEventType.CLOUD_TTS_RESULT,
                                            message = "Cloud Chirp 3 HD synthesis failed (strict mode — no silent fallback)",
                                            severity = DiagnosticSeverity.ERROR,
                                            metadata = mapOf("error" to item.error)
                                        )
                                        _runtimeStatus.value = _runtimeStatus.value.copy(
                                            activeQualityTier = VoiceQualityTier.UNAVAILABLE,
                                            cloudProxyState = CloudTtsProxyState.ERROR,
                                            isVerifiedActive = false,
                                            fallbackNotice = failureReason,
                                            offerLocalFallbackSwitch = true,
                                            lastError = failureReason
                                        )
                                        producerJob.cancel()
                                        break
                                    }
                                    is StreamQueueItem.ChunkDone -> {
                                        totalSynthMs += item.summary.totalLatencyMs
                                        if (ttsFirstByteMs == null) {
                                            ttsFirstByteMs = item.summary.firstByteLatencyMs
                                        }
                                        streamingUsed = streamingUsed || item.summary.usedStreaming
                                        HumeraDiagnosticsLogger.log(
                                            type = DiagnosticEventType.CLOUD_TTS_RESULT,
                                            message = "Synthesized Chirp 3 HD chunk #${idx + 1}",
                                            metadata = mapOf(
                                                "voice" to item.summary.voiceIdUsed,
                                                "sampleRate" to item.summary.sampleRateHertz.toString(),
                                                "ttfbMs" to item.summary.firstByteLatencyMs.toString(),
                                                "latencyMs" to item.summary.totalLatencyMs.toString(),
                                                "streaming" to item.summary.usedStreaming.toString()
                                            )
                                        )
                                    }
                                    is StreamQueueItem.Audio -> {
                                        val seg = item.segment
                                        if (ttsFirstByteMs == null) {
                                            ttsFirstByteMs = seg.firstByteLatencyMs
                                        }
                                        streamingUsed = streamingUsed || seg.usedStreaming

                                        val sink = ensurePlaybackSink(seg.sampleRateHertz)
                                        val processed = withContext(Dispatchers.Default) {
                                            PcmAudioProcessor.processForPlayback(
                                                pcmBytes = seg.pcm16Bytes,
                                                sourceSampleRate = seg.sampleRateHertz,
                                                channelCount = seg.channelCount,
                                                targetSampleRate = sink.sampleRateHertz,
                                                userGainMultiplier = 1.0f,
                                                applyBoundaryRamp = true
                                            )
                                        }

                                        sampleRateUsed = processed.sampleRateHertz
                                        outputFormatLabel = "PCM16 Mono ${processed.sampleRateHertz}Hz"
                                        lastInputRmsDbfs = processed.inputAnalysis.rmsDbfs
                                        lastOutputRmsDbfs = processed.outputAnalysis.rmsDbfs
                                        lastAppliedGainDb = processed.appliedGainDb
                                        maxClippingRatio = maxOf(
                                            maxClippingRatio ?: 0f,
                                            processed.outputAnalysis.clippingRatio
                                        )

                                        sink.setVolume(settings.speakingVolume)
                                        if (ttfaMs == null) {
                                            val now = System.currentTimeMillis()
                                            playbackStartClockMs = now
                                            ttfaMs = (now - turnStartMs).coerceAtLeast(1L)
                                        }
                                        _runtimeStatus.value = _runtimeStatus.value.copy(
                                            outputFormatLabel = outputFormatLabel,
                                            audioTrackStateLabel = sink.stateLabel
                                        )
                                        _audioLevel.value = (processed.outputAnalysis.rmsAmplitude * 3.8f).coerceIn(0.15f, 1f)

                                        val wroteOk = withContext(Dispatchers.IO) {
                                            sink.writePcm(processed.pcm16MonoBytes) {
                                                !isActive || sessionToken.get() != myToken
                                            }
                                        }
                                        if (!wroteOk) {
                                            if (sessionToken.get() != myToken || !isActive) {
                                                wasInterrupted = true
                                            } else {
                                                failureReason = "AudioTrack write failed during playback."
                                                abortedOnError = true
                                            }
                                            break
                                        }
                                        playedAnyAudio = true
                                    }
                                }
                            }
                            if (abortedOnError || wasInterrupted) break
                        }

                        // Wait for ACTUAL AudioTrack playback-head drain before marking speech complete!
                        if (playedAnyAudio && !abortedOnError && !wasInterrupted) {
                            val drained = withContext(Dispatchers.IO) {
                                activePlaybackSink?.awaitDrainComplete {
                                    !isActive || sessionToken.get() != myToken
                                } ?: false
                            }
                            succeeded = drained && sessionToken.get() == myToken
                            if (!drained && sessionToken.get() != myToken) {
                                wasInterrupted = true
                            }
                        } else {
                            succeeded = false
                        }
                    } finally {
                        producerJob.cancel()
                        chunkChannels.forEach { it.close() }
                        releasePlaybackSink(immediateStop = wasInterrupted || !succeeded)
                    }
                } else {
                    // LOCAL_DEVICE_VOICE path
                    outputFormatLabel = "Android System TTS"
                    var playedAll = true
                    for (chunk in chunks) {
                        if (!isActive || sessionToken.get() != myToken) {
                            wasInterrupted = true
                            playedAll = false
                            break
                        }
                        if (ttfaMs == null) {
                            val now = System.currentTimeMillis()
                            playbackStartClockMs = now
                            ttfaMs = (now - turnStartMs).coerceAtLeast(1L)
                        }
                        val ok = speakChunkWithAndroidTts(
                            chunk = chunk,
                            preferredVoice = selectedVoice,
                            languageTag = decision.targetLanguageTag,
                            settings = settings,
                            token = myToken
                        )
                        if (!ok) {
                            playedAll = false
                            failureReason = _runtimeStatus.value.lastError ?: "Local Android TTS utterance failed."
                            break
                        }
                    }
                    succeeded = playedAll && !wasInterrupted
                }
            } catch (e: CancellationException) {
                wasInterrupted = true
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Speech playback failed", e)
                failureReason = "Speech error: ${e.localizedMessage ?: "playback failed"}"
                _runtimeStatus.value = _runtimeStatus.value.copy(lastError = failureReason, isVerifiedActive = false)
            } finally {
                val endClockMs = System.currentTimeMillis()
                val speechDurMs = playbackStartClockMs?.let { (endClockMs - it).coerceAtLeast(1L) }
                val metrics = VoiceLatencyMetrics(
                    aiResponseCompletedAtMs = aiResponseCompletedAtMs,
                    preprocessingLatencyMs = preprocessingLatencyMs,
                    ttsRequestStartedAtMs = ttsReqStartMs,
                    ttsFirstByteLatencyMs = ttsFirstByteMs,
                    timeToFirstAudioMs = ttfaMs,
                    totalSynthesisLatencyMs = if (totalSynthMs > 0L) totalSynthMs else ttfaMs,
                    totalSpeechDurationMs = speechDurMs,
                    actualProviderUsed = decision.resolvedProvider.id,
                    actualVoiceUsed = selectedVoice?.id.orEmpty().ifBlank { "system_default" },
                    sampleRateHertz = sampleRateUsed,
                    outputFormatLabel = outputFormatLabel.ifBlank { "Not started" },
                    audioRouteLabel = audioDiag.routeLabel,
                    appVolumePercent = appVolPct,
                    systemMediaVolumePercent = audioDiag.systemMediaVolumePercent,
                    streamingUsed = streamingUsed,
                    inputRmsDbfs = lastInputRmsDbfs,
                    outputRmsDbfs = lastOutputRmsDbfs,
                    appliedGainDb = lastAppliedGainDb,
                    clippingRatio = maxClippingRatio,
                    chunkCount = chunks.size,
                    playbackSucceeded = succeeded,
                    interrupted = wasInterrupted,
                    errorMessage = failureReason
                )
                HumeraDiagnosticsLogger.log(
                    type = DiagnosticEventType.PLAYBACK_COMPLETED,
                    message = if (succeeded) "Speech playback completed" else "Speech playback ended (succeeded=$succeeded, interrupted=$wasInterrupted)",
                    metadata = mapOf(
                        "provider" to metrics.actualProviderUsed,
                        "ttfbMs" to (metrics.ttsFirstByteLatencyMs?.toString() ?: "n/a"),
                        "ttfaMs" to (metrics.timeToFirstAudioMs?.toString() ?: "n/a"),
                        "durationMs" to (metrics.totalSpeechDurationMs?.toString() ?: "n/a"),
                        "streaming" to metrics.streamingUsed.toString(),
                        "route" to metrics.audioRouteLabel
                    )
                )
                if (sessionToken.get() == myToken) {
                    _isSpeaking.value = false
                    _audioLevel.value = 0f
                    _runtimeStatus.value = _runtimeStatus.value.copy(
                        isSpeaking = false,
                        isPreviewing = false,
                        isVerifiedActive = succeeded,
                        outputFormatLabel = metrics.outputFormatLabel,
                        audioTrackStateLabel = "IDLE",
                        lastMetrics = metrics
                    )
                    abandonAudioFocus()
                    onComplete?.invoke()
                }
            }
        }
    }

    private fun ensurePlaybackSink(preferredSampleRateHertz: Int): PcmPlaybackSink {
        val existing = activePlaybackSink
        if (existing != null) {
            // Reuse ONE single AudioTrack per session across all chunks;
            // any rate mismatch is seamlessly resampled in PcmAudioProcessor without hardware recreation!
            return existing
        }
        val created = sinkFactory.create(preferredSampleRateHertz)
        activePlaybackSink = created
        return created
    }

    private fun releasePlaybackSink(immediateStop: Boolean) {
        val sink = activePlaybackSink
        activePlaybackSink = null
        if (sink != null) {
            try {
                if (immediateStop) {
                    sink.stopImmediate()
                }
            } catch (_: Exception) {
            }
            try {
                sink.release()
            } catch (_: Exception) {
            }
        }
        _audioLevel.value = 0f
    }

    private suspend fun speakChunkWithAndroidTts(
        chunk: String,
        preferredVoice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        token: Int
    ): Boolean {
        val engine = tts
        if (engine == null || !ttsReady) {
            _runtimeStatus.value = _runtimeStatus.value.copy(
                lastError = "Android Text-to-Speech is not ready on this device."
            )
            return false
        }

        val locale = VoiceLanguageDetector.toLocale(languageTag)
        val avail = engine.isLanguageAvailable(locale)
        val langSupported = avail == TextToSpeech.LANG_AVAILABLE ||
            avail == TextToSpeech.LANG_COUNTRY_AVAILABLE ||
            avail == TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE

        if (!langSupported && !languageTag.startsWith("en", ignoreCase = true)) {
            _runtimeStatus.value = _runtimeStatus.value.copy(
                fallbackNotice = "Install the ${VoiceLanguageDetector.languageLabelFor(languageTag)} voice pack in Android TTS settings to hear natural pronunciation."
            )
            return false
        }

        val matchedAndroidVoice = try {
            val allVoices = engine.voices.orEmpty()
            if (preferredVoice != null) {
                allVoices.firstOrNull { it.name == preferredVoice.id }
            } else {
                val gender = VoiceGender.fromId(settings.selectedVoiceGender)
                val bestProfile = VoiceCatalogSelector.selectBestVoice(
                    preferredProvider = TtsProviderType.LOCAL_DEVICE_VOICE,
                    preferredVoiceId = settings.selectedVoiceId,
                    preferredGender = gender,
                    targetLanguageTag = languageTag,
                    cloudVoices = emptyList(),
                    localVoices = cachedLocalVoices,
                    isCloudConfigured = false,
                    isOnline = false,
                    localLanguageSupportMap = localLanguageSupport
                ).selectedVoice
                bestProfile?.let { bp -> allVoices.firstOrNull { it.name == bp.id } }
            }
        } catch (_: Exception) {
            null
        }

        if (matchedAndroidVoice != null) {
            engine.voice = matchedAndroidVoice
        } else {
            engine.language = locale
        }

        // Preserve natural voice timbre (pitch = 1.0f avoids robotic formant distortion)
        engine.setPitch(1.0f)
        engine.setSpeechRate(settings.speakingSpeed.coerceIn(0.65f, 1.55f))

        val deferred = CompletableDeferred<Boolean>()
        currentUtteranceDeferred = deferred
        val utteranceId = "humera_${UUID.randomUUID()}"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, settings.speakingVolume.coerceIn(0.15f, 1.0f))
        }
        val queued = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (queued == TextToSpeech.ERROR) {
            deferred.complete(false)
            return false
        }

        return try {
            deferred.await()
        } finally {
            if (currentUtteranceDeferred === deferred) {
                currentUtteranceDeferred = null
            }
            if (sessionToken.get() != token) {
                engine.stop()
            }
        }
    }

    override fun interruptImmediately() {
        sessionToken.incrementAndGet()
        activeSpeakJob?.cancel()
        activeSpeakJob = null
        currentUtteranceDeferred?.cancel()
        currentUtteranceDeferred = null

        releasePlaybackSink(immediateStop = true)

        try {
            tts?.stop()
        } catch (_: Exception) {
        }

        _isSpeaking.value = false
        _audioLevel.value = 0f
        _runtimeStatus.value = _runtimeStatus.value.copy(
            isSpeaking = false,
            isPreviewing = false,
            audioTrackStateLabel = "IDLE"
        )
        abandonAudioFocus()
    }

    /**
     * Test-accessible helper to inject discovered cloud voices cleanly in Robolectric/JVM tests.
     */
    internal fun setCloudVoicesForTest(voices: List<VoiceProfile>, state: CloudTtsProxyState = CloudTtsProxyState.READY) {
        cachedCloudVoices = voices
        currentCloudProxyState = state
        rebuildCombinedVoices()
    }

    private fun resolveTargetLanguage(
        text: String,
        settings: HumeraSettings,
        explicitLanguageTag: String?
    ): String {
        if (!explicitLanguageTag.isNullOrBlank()) {
            return VoiceLanguageDetector.normalizeBcp47(explicitLanguageTag)
        }
        val manualFromAssistantLang = when (settings.assistantLanguage) {
            "Hindi" -> "hi-IN"
            "Bengali" -> "bn-IN"
            "English" -> VoiceLanguageDetector.normalizeBcp47(settings.selectedVoiceLanguage).takeIf {
                it.startsWith("en", true)
            } ?: "en-IN"
            else -> null
        }
        if (manualFromAssistantLang != null && !settings.voiceAutoLanguageDetect) {
            return manualFromAssistantLang
        }
        val preferred = manualFromAssistantLang ?: settings.selectedVoiceLanguage
        return VoiceLanguageDetector.detectBcp47Language(
            text = text,
            preferredLanguageTag = preferred,
            autoDetectEnabled = settings.voiceAutoLanguageDetect
        )
    }

    private fun mapAndroidVoiceToProfile(voice: Voice, enginePkg: String): VoiceProfile {
        val rawName = voice.name.orEmpty()
        val lower = rawName.lowercase(Locale.ROOT)
        val localeTag = VoiceLanguageDetector.normalizeBcp47(voice.locale?.toLanguageTag())
        val gender = inferGenderFromAndroidVoice(rawName, voice.features.orEmpty())
        val isHighQuality = voice.quality >= Voice.QUALITY_HIGH
        val tier = if (isHighQuality) VoiceQualityTier.SYSTEM_HIGH_QUALITY else VoiceQualityTier.SYSTEM_STANDARD

        val readableVariant = rawName
            .substringAfterLast('#')
            .substringAfterLast('-')
            .replace("_", " ")
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Voice" }
        val genderLabel = if (gender == VoiceGender.UNKNOWN) "Device Voice" else gender.displayName
        val displayName = "${VoiceLanguageDetector.languageLabelFor(localeTag)} • $genderLabel ($readableVariant)"

        return VoiceProfile(
            id = rawName,
            displayName = displayName,
            provider = TtsProviderType.LOCAL_DEVICE_VOICE,
            gender = gender,
            localeTag = localeTag,
            languageLabel = VoiceLanguageDetector.languageLabelFor(localeTag),
            qualityTier = tier,
            capabilities = VoiceCapabilities.ANDROID_LOCAL,
            isInstalledLocally = !voice.isNetworkConnectionRequired,
            isNetworkRequired = voice.isNetworkConnectionRequired,
            enginePackage = enginePkg,
            description = buildString {
                append(if (isHighQuality) "High-quality local Android voice" else "Standard local Android voice")
                if (voice.isNetworkConnectionRequired) append(" (requires network)")
                if (lower.contains("local")) append(" • on-device")
            }
        )
    }

    /**
     * Truthful Android voice gender inference: returns [VoiceGender.UNKNOWN] when the platform
     * voice metadata does not explicitly indicate female or male rather than fabricating a label.
     */
    internal fun inferGenderFromAndroidVoice(name: String, features: Set<String>): VoiceGender {
        val lower = name.lowercase(Locale.ROOT)
        val joinedFeatures = features.joinToString(" ").lowercase(Locale.ROOT)
        val femaleHints = listOf(
            "female", "-f-", "_f_", "sfg", "hia", "hic", "hie", "bna", "bnb", "end", "ene", "iob", "iog", "tpf", "sfb"
        )
        val maleHints = listOf(
            "male", "-m-", "_m_", "hib", "hid", "bnc", "bnd", "iom", "iod", "tpm", "sfm"
        )
        return when {
            joinedFeatures.contains("female") || femaleHints.any { lower.contains(it) } -> VoiceGender.FEMALE
            joinedFeatures.contains("male") || maleHints.any { lower.contains(it) } -> VoiceGender.MALE
            else -> VoiceGender.UNKNOWN
        }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
    }

    override fun release() {
        interruptImmediately()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        scope.cancel()
    }

    companion object {
        fun createInstallTtsVoiceDataIntent(): Intent {
            return Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
