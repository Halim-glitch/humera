package com.example.voice.tts

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "HumeraSpeechOutput"

data class VoiceSelectionDecision(
    val selectedVoice: VoiceProfile?,
    val resolvedProvider: TtsProviderType,
    val targetLanguageTag: String,
    val fallbackNotice: String?,
    val isLanguageSupported: Boolean,
    val offerLocalFallbackSwitch: Boolean = false
)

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
 * Production provider-based speech output controller supporting:
 * 1. PREMIUM_NEURAL_VOICE: Google Cloud Chirp 3 HD via user's HTTPS proxy with sentence-level
 *    concurrent prefetching, reusable single AudioTrack per turn, TTFA + latency metrics, and
 *    ZERO silent fallback to robotic Android TTS.
 * 2. LOCAL_DEVICE_VOICE: On-device Android System TTS with honest voice/gender inspection,
 *    HI/BN/EN pack availability verification, AudioFocus, and immediate barge-in interruption.
 */
class HumeraSpeechOutputController(
    private val context: Context,
    private val cloudClient: CloudChirpTtsClient = CloudChirpTtsClient()
) : SpeechOutputEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var reusableAudioTrack: AudioTrack? = null
    @Volatile private var reusableTrackSampleRate: Int = 0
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
    }

    private fun initializeLocalTts() {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    val usageAttr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        AudioAttributes.USAGE_ASSISTANT
                    } else {
                        AudioAttributes.USAGE_MEDIA
                    }
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usageAttr)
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
        onComplete: (() -> Unit)?
    ) {
        if (text.isBlank()) {
            onComplete?.invoke()
            return
        }
        val targetLang = resolveTargetLanguage(text, settings, explicitLanguageTag)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(text, targetLang)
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
            onComplete = onComplete
        )
    }

    override fun previewVoice(
        voice: VoiceProfile?,
        languageTag: String,
        settings: HumeraSettings,
        isOnline: Boolean
    ) {
        val normalizedLang = VoiceLanguageDetector.normalizeBcp47(voice?.localeTag ?: languageTag)
        val sample = VoiceSampleTexts.sampleFor(normalizedLang)
        val chunks = NaturalSpeechPreprocessor.splitIntoSpeakableChunks(sample, normalizedLang)

        val decision = if (voice != null) {
            VoiceSelectionDecision(
                selectedVoice = voice,
                resolvedProvider = voice.provider,
                targetLanguageTag = normalizedLang,
                fallbackNotice = null,
                isLanguageSupported = true,
                offerLocalFallbackSwitch = false
            )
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
            onComplete = null
        )
    }

    private fun startPlaybackJob(
        chunks: List<String>,
        decision: VoiceSelectionDecision,
        settings: HumeraSettings,
        isPreview: Boolean,
        onComplete: (() -> Unit)?
    ) {
        interruptImmediately()
        val myToken = sessionToken.incrementAndGet()
        val turnStartMs = System.currentTimeMillis()

        val selectedVoice = decision.selectedVoice
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.TTS_PROVIDER_SELECTED,
            message = "Selected ${decision.resolvedProvider.id} (${decision.targetLanguageTag})",
            metadata = mapOf(
                "provider" to decision.resolvedProvider.id,
                "voiceId" to selectedVoice?.id.orEmpty().ifBlank { "none" },
                "supported" to decision.isLanguageSupported.toString(),
                "chunks" to chunks.size.toString()
            )
        )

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
                lastError = err,
                offerLocalFallbackSwitch = decision.offerLocalFallbackSwitch,
                lastMetrics = VoiceLatencyMetrics(
                    actualProviderUsed = decision.resolvedProvider.id,
                    actualVoiceUsed = selectedVoice?.id.orEmpty(),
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
                "Speech playback started (${decision.resolvedProvider.id}, ${chunks.size} chunk(s))"
            )

            var ttfaMs: Long? = null
            var totalSynthMs = 0L
            var sampleRateUsed: Int? = null
            var succeeded = false
            var failureReason: String? = null
            var wasInterrupted = false

            try {
                if (decision.resolvedProvider == TtsProviderType.PREMIUM_NEURAL_VOICE && selectedVoice != null) {
                    // Concurrent bounded prefetch channel (prefetch chunk N+1 while chunk N plays)
                    val prefetchChannel = Channel<Result<CloudTtsAudioResult>>(capacity = 2)
                    val producerJob = launch(Dispatchers.IO) {
                        try {
                            for (chunk in chunks) {
                                if (!isActive || sessionToken.get() != myToken) break
                                val synthRes = cloudClient.synthesize(
                                    proxyBaseUrl = settings.cloudTtsProxyUrl,
                                    authToken = settings.cloudTtsAuthToken,
                                    text = chunk,
                                    voiceName = selectedVoice.id,
                                    languageCode = decision.targetLanguageTag,
                                    capabilities = selectedVoice.capabilities,
                                    speakingRate = settings.speakingSpeed
                                )
                                prefetchChannel.send(synthRes)
                                if (synthRes.isFailure) break
                            }
                        } finally {
                            prefetchChannel.close()
                        }
                    }

                    try {
                        var playedAny = false
                        for (synthRes in prefetchChannel) {
                            if (!isActive || sessionToken.get() != myToken) {
                                wasInterrupted = true
                                break
                            }
                            val audio = synthRes.getOrNull()
                            if (audio == null) {
                                val err = synthRes.exceptionOrNull()?.localizedMessage
                                    ?: "Premium Neural Voice synthesis failed."
                                failureReason = "Premium Neural Voice error: $err. Tap 'Switch to Local Device Voice' if you want offline device TTS."
                                Log.w(TAG, "Strict Premium Neural Voice failure (no silent fallback): $err")
                                HumeraDiagnosticsLogger.log(
                                    type = DiagnosticEventType.CLOUD_TTS_RESULT,
                                    message = "Cloud Chirp 3 HD synthesis failed (strict mode — no silent fallback)",
                                    severity = DiagnosticSeverity.ERROR,
                                    metadata = mapOf("error" to err)
                                )
                                _runtimeStatus.value = _runtimeStatus.value.copy(
                                    activeQualityTier = VoiceQualityTier.UNAVAILABLE,
                                    cloudProxyState = CloudTtsProxyState.ERROR,
                                    fallbackNotice = failureReason,
                                    offerLocalFallbackSwitch = true,
                                    lastError = failureReason
                                )
                                producerJob.cancel()
                                break
                            }

                            totalSynthMs += audio.latencyMs
                            sampleRateUsed = audio.sampleRateHertz
                            if (ttfaMs == null) {
                                ttfaMs = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
                            }
                            HumeraDiagnosticsLogger.log(
                                type = DiagnosticEventType.CLOUD_TTS_RESULT,
                                message = "Synthesized Chirp 3 HD chunk",
                                metadata = mapOf(
                                    "voice" to audio.voiceIdUsed,
                                    "sampleRate" to audio.sampleRateHertz.toString(),
                                    "latencyMs" to audio.latencyMs.toString()
                                )
                            )
                            playPcm16WithReusableTrack(
                                pcmBytes = audio.pcm16Bytes,
                                sampleRateHertz = audio.sampleRateHertz,
                                volume = settings.speakingVolume,
                                token = myToken
                            )
                            playedAny = true
                        }
                        succeeded = playedAny && failureReason == null && !wasInterrupted
                    } finally {
                        producerJob.cancel()
                        stopAndReleaseReusableTrack(drain = succeeded && !wasInterrupted)
                    }
                } else {
                    // LOCAL_DEVICE_VOICE path
                    var playedAll = true
                    for (chunk in chunks) {
                        if (!isActive || sessionToken.get() != myToken) {
                            wasInterrupted = true
                            playedAll = false
                            break
                        }
                        if (ttfaMs == null) {
                            ttfaMs = (System.currentTimeMillis() - turnStartMs).coerceAtLeast(1L)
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
                _runtimeStatus.value = _runtimeStatus.value.copy(lastError = failureReason)
            } finally {
                val metrics = VoiceLatencyMetrics(
                    timeToFirstAudioMs = ttfaMs,
                    totalSynthesisLatencyMs = if (totalSynthMs > 0L) totalSynthMs else ttfaMs,
                    actualProviderUsed = decision.resolvedProvider.id,
                    actualVoiceUsed = selectedVoice?.id.orEmpty().ifBlank { "system_default" },
                    sampleRateHertz = sampleRateUsed,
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
                        "ttfaMs" to (metrics.timeToFirstAudioMs?.toString() ?: "n/a"),
                        "totalSynthMs" to (metrics.totalSynthesisLatencyMs?.toString() ?: "n/a")
                    )
                )
                if (sessionToken.get() == myToken) {
                    _isSpeaking.value = false
                    _audioLevel.value = 0f
                    _runtimeStatus.value = _runtimeStatus.value.copy(
                        isSpeaking = false,
                        isPreviewing = false,
                        lastMetrics = metrics
                    )
                    abandonAudioFocus()
                    onComplete?.invoke()
                }
            }
        }
    }

    /**
     * Reuses ONE persistent [AudioTrack] across consecutive chunks matching [sampleRateHertz]
     * so sentence-to-sentence transitions are seamless without pops or hardware re-init latency.
     */
    private suspend fun playPcm16WithReusableTrack(
        pcmBytes: ByteArray,
        sampleRateHertz: Int,
        volume: Float,
        token: Int
    ) = withContext(Dispatchers.IO) {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHertz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = ensureReusableTrack(sampleRateHertz, minBuf)
        track.setVolume(volume.coerceIn(0.1f, 1.0f))
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
        }

        var offset = 0
        val step = minBuf
        while (offset < pcmBytes.size && sessionToken.get() == token) {
            val count = (pcmBytes.size - offset).coerceAtMost(step)
            val written = track.write(pcmBytes, offset, count)
            if (written <= 0) break
            _audioLevel.value = estimatePcmAmplitude(pcmBytes, offset, written)
            offset += written
        }
    }

    private fun ensureReusableTrack(sampleRateHertz: Int, minBuf: Int): AudioTrack {
        val existing = reusableAudioTrack
        if (existing != null && reusableTrackSampleRate == sampleRateHertz &&
            existing.state == AudioTrack.STATE_INITIALIZED
        ) {
            return existing
        }
        stopAndReleaseReusableTrack(drain = false)

        val usageAttr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            AudioAttributes.USAGE_ASSISTANT
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usageAttr)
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
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        reusableAudioTrack = created
        reusableTrackSampleRate = sampleRateHertz
        return created
    }

    private fun stopAndReleaseReusableTrack(drain: Boolean) {
        val track = reusableAudioTrack
        reusableAudioTrack = null
        reusableTrackSampleRate = 0
        if (track != null) {
            try {
                if (!drain) {
                    track.pause()
                    track.flush()
                }
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
        _audioLevel.value = 0f
    }

    private fun estimatePcmAmplitude(bytes: ByteArray, offset: Int, length: Int): Float {
        if (length < 2) return 0.25f
        var sumSq = 0.0
        var count = 0
        var i = offset
        while (i + 1 < offset + length) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toDouble() / 32768.0
            sumSq += sample * sample
            count++
            i += 4
        }
        val rms = if (count > 0) kotlin.math.sqrt(sumSq / count) else 0.0
        return (rms * 3.8).toFloat().coerceIn(0.15f, 1f)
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

        val stylePitch = when (settings.voiceStyle) {
            "Warm & Calm" -> 0.98f
            "Crisp Jarvis" -> 0.95f
            else -> 1.02f
        }
        engine.setPitch(stylePitch)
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

        stopAndReleaseReusableTrack(drain = false)

        try {
            tts?.stop()
        } catch (_: Exception) {
        }

        _isSpeaking.value = false
        _audioLevel.value = 0f
        _runtimeStatus.value = _runtimeStatus.value.copy(isSpeaking = false, isPreviewing = false)
        abandonAudioFocus()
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
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
