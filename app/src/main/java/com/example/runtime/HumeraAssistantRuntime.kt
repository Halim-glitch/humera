package com.example.runtime

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.example.MainActivity
import com.example.accessibility.controller.AccessibilityController
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.ai.gemini.GeminiCatalogueSnapshot
import com.example.ai.gemini.GeminiRuntimeTelemetry
import com.example.ai.gemini.HumeraAiEngine
import com.example.ai.gemini.MalformedAiPlanException
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.provider.AiErrorKind
import com.example.ai.provider.AiProviderException
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.FailoverStatusUpdate
import com.example.automation.orchestrator.TaskOrchestrator
import com.example.automation.planner.FastPathRoute
import com.example.automation.planner.NaturalCommandPlanner
import com.example.automation.planner.OfflineCommandRouter
import com.example.core.database.ApiKeyEntity
import com.example.core.database.AutomationLogEntity
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.HumeraDatabase
import com.example.core.database.LocalDataPortabilityManager
import com.example.core.database.MemoryItemEntity
import com.example.core.database.SensitiveDataGuard
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.DiagnosticLogEntry
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.core.permissions.PermissionStatusTracker
import com.example.data.local.HumeraPreferencesRepository
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.device.UnlockPendingTaskManager
import com.example.domain.models.ActiveNotificationItem
import com.example.domain.models.AssistantState
import com.example.domain.models.AutomationLatencyMetrics
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.ElementBounds
import com.example.domain.models.FusedScreenSnapshot
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.MicOwner
import com.example.domain.models.PendingUnlockTask
import com.example.domain.models.PermissionStatusItem
import com.example.domain.models.PermissionSummary
import com.example.domain.models.ScreenAnalysisResult
import com.example.domain.models.ScreenContext
import com.example.domain.models.ScreenVisionStatus
import com.example.domain.models.TaskExecutionState
import com.example.domain.models.UnlockResumeState
import com.example.domain.models.VoiceLifecycleState
import com.example.screen.capture.ScreenCaptureService
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.screen.vision.ScreenContextFusionEngine
import com.example.service.HumeraForegroundService
import com.example.service.HumeraNotificationListenerService
import com.example.service.HumeraServiceBus
import com.example.voice.audio.HumeraSpeechEngine
import com.example.voice.audio.VoiceControlCommand
import com.example.voice.audio.WakeWordEngine
import com.example.voice.tts.CloudChirpTtsClient
import com.example.voice.tts.HumeraSpeechOutputController
import com.example.voice.tts.InstalledTtsEngineInfo
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceLanguageDetector
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceRuntimeStatus
import com.example.voice.wakeword.OfflineWakeWordDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "HumeraRuntime"

/**
 * Single Application-level assistant runtime shared by BOTH:
 * - [com.example.ui.HumeraViewModel] (Compose UI)
 * - [com.example.service.HumeraForegroundService] (always-available background service, wake-word, floating orb)
 *
 * Architectural guarantee:
 * - Only ONE microphone session, ONE TTS engine, ONE AI engine, and ONE TaskOrchestrator exist
 *   across the entire app process — eliminating duplicate mic ownership and background/UI state drift.
 * - Background wake-word triggers and Floating Orb double-taps execute completely in the background
 *   WITHOUT launching MainActivity unless a sensitive action requires visible user confirmation.
 */
class HumeraAssistantRuntime(
    private val appContext: Context,
    cloudTtsClient: CloudChirpTtsClient = CloudChirpTtsClient()
) {
    val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val database = HumeraDatabase.getInstance(appContext)
    private val conversationDao = database.conversationDao()
    private val memoryDao = database.memoryDao()
    private val automationLogDao = database.automationLogDao()
    private val apiKeyDao = database.apiKeyDao()
    private val tokenUsageDao = database.tokenUsageDao()

    val preferencesRepo = HumeraPreferencesRepository(appContext)
    val deviceControl = DeviceControlManager(appContext)
    val appManager = InstalledAppManager(appContext)
    val accessibilityController = AccessibilityController(appContext)
    val permissionTracker = PermissionStatusTracker(appContext)

    val apiKeyManager = ApiKeyManager(apiKeyDao, tokenUsageDao)
    val aiEngine = HumeraAiEngine(apiKeyManager)
    val wakeWordEngine = WakeWordEngine()
    val offlineWakeDetector = OfflineWakeWordDetector(appContext)
    val speechEngine = HumeraSpeechEngine(appContext)
    val speechOutput = HumeraSpeechOutputController(appContext, cloudTtsClient)

    private val _assistantState = MutableStateFlow(AssistantState.IDLE)
    val assistantState: StateFlow<AssistantState> = _assistantState.asStateFlow()

    private val _streamingResponse = MutableStateFlow("")
    val streamingResponse: StateFlow<String> = _streamingResponse.asStateFlow()

    private val _statusBanner = MutableStateFlow("Standing by. Tap the core or type a command.")
    val statusBanner: StateFlow<String> = _statusBanner.asStateFlow()

    private val _errorBanner = MutableStateFlow<String?>(null)
    val errorBanner: StateFlow<String?> = _errorBanner.asStateFlow()

    private val _showCameraOverlay = MutableStateFlow(false)
    val showCameraOverlay: StateFlow<Boolean> = _showCameraOverlay.asStateFlow()

    private val _isVisionAnalyzing = MutableStateFlow(false)
    val isVisionAnalyzing: StateFlow<Boolean> = _isVisionAnalyzing.asStateFlow()

    private val _latestVisionResult = MutableStateFlow<ScreenAnalysisResult?>(null)
    val latestVisionResult: StateFlow<ScreenAnalysisResult?> = _latestVisionResult.asStateFlow()

    private val _visionError = MutableStateFlow<String?>(null)
    val visionError: StateFlow<String?> = _visionError.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _permissionStatuses = MutableStateFlow<List<PermissionStatusItem>>(emptyList())
    val permissionStatuses: StateFlow<List<PermissionStatusItem>> = _permissionStatuses.asStateFlow()

    private val _permissionSummary = MutableStateFlow(PermissionSummary())
    val permissionSummary: StateFlow<PermissionSummary> = _permissionSummary.asStateFlow()

    private val _validatingKeyId = MutableStateFlow<Long?>(null)
    val validatingKeyId: StateFlow<Long?> = _validatingKeyId.asStateFlow()

    private val _keyValidationBanner = MutableStateFlow<String?>(null)
    val keyValidationBanner: StateFlow<String?> = _keyValidationBanner.asStateFlow()

    private val _isEnrollingWakeWord = MutableStateFlow(false)
    val isEnrollingWakeWord: StateFlow<Boolean> = _isEnrollingWakeWord.asStateFlow()

    private val _isTestingWakeWord = MutableStateFlow(false)
    val isTestingWakeWord: StateFlow<Boolean> = _isTestingWakeWord.asStateFlow()

    private val _wakeEnrollmentBanner = MutableStateFlow<String?>(null)
    val wakeEnrollmentBanner: StateFlow<String?> = _wakeEnrollmentBanner.asStateFlow()

    private val _exportedDataJson = MutableStateFlow<String?>(null)
    val exportedDataJson: StateFlow<String?> = _exportedDataJson.asStateFlow()

    private val _exportedDiagnosticsJson = MutableStateFlow<String?>(null)
    val exportedDiagnosticsJson: StateFlow<String?> = _exportedDiagnosticsJson.asStateFlow()

    private val _liveFailoverStatus = MutableStateFlow<FailoverStatusUpdate?>(null)
    val liveFailoverStatus: StateFlow<FailoverStatusUpdate?> = _liveFailoverStatus.asStateFlow()

    private val _modelTestBanner = MutableStateFlow<String?>(null)
    val modelTestBanner: StateFlow<String?> = _modelTestBanner.asStateFlow()

    private val _isTestingModel = MutableStateFlow(false)
    val isTestingModel: StateFlow<Boolean> = _isTestingModel.asStateFlow()

    private val _lastFailedPrompt = MutableStateFlow<String?>(null)
    val lastFailedPrompt: StateFlow<String?> = _lastFailedPrompt.asStateFlow()

    private val _voiceStudioBanner = MutableStateFlow<String?>(null)
    val voiceStudioBanner: StateFlow<String?> = _voiceStudioBanner.asStateFlow()

    private val _isRefreshingCloudVoices = MutableStateFlow(false)
    val isRefreshingCloudVoices: StateFlow<Boolean> = _isRefreshingCloudVoices.asStateFlow()

    val geminiCatalogue: StateFlow<GeminiCatalogueSnapshot> = aiEngine.geminiCatalogue
    val geminiTelemetry: StateFlow<GeminiRuntimeTelemetry> = aiEngine.geminiTelemetry

    val settings: StateFlow<HumeraSettings> = preferencesRepo.settingsFlow
        .stateIn(runtimeScope, SharingStarted.Eagerly, HumeraSettings())

    val messages: StateFlow<List<ConversationMessageEntity>> = conversationDao.observeMessages()
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryItemEntity>> = memoryDao.observeMemories()
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val automationLogs: StateFlow<List<AutomationLogEntity>> = automationLogDao.observeLogs()
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val apiKeys: StateFlow<List<ApiKeyEntity>> = apiKeyManager.allKeysFlow
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalTokensUsed: StateFlow<Long> = tokenUsageDao.observeTotalTokens()
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), 0L)

    val appAliases: StateFlow<Map<String, String>> = preferencesRepo.appAliasesFlow
        .stateIn(runtimeScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val telemetry: StateFlow<DeviceTelemetry> = deviceControl.telemetry
    val audioLevel: StateFlow<Float> = combine(speechEngine.audioLevel, speechOutput.audioLevel) { inLvl, outLvl ->
        maxOf(inLvl, outLvl)
    }.stateIn(runtimeScope, SharingStarted.Eagerly, 0f)
    val partialTranscript: StateFlow<String> = speechEngine.partialText
    val isListening: StateFlow<Boolean> = speechEngine.isListening
    val isSpeaking: StateFlow<Boolean> = speechOutput.isSpeaking
    val voiceRuntimeStatus: StateFlow<VoiceRuntimeStatus> = speechOutput.runtimeStatus
    val availableVoices: StateFlow<List<VoiceProfile>> = speechOutput.availableVoices
    val installedTtsEngines: StateFlow<List<InstalledTtsEngineInfo>> = speechOutput.installedEngines

    val activeNotifications: StateFlow<List<ActiveNotificationItem>> = HumeraNotificationListenerService.notifications
    val isAccessibilityConnected: StateFlow<Boolean> = HumeraAccessibilityService.isServiceConnected
    val latestScreenContext: StateFlow<ScreenContext?> = HumeraAccessibilityService.latestScreenContext
    val isScreenProjectionActive: StateFlow<Boolean> = ScreenCaptureSessionHolder.isProjectionActive
    val screenVisionStatus: StateFlow<ScreenVisionStatus> = ScreenCaptureSessionHolder.screenVisionStatus
    val isForegroundServiceRunning: StateFlow<Boolean> = HumeraServiceBus.isForegroundRunning
    val isServicePaused: StateFlow<Boolean> = HumeraServiceBus.isPaused
    val isWakeStandbyActive: StateFlow<Boolean> = HumeraServiceBus.isWakeStandbyActive
    val wakeStatusMessage: StateFlow<String> = HumeraServiceBus.wakeStatusMessage
    val isBubbleVisible: StateFlow<Boolean> = HumeraServiceBus.isBubbleVisible
    val isMicrophoneActiveInBackground: StateFlow<Boolean> = HumeraServiceBus.isMicrophoneActiveInBackground
    val foregroundServiceTypeLabel: StateFlow<String> = HumeraServiceBus.foregroundServiceTypeLabel
    val lastWakeEventAtMs: StateFlow<Long?> = HumeraServiceBus.lastWakeEventAtMs
    val lastWakeConfidence: StateFlow<Float> = HumeraServiceBus.lastWakeConfidence
    val lastBackgroundError: StateFlow<String?> = HumeraServiceBus.lastBackgroundError
    val voiceLifecycleState: StateFlow<VoiceLifecycleState> = HumeraServiceBus.voiceLifecycleState
    val micOwner: StateFlow<MicOwner> = HumeraServiceBus.micOwner
    val activeAudioRoute: StateFlow<String> = offlineWakeDetector.activeAudioRoute
    val enrolledWakeTemplateCount: StateFlow<Int> = offlineWakeDetector.enrolledTemplateCount
    val wakeNoiseFloorRms: StateFlow<Float> = offlineWakeDetector.noiseFloorRms
    val screenFusionEngine = ScreenContextFusionEngine()
    val unlockPendingTaskManager = UnlockPendingTaskManager()

    private val _isDeviceAdminLockActive = MutableStateFlow(deviceControl.isDeviceAdminActive())
    val isDeviceAdminLockActive: StateFlow<Boolean> = _isDeviceAdminLockActive.asStateFlow()

    val fusedScreenSnapshot: StateFlow<FusedScreenSnapshot?> = screenFusionEngine.latestSnapshot
    val pendingUnlockTask: StateFlow<PendingUnlockTask?> = unlockPendingTaskManager.pendingTask
    val unlockResumeState: StateFlow<UnlockResumeState> = unlockPendingTaskManager.resumeState

    val diagnosticLogs: StateFlow<List<DiagnosticLogEntry>> = HumeraDiagnosticsLogger.entries

    val taskOrchestrator = TaskOrchestrator(
        deviceControl = deviceControl,
        appManager = appManager,
        accessibilityController = accessibilityController,
        automationLogDao = automationLogDao,
        onOpenCameraRequested = {
            _showCameraOverlay.value = true
            bringAppToFrontForConfirmation()
        },
        onAnalyzeScreenRequested = { instruction -> analyzeCurrentScreenSuspend(instruction) },
        fusionEngine = screenFusionEngine,
        onVisualLocateElement = { targetQuery -> locateElementVisuallySuspend(targetQuery) },
        onReadNotificationsRequested = { summarizeActiveNotifications() },
        onUnlockAndResumeRequested = { followUp -> requestUnlockAndOptionallyResume(followUp, speakReply = true) }
    )

    val taskExecutionState: StateFlow<TaskExecutionState> = taskOrchestrator.executionState

    private var activeAiJob: Job? = null
    private var suppressNextContinuousRearm = false
    private var lastWasSpeaking = false
    private var lastSessionWasBackground = false
    private val backgroundCaptureInFlight = AtomicBoolean(false)

    init {
        refreshPermissionsAndTelemetry()

        runtimeScope.launch {
            combine(preferencesRepo.favoritePackagesFlow, preferencesRepo.appAliasesFlow) { favs, aliases ->
                favs to aliases
            }.collect { (favs, aliases) ->
                _installedApps.value = appManager.loadLaunchableApps(favs, aliases)
            }
        }

        // Push audio levels and task execution progress to the Floating Orb in real time
        runtimeScope.launch {
            audioLevel.collect { lvl ->
                HumeraServiceBus.publishAudioLevel(lvl)
            }
        }

        runtimeScope.launch {
            taskExecutionState.collect { st ->
                HumeraServiceBus.publishExecutionProgress(st.progress)
                if (st.pendingConfirmation != null && lastSessionWasBackground) {
                    // Sensitive action requires visible user approval — bring MainActivity forward
                    bringAppToFrontForConfirmation()
                }
            }
        }

        // Manage SPEAKING -> RESUME_WAKE_STANDBY -> IDLE transitions cleanly
        runtimeScope.launch {
            speechOutput.isSpeaking.collect { speaking ->
                if (speaking) {
                    lastWasSpeaking = true
                    setAssistantState(AssistantState.SPEAKING)
                    setVoiceLifecycle(VoiceLifecycleState.SPEAKING)
                } else {
                    if (_assistantState.value == AssistantState.SPEAKING) {
                        setAssistantState(AssistantState.IDLE)
                    }
                    val shouldContinuousRearm = lastWasSpeaking &&
                        !suppressNextContinuousRearm &&
                        !lastSessionWasBackground &&
                        settings.value.continuousConversationEnabled &&
                        settings.value.microphoneAllowed &&
                        permissionTracker.hasMicrophonePermission() &&
                        _assistantState.value == AssistantState.IDLE &&
                        !taskExecutionState.value.isRunning

                    val wasBg = lastSessionWasBackground
                    lastWasSpeaking = false
                    suppressNextContinuousRearm = false

                    if (shouldContinuousRearm) {
                        delay(350L)
                        if (_assistantState.value == AssistantState.IDLE && !isListening.value) {
                            toggleVoiceListening()
                        }
                    } else if (wasBg || settings.value.voiceActivationEnabled) {
                        lastSessionWasBackground = false
                        backgroundCaptureInFlight.set(false)
                        setMicOwner(MicOwner.NONE)
                        setVoiceLifecycle(VoiceLifecycleState.RESUME_WAKE_STANDBY)
                        rearmOfflineWakeStandbyIfEligible()
                    } else {
                        setVoiceLifecycle(VoiceLifecycleState.IDLE)
                    }
                }
            }
        }

        runtimeScope.launch(Dispatchers.IO) {
            delay(1500L)
            applyDataRetentionInternal(settings.value.dataRetentionDays)
        }
    }

    fun isCapturingCommandNow(): Boolean {
        return backgroundCaptureInFlight.get() ||
            isListening.value ||
            isSpeaking.value ||
            HumeraServiceBus.micOwner.value == MicOwner.SPEECH_RECOGNIZER ||
            HumeraServiceBus.micOwner.value == MicOwner.ENROLLMENT
    }

    private fun setAssistantState(state: AssistantState) {
        _assistantState.value = state
        HumeraServiceBus.publishState(state)
    }

    private fun setVoiceLifecycle(state: VoiceLifecycleState) {
        HumeraServiceBus.publishVoiceLifecycle(state)
    }

    private fun setMicOwner(owner: MicOwner) {
        HumeraServiceBus.publishMicOwner(owner)
    }

    fun refreshPermissionsAndTelemetry() {
        deviceControl.refreshTelemetry()
        _isDeviceAdminLockActive.value = deviceControl.isDeviceAdminActive()
        val statuses = permissionTracker.collectAllStatuses()
        _permissionStatuses.value = statuses
        _permissionSummary.value = permissionTracker.summarizePermissions(statuses)
        speechOutput.refreshLocalCatalog()
    }

    fun lockDeviceNow(): Pair<Boolean, String> {
        val result = deviceControl.lockDevice(accessibilityController)
        _isDeviceAdminLockActive.value = deviceControl.isDeviceAdminActive()
        _statusBanner.value = result.second
        if (!result.first) {
            _errorBanner.value = result.second
        }
        return result
    }

    fun deactivateDeviceAdminLock(): Boolean {
        val removed = deviceControl.deactivateDeviceAdmin()
        _isDeviceAdminLockActive.value = deviceControl.isDeviceAdminActive()
        _statusBanner.value = if (removed) {
            "Optional Device Admin lock fallback removed."
        } else {
            "Device Admin lock was not active."
        }
        return removed
    }

    fun requestUnlockAndOptionallyResume(
        postUnlockCommand: String?,
        speakReply: Boolean = true
    ): Pair<Boolean, String> {
        if (!deviceControl.isDeviceLocked()) {
            if (!postUnlockCommand.isNullOrBlank()) {
                submitUserCommand(postUnlockCommand, speakReply = speakReply)
                return true to "Device is already unlocked. Running: $postUnlockCommand"
            }
            return true to "Your phone is already unlocked."
        }
        if (!postUnlockCommand.isNullOrBlank()) {
            unlockPendingTaskManager.queuePendingTask(
                commandText = postUnlockCommand,
                speakReply = speakReply
            )
        }
        val (launched, msg) = deviceControl.launchNativeUnlockPrompt()
        _statusBanner.value = msg
        return launched to msg
    }

    fun onDeviceUnlockedByUser() {
        deviceControl.refreshTelemetry()
        val pending = unlockPendingTaskManager.consumePendingTaskOnUnlock() ?: return
        if (pending.commandText.isNotBlank()) {
            _statusBanner.value = "Phone unlocked — resuming: ${pending.commandText}"
            submitUserCommand(pending.commandText, speakReply = pending.speakReply)
        }
    }

    fun onDeviceUnlockCancelledOrFailed(reason: String = "Unlock cancelled by user.") {
        unlockPendingTaskManager.markCancelled(reason)
        _statusBanner.value = reason
    }

    fun cancelPendingUnlockTask() {
        unlockPendingTaskManager.markCancelled("Pending post-unlock task cancelled by user.")
        _statusBanner.value = "Pending unlock task cancelled."
    }

    private fun summarizeActiveNotifications(): String {
        if (!permissionTracker.isNotificationListenerEnabled()) {
            return "Notification access is not enabled. Enable Notification Access in Permission Hub."
        }
        val items = activeNotifications.value
        if (items.isEmpty()) return "You have no active notifications right now."
        val summary = items.take(5).joinToString("; ") { item ->
            val textPart = item.text.take(60)
            "${item.appName}: ${item.title.ifBlank { textPart }}"
        }
        return "You have ${items.size} active notification(s). Top items: $summary."
    }

    fun clearError() {
        _errorBanner.value = null
        HumeraServiceBus.publishBackgroundError(null)
        if (_assistantState.value == AssistantState.ERROR) {
            setAssistantState(AssistantState.IDLE)
        }
    }

    fun openCameraVision() {
        if (!settings.value.cameraAllowed) {
            _errorBanner.value = "Camera access is disabled in Humera Privacy Settings."
            return
        }
        _visionError.value = null
        _showCameraOverlay.value = true
    }

    fun closeCameraVision() {
        _showCameraOverlay.value = false
    }

    fun clearLatestVisionResult() {
        _latestVisionResult.value = null
        _visionError.value = null
    }

    // ==================== BACKGROUND WAKE & DIRECT BACKGROUND VOICE CAPTURE ====================

    /**
     * Called directly by [HumeraForegroundService] when [OfflineWakeWordDetector] detects the wake phrase.
     * Follows the strict 8-stage voice lifecycle entirely in the background WITHOUT opening MainActivity:
     *   WAKE_STANDBY -> WAKE_DETECTED -> stopAndAwaitRelease(AudioRecord) -> COMMAND_CAPTURE
     *   -> PROCESSING -> EXECUTING -> SPEAKING -> RESUME_WAKE_STANDBY
     */
    fun handleBackgroundWakeTriggered(confidence: Float) {
        runtimeScope.launch {
            if (!backgroundCaptureInFlight.compareAndSet(false, true)) {
                Log.d(TAG, "Ignoring duplicate wake trigger while command capture is already in flight.")
                return@launch
            }
            lastSessionWasBackground = true
            setVoiceLifecycle(VoiceLifecycleState.WAKE_DETECTED)
            setAssistantState(AssistantState.WAKE_DETECTED)
            HumeraServiceBus.publishWakeStatus(false, "Wake detected (${(confidence * 100).toInt()}%) — releasing mic...")
            HumeraDiagnosticsLogger.log(
                type = DiagnosticEventType.WAKE_DETECTED,
                message = "Background wake trigger accepted",
                metadata = mapOf("confidence" to String.format(java.util.Locale.US, "%.2f", confidence))
            )

            // 1. Confirmed AudioRecord stop + release BEFORE opening SpeechRecognizer (single mic owner!)
            val released = offlineWakeDetector.stopAndAwaitRelease(timeoutMs = 1200L)
            setMicOwner(MicOwner.NONE)
            HumeraDiagnosticsLogger.log(
                type = DiagnosticEventType.MIC_RELEASED,
                message = "Offline wake AudioRecord release confirmed=$released"
            )
            delay(160L)
            startCommandCaptureInternal(fromBackground = true, sourceLabel = "Wake word")
        }
    }

    /**
     * Called when user double-taps the Floating Humera Orb. Captures and executes a voice command
     * in the background WITHOUT opening MainActivity.
     */
    fun triggerBackgroundVoiceCapture(source: String = "Floating Orb") {
        runtimeScope.launch {
            if (!settings.value.microphoneAllowed || !permissionTracker.hasMicrophonePermission()) {
                val msg = "Microphone permission is required for background voice commands."
                _errorBanner.value = msg
                HumeraServiceBus.publishBackgroundError(msg)
                setAssistantState(AssistantState.ERROR)
                return@launch
            }
            if (!backgroundCaptureInFlight.compareAndSet(false, true)) {
                interruptAllActivity("Stopped.")
                return@launch
            }
            lastSessionWasBackground = true
            setVoiceLifecycle(VoiceLifecycleState.WAKE_DETECTED)
            setAssistantState(AssistantState.WAKE_DETECTED)
            offlineWakeDetector.stopAndAwaitRelease(timeoutMs = 1200L)
            setMicOwner(MicOwner.NONE)
            delay(100L)
            startCommandCaptureInternal(fromBackground = true, sourceLabel = source)
        }
    }

    private fun startCommandCaptureInternal(fromBackground: Boolean, sourceLabel: String) {
        if (speechOutput.isSpeaking.value || activeAiJob?.isActive == true) {
            suppressNextContinuousRearm = true
            speechOutput.interruptImmediately()
            activeAiJob?.cancel()
            activeAiJob = null
            _streamingResponse.value = ""
        }

        _errorBanner.value = null
        setMicOwner(MicOwner.SPEECH_RECOGNIZER)
        setVoiceLifecycle(VoiceLifecycleState.COMMAND_CAPTURE)
        setAssistantState(AssistantState.LISTENING)
        _statusBanner.value = if (fromBackground) {
            "$sourceLabel activated — listening..."
        } else {
            "Listening... speak naturally or say \"${settings.value.wakePhrase}\""
        }

        speechEngine.startCommandListening(
            languageSetting = settings.value.assistantLanguage,
            onPartial = { partial ->
                _statusBanner.value = partial
                handlePartialControlCommand(partial)
            },
            onFinalResult = { transcript ->
                setMicOwner(MicOwner.NONE)
                setVoiceLifecycle(VoiceLifecycleState.PROCESSING)
                handleVoiceTranscript(transcript, fromBackground = fromBackground)
            },
            onError = { err ->
                setMicOwner(MicOwner.NONE)
                _statusBanner.value = err
                if (_assistantState.value == AssistantState.LISTENING || _assistantState.value == AssistantState.WAKE_DETECTED) {
                    setAssistantState(AssistantState.IDLE)
                }
                backgroundCaptureInFlight.set(false)
                if (fromBackground || settings.value.voiceActivationEnabled) {
                    lastSessionWasBackground = false
                    setVoiceLifecycle(VoiceLifecycleState.RESUME_WAKE_STANDBY)
                    rearmOfflineWakeStandbyIfEligible()
                } else {
                    setVoiceLifecycle(VoiceLifecycleState.IDLE)
                }
            }
        )
    }

    private fun rearmOfflineWakeStandbyIfEligible() {
        val s = settings.value
        if (HumeraServiceBus.isForegroundRunning.value &&
            !HumeraServiceBus.isPaused.value &&
            s.voiceActivationEnabled &&
            s.microphoneAllowed &&
            permissionTracker.hasMicrophonePermission() &&
            !isCapturingCommandNow()
        ) {
            val intent = Intent(appContext, HumeraForegroundService::class.java).apply {
                action = HumeraForegroundService.ACTION_REARM_WAKE
            }
            try {
                appContext.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to send wake re-arm intent", e)
                setVoiceLifecycle(VoiceLifecycleState.IDLE)
            }
        } else {
            setVoiceLifecycle(VoiceLifecycleState.IDLE)
        }
    }

    private fun bringAppToFrontForConfirmation() {
        try {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            appContext.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not bring MainActivity forward", e)
        }
    }

    // ==================== ONE-TAP VERIFIED BACKGROUND ACTIVATION ====================

    /**
     * Verified one-tap activation for **"ENABLE BACKGROUND HUMERA"**.
     * Checks real permissions (never fakes success), persists preferences, starts the foreground
     * service, activates the Floating Orb if Overlay permission is granted, and activates offline
     * wake-word standby if voice samples are enrolled.
     */
    fun enableBackgroundHumera(): Pair<Boolean, String> {
        refreshPermissionsAndTelemetry()
        val hasMic = permissionTracker.hasMicrophonePermission()
        val hasOverlay = permissionTracker.hasOverlayPermission()
        val hasNotif = permissionTracker.hasNotificationPermission()

        if (!hasMic && !hasOverlay) {
            val msg = "Grant Microphone or Overlay permission first before activating Background Humera."
            _errorBanner.value = msg
            HumeraServiceBus.publishBackgroundError(msg)
            return false to msg
        }

        val shouldEnableOrb = hasOverlay
        val shouldEnableWake = hasMic && settings.value.microphoneAllowed

        updateSettings {
            it.copy(
                backgroundAssistantEnabled = true,
                floatingBubbleEnabled = shouldEnableOrb,
                voiceActivationEnabled = shouldEnableWake,
                onboardingCompleted = true
            )
        }
        startOrUpdateForegroundService()

        val summaryParts = buildList {
            add("Background service active")
            if (shouldEnableOrb) add("Floating Orb enabled")
            else add("Floating Orb awaiting Overlay permission")
            if (shouldEnableWake) {
                if (enrolledWakeTemplateCount.value > 0) {
                    add("Wake-word listening for \"${settings.value.wakePhrase}\"")
                } else {
                    add("Enroll 1+ voice sample to enable offline wake-word")
                }
            }
            if (!hasNotif) add("Enable Notifications so Android shows live controls")
        }
        val msg = summaryParts.joinToString(" • ")
        _statusBanner.value = msg
        HumeraServiceBus.publishBackgroundError(null)
        return true to msg
    }

    fun pauseBackgroundAssistant() {
        if (!HumeraServiceBus.isForegroundRunning.value) return
        val intent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_PAUSE
        }
        appContext.startService(intent)
        _statusBanner.value = "Background Humera paused."
    }

    fun resumeBackgroundAssistant() {
        if (!HumeraServiceBus.isForegroundRunning.value) {
            enableBackgroundHumera()
            return
        }
        val intent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_RESUME
        }
        appContext.startService(intent)
        _statusBanner.value = "Background Humera resumed."
    }

    fun stopBackgroundAssistant() {
        updateSettings {
            it.copy(
                backgroundAssistantEnabled = false,
                floatingBubbleEnabled = false,
                voiceActivationEnabled = false
            )
        }
        stopForegroundAssistantService()
        _statusBanner.value = "Background Humera stopped."
    }

    // ==================== VOICE STUDIO CONTROLS ====================

    fun refreshCloudTtsVoices(proxyUrl: String = settings.value.cloudTtsProxyUrl, authToken: String = settings.value.cloudTtsAuthToken) {
        if (_isRefreshingCloudVoices.value) return
        runtimeScope.launch {
            _isRefreshingCloudVoices.value = true
            _voiceStudioBanner.value = "Checking Cloud Chirp 3 HD HTTPS proxy..."
            try {
                val res = speechOutput.refreshCloudVoices(proxyUrl, authToken)
                _voiceStudioBanner.value = res.message
            } finally {
                _isRefreshingCloudVoices.value = false
            }
        }
    }

    fun previewSelectedVoice(voice: VoiceProfile? = null, languageTag: String = settings.value.selectedVoiceLanguage) {
        val online = deviceControl.refreshTelemetry().isOnline
        speechOutput.previewVoice(
            voice = voice,
            languageTag = languageTag,
            settings = settings.value,
            isOnline = online
        )
    }

    fun stopVoicePreview() {
        speechOutput.interruptImmediately()
    }

    fun openInstallTtsVoicePack() {
        try {
            appContext.startActivity(HumeraSpeechOutputController.createInstallTtsVoiceDataIntent())
        } catch (_: Exception) {
            deviceControl.openSoundSettings()
        }
    }

    fun switchToLocalDeviceVoice() {
        updateSettings {
            it.copy(
                ttsProvider = TtsProviderType.LOCAL_DEVICE_VOICE.id,
                selectedVoiceId = ""
            )
        }
        _voiceStudioBanner.value = "Switched explicitly to Local Device Voice (Android TTS)."
        speechOutput.refreshLocalCatalog()
    }

    // ==================== MULTI-KEY VAULT MANAGEMENT ====================

    fun addApiKey(provider: AiProviderType, label: String, rawKey: String, customBaseUrl: String = "") {
        runtimeScope.launch {
            try {
                val id = withContext(Dispatchers.IO) {
                    apiKeyManager.addApiKey(provider, label, rawKey, customBaseUrl)
                }
                _keyValidationBanner.value = "Encrypted and saved ${provider.displayName} key to Android Keystore vault."
                validateApiKey(id)
            } catch (e: Exception) {
                _keyValidationBanner.value = e.message ?: "Unable to save API key."
            }
        }
    }

    fun deleteApiKey(id: Long) {
        runtimeScope.launch(Dispatchers.IO) {
            apiKeyManager.deleteKey(id)
            aiEngine.modelRegistry.invalidateKeyCache(id)
            aiEngine.healthManager.resetKeyHealth(id)
            _keyValidationBanner.value = "API key removed from local vault."
        }
    }

    fun setApiKeyEnabled(id: Long, enabled: Boolean) {
        runtimeScope.launch(Dispatchers.IO) {
            apiKeyManager.setKeyEnabled(id, enabled)
            if (enabled) {
                aiEngine.refreshGeminiModels(forceRefresh = true)
            } else {
                aiEngine.modelRegistry.invalidateKeyCache(id)
            }
        }
    }

    fun resetApiKeyHealth(id: Long) {
        runtimeScope.launch(Dispatchers.IO) {
            apiKeyManager.resetKeyHealth(id)
            aiEngine.healthManager.resetKeyHealth(id)
            _keyValidationBanner.value = "Key cooldown and quota flag reset."
        }
    }

    fun validateApiKey(id: Long) {
        runtimeScope.launch {
            _validatingKeyId.value = id
            _keyValidationBanner.value = "Validating API key over HTTPS..."
            try {
                val res = withContext(Dispatchers.IO) { aiEngine.validateStoredKey(id) }
                _keyValidationBanner.value = if (res.isValid) {
                    "Verified: ${res.message}"
                } else {
                    "Validation failed: ${res.message}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _keyValidationBanner.value = "Validation error: ${e.localizedMessage ?: "Network failure"}"
            } finally {
                _validatingKeyId.value = null
            }
        }
    }

    // ==================== GEMINI MODEL DISCOVERY & DIAGNOSTICS ====================

    fun refreshGeminiModels(forceRefresh: Boolean = true) {
        runtimeScope.launch {
            _modelTestBanner.value = "Refreshing live Gemini models from Google API..."
            try {
                val (_, message) = withContext(Dispatchers.IO) {
                    aiEngine.refreshGeminiModels(forceRefresh = forceRefresh)
                }
                _modelTestBanner.value = message
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _modelTestBanner.value = "Model refresh failed: ${e.localizedMessage ?: "Network error"}"
            }
        }
    }

    fun testSelectedGeminiModel(modelId: String = settings.value.selectedModel) {
        if (_isTestingModel.value) return
        runtimeScope.launch {
            _isTestingModel.value = true
            _modelTestBanner.value = "Testing model \"$modelId\" over HTTPS..."
            try {
                val (_, msg) = withContext(Dispatchers.IO) {
                    aiEngine.testGeminiModel(modelId, settings.value)
                }
                _modelTestBanner.value = msg
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _modelTestBanner.value = "Model test failed: ${e.localizedMessage ?: "Unexpected error"}"
            } finally {
                _isTestingModel.value = false
            }
        }
    }

    fun resetGeminiModelHealth() {
        aiEngine.healthManager.resetAllHealth()
        _modelTestBanner.value = "Cleared Gemini model cooldowns and error states."
    }

    fun retryLastFailedPrompt() {
        val prompt = _lastFailedPrompt.value?.trim() ?: return
        if (prompt.isNotEmpty()) {
            _lastFailedPrompt.value = null
            submitUserCommand(rawInput = prompt, speakReply = false)
        }
    }

    // ==================== OFFLINE WAKE-WORD ENROLLMENT & LIVE CALIBRATION ====================

    fun enrollOfflineWakeWordSample() {
        if (!permissionTracker.hasMicrophonePermission()) {
            _wakeEnrollmentBanner.value = "Grant Microphone permission first before enrolling a voice sample."
            return
        }
        if (_isEnrollingWakeWord.value || _isTestingWakeWord.value) return
        val phrase = settings.value.wakePhrase
        runtimeScope.launch {
            _isEnrollingWakeWord.value = true
            _wakeEnrollmentBanner.value = "Speak \"$phrase\" clearly now (recording 1.6s offline sample)..."
            speechOutput.interruptImmediately()
            speechEngine.stopListening()
            offlineWakeDetector.stopAndAwaitRelease(timeoutMs = 1200L)
            setMicOwner(MicOwner.ENROLLMENT)
            val (ok, message) = withContext(Dispatchers.IO) {
                offlineWakeDetector.enrollWakeSample(phrase)
            }
            setMicOwner(MicOwner.NONE)
            _isEnrollingWakeWord.value = false
            _wakeEnrollmentBanner.value = message
            if (ok && settings.value.voiceActivationEnabled) {
                startOrUpdateForegroundService()
            }
        }
    }

    fun testOfflineWakeWordSample() {
        if (!permissionTracker.hasMicrophonePermission()) {
            _wakeEnrollmentBanner.value = "Grant Microphone permission first to test wake phrase."
            return
        }
        if (_isEnrollingWakeWord.value || _isTestingWakeWord.value) return
        val phrase = settings.value.wakePhrase
        val sensitivity = settings.value.wakeSensitivity
        runtimeScope.launch {
            _isTestingWakeWord.value = true
            _wakeEnrollmentBanner.value = "Testing... say \"$phrase\" now (1.6s)..."
            speechOutput.interruptImmediately()
            speechEngine.stopListening()
            offlineWakeDetector.stopAndAwaitRelease(timeoutMs = 1200L)
            setMicOwner(MicOwner.ENROLLMENT)
            val result = withContext(Dispatchers.IO) {
                offlineWakeDetector.testWakePhraseOnce(phrase, sensitivity)
            }
            setMicOwner(MicOwner.NONE)
            _isTestingWakeWord.value = false
            _wakeEnrollmentBanner.value = result.message
            rearmOfflineWakeStandbyIfEligible()
        }
    }

    fun clearOfflineWakeTemplates() {
        runtimeScope.launch(Dispatchers.IO) {
            offlineWakeDetector.clearEnrolledTemplates()
            _wakeEnrollmentBanner.value = "Cleared all local offline wake-word voice templates."
        }
    }

    // ==================== VOICE & BARGE-IN CONTROLS ====================

    fun interruptAllActivity(reason: String = "Stopped.") {
        suppressNextContinuousRearm = true
        lastSessionWasBackground = false
        backgroundCaptureInFlight.set(false)
        speechOutput.interruptImmediately()
        speechEngine.stopListening()
        setMicOwner(MicOwner.NONE)
        activeAiJob?.cancel()
        activeAiJob = null
        taskOrchestrator.cancelExecution()
        _streamingResponse.value = ""
        _liveFailoverStatus.value = null
        _statusBanner.value = reason
        setAssistantState(AssistantState.IDLE)
        setVoiceLifecycle(VoiceLifecycleState.IDLE)
        rearmOfflineWakeStandbyIfEligible()
    }

    fun toggleVoiceListening() {
        if (!settings.value.microphoneAllowed) {
            _errorBanner.value = "Microphone is paused in Humera Privacy Settings."
            setAssistantState(AssistantState.PAUSED)
            return
        }
        if (!permissionTracker.hasMicrophonePermission()) {
            _errorBanner.value = "Microphone permission is required for voice commands."
            setAssistantState(AssistantState.ERROR)
            return
        }

        if (isListening.value) {
            suppressNextContinuousRearm = true
            backgroundCaptureInFlight.set(false)
            speechEngine.stopListening()
            setMicOwner(MicOwner.NONE)
            setAssistantState(AssistantState.IDLE)
            setVoiceLifecycle(VoiceLifecycleState.IDLE)
            _statusBanner.value = "Listening stopped."
            rearmOfflineWakeStandbyIfEligible()
            return
        }

        runtimeScope.launch {
            lastSessionWasBackground = false
            backgroundCaptureInFlight.set(true)
            offlineWakeDetector.stopAndAwaitRelease(timeoutMs = 1200L)
            setMicOwner(MicOwner.NONE)
            startCommandCaptureInternal(fromBackground = false, sourceLabel = "Core")
        }
    }

    private fun handlePartialControlCommand(partial: String) {
        when (wakeWordEngine.detectControlCommand(partial)) {
            VoiceControlCommand.STOP_LISTENING -> {
                suppressNextContinuousRearm = true
                backgroundCaptureInFlight.set(false)
                speechEngine.stopListening()
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Stopped listening."
                rearmOfflineWakeStandbyIfEligible()
            }
            VoiceControlCommand.BE_QUIET -> {
                suppressNextContinuousRearm = true
                speechOutput.interruptImmediately()
                _statusBanner.value = "Speech silenced."
            }
            VoiceControlCommand.CANCEL_EVERYTHING -> {
                interruptAllActivity("Cancelled all active tasks.")
            }
            VoiceControlCommand.SLEEP_MODE -> {
                suppressNextContinuousRearm = true
                backgroundCaptureInFlight.set(false)
                speechEngine.stopListening()
                speechOutput.interruptImmediately()
                setAssistantState(AssistantState.PAUSED)
                _statusBanner.value = "Humera entered sleep mode."
            }
            else -> Unit
        }
    }

    private fun handleVoiceTranscript(rawTranscript: String, fromBackground: Boolean) {
        val control = wakeWordEngine.detectControlCommand(rawTranscript)
        when (control) {
            VoiceControlCommand.STOP_LISTENING -> {
                suppressNextContinuousRearm = true
                backgroundCaptureInFlight.set(false)
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Stopped listening."
                rearmOfflineWakeStandbyIfEligible()
                return
            }
            VoiceControlCommand.BE_QUIET -> {
                suppressNextContinuousRearm = true
                backgroundCaptureInFlight.set(false)
                speechOutput.interruptImmediately()
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Audio muted."
                rearmOfflineWakeStandbyIfEligible()
                return
            }
            VoiceControlCommand.CANCEL_EVERYTHING -> {
                interruptAllActivity("All pending tasks cancelled.")
                return
            }
            VoiceControlCommand.SLEEP_MODE -> {
                suppressNextContinuousRearm = true
                backgroundCaptureInFlight.set(false)
                speechOutput.interruptImmediately()
                setAssistantState(AssistantState.PAUSED)
                _statusBanner.value = "Humera is sleeping. Tap the core to resume."
                return
            }
            VoiceControlCommand.WAKE_UP -> {
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Humera is awake and ready."
                speakIfAllowed("I'm awake and ready to assist.", "en-IN")
                return
            }
            null -> Unit
        }

        val cleaned = wakeWordEngine.stripWakePhrase(rawTranscript, settings.value.wakePhrase)
            .ifBlank { rawTranscript }
        submitUserCommand(cleaned, speakReply = true, fromBackground = fromBackground)
    }

    // ==================== INTELLIGENT COMMAND & STREAMING ENGINE ====================

    fun submitUserCommand(
        rawInput: String,
        speakReply: Boolean = true,
        forceAutomationPlanner: Boolean = false,
        fromBackground: Boolean = false
    ) {
        val input = rawInput.trim()
        if (input.isEmpty()) {
            backgroundCaptureInFlight.set(false)
            rearmOfflineWakeStandbyIfEligible()
            return
        }

        lastSessionWasBackground = fromBackground
        suppressNextContinuousRearm = false
        speechOutput.interruptImmediately()
        activeAiJob?.cancel()
        _errorBanner.value = null
        _lastFailedPrompt.value = null
        _streamingResponse.value = ""
        _liveFailoverStatus.value = null

        val currentSettings = settings.value
        val online = deviceControl.refreshTelemetry().isOnline
        val provider = AiProviderType.fromId(currentSettings.selectedProvider)

        activeAiJob = runtimeScope.launch {
            val parseStartMs = System.currentTimeMillis()
            conversationDao.insertMessage(
                ConversationMessageEntity(role = "user", content = input)
            )

            // Fast-path multilingual natural command router (Emergency Stop, Lock, Unlock+Resume,
            // Screen Vision queries, multi-step ChatGPT / Instagram / YouTube automation, local telemetry)
            when (val fastRoute = NaturalCommandPlanner.tryPlan(input)) {
                is FastPathRoute.EmergencyStop -> {
                    unlockPendingTaskManager.clear()
                    interruptAllActivity(fastRoute.spokenReply)
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = fastRoute.spokenReply,
                            taskSummary = "Emergency Stop"
                        )
                    )
                    if (speakReply) speakIfAllowed(fastRoute.spokenReply, "en-IN")
                    else finalizeNonSpokenTurn()
                    return@launch
                }
                is FastPathRoute.LockDevice -> {
                    val (ok, note) = lockDeviceNow()
                    val reply = if (ok) {
                        if (fastRoute.enterStandby) "$note Entering standby mode." else note
                    } else note
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = reply,
                            taskSummary = if (ok) "Device Locked" else "Lock Unavailable"
                        )
                    )
                    if (ok && fastRoute.enterStandby && !currentSettings.lockScreenAssistantEnabled) {
                        setAssistantState(AssistantState.PAUSED)
                    } else {
                        setAssistantState(AssistantState.IDLE)
                    }
                    if (speakReply) speakIfAllowed(reply, "en-IN")
                    else finalizeNonSpokenTurn()
                    return@launch
                }
                is FastPathRoute.UnlockAndResume -> {
                    val (ok, note) = requestUnlockAndOptionallyResume(fastRoute.postUnlockCommand, speakReply)
                    val reply = if (ok) fastRoute.spokenReply else note
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = reply,
                            taskSummary = "Android Keyguard Unlock Flow"
                        )
                    )
                    setAssistantState(AssistantState.IDLE)
                    if (speakReply && deviceControl.isDeviceLocked()) speakIfAllowed(reply, "en-IN")
                    else finalizeNonSpokenTurn()
                    return@launch
                }
                is FastPathRoute.ScreenVisionQuery -> {
                    handleScreenVisionVoiceQuery(
                        query = fastRoute.prompt,
                        detailed = fastRoute.detailed,
                        settings = currentSettings,
                        isOnline = online,
                        speakReply = speakReply
                    )
                    return@launch
                }
                is FastPathRoute.PlannedAutomation -> {
                    val parseMs = (System.currentTimeMillis() - parseStartMs).coerceAtLeast(1L)
                    val replyText = fastRoute.spokenReply
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = replyText,
                            taskSummary = "${fastRoute.plan.actions.size} actions • Fast Planner (${parseMs}ms)"
                        )
                    )
                    setAssistantState(AssistantState.EXECUTING)
                    setVoiceLifecycle(VoiceLifecycleState.EXECUTING)
                    _statusBanner.value = "${fastRoute.plan.actions.size} step(s) executing..."
                    if (currentSettings.adaptiveScreenMonitoring) {
                        ScreenCaptureSessionHolder.activeService?.setAdaptiveIntervalMs(900L)
                    }
                    if (speakReply) speakIfAllowed(replyText, "en-IN")

                    taskOrchestrator.executePlan(
                        scope = runtimeScope,
                        plan = fastRoute.plan,
                        prompt = input,
                        settings = currentSettings,
                        installedApps = _installedApps.value,
                        aliases = appAliases.value,
                        initialMetrics = AutomationLatencyMetrics(intentParsingMs = parseMs),
                        onFinished = { summary ->
                            if (currentSettings.adaptiveScreenMonitoring) {
                                ScreenCaptureSessionHolder.activeService?.setAdaptiveIntervalMs(2500L)
                            }
                            _statusBanner.value = summary
                            if (!speechOutput.isSpeaking.value) {
                                setAssistantState(AssistantState.IDLE)
                                finalizeNonSpokenTurn()
                            }
                        }
                    )
                    return@launch
                }
                null -> Unit
            }

            if (currentSettings.localOnlyMode || !online) {
                handleOfflineOrLocalCommand(input, speakReply, isLocalOnly = currentSettings.localOnlyMode)
                return@launch
            }

            setAssistantState(AssistantState.CONNECTING)
            _statusBanner.value = "Connecting to ${provider.displayName}..."

            try {
                val likelyAction = forceAutomationPlanner || looksLikeDeviceOrMultiAction(input)
                val wantsVisualScreenshot = looksLikeVisualScreenshotRequest(input)
                val wantsScreenReading = looksLikeScreenReadingQuery(input)

                // Layer A (Accessibility-first): Answer screen-reading queries using structured Accessibility ScreenContext
                // BEFORE taking unnecessary MediaProjection screenshots!
                val accessibilityContext = if (wantsScreenReading && !wantsVisualScreenshot) {
                    accessibilityController.getFreshOrCachedScreenContext()?.takeUnless { it.isEmpty }
                } else null

                if (likelyAction && accessibilityContext == null) {
                    setAssistantState(AssistantState.THINKING)
                    setVoiceLifecycle(VoiceLifecycleState.PROCESSING)
                    _statusBanner.value = "Planning safe actions..."
                    val parsed = aiEngine.planCommand(
                        userPrompt = input,
                        settings = currentSettings,
                        knownAppAliases = appAliases.value,
                        onStatusUpdate = { update ->
                            _liveFailoverStatus.value = update
                            _statusBanner.value = update.message
                        }
                    )

                    val planModelLabel = parsed.actualModelVersion?.takeIf { it.isNotBlank() }
                        ?: "Actual model version unavailable"

                    if (parsed.taskPlan.intent == "clarification_needed" || parsed.clarificationQuestion.isNotBlank()) {
                        val question = parsed.clarificationQuestion.ifBlank { parsed.assistantReply }
                        conversationDao.insertMessage(
                            ConversationMessageEntity(
                                role = "assistant",
                                content = question,
                                languageTag = parsed.detectedLanguage,
                                taskSummary = "Clarification • $planModelLabel"
                            )
                        )
                        _statusBanner.value = "Awaiting clarification..."
                        setAssistantState(AssistantState.IDLE)
                        if (speakReply) speakIfAllowed(question, parsed.detectedLanguage)
                        else finalizeNonSpokenTurn()
                        return@launch
                    }

                    if (parsed.taskPlan.actions.isNotEmpty()) {
                        val replyText = parsed.assistantReply.ifBlank {
                            "Planned ${parsed.taskPlan.actions.size} step(s). Executing with verification."
                        }
                        conversationDao.insertMessage(
                            ConversationMessageEntity(
                                role = "assistant",
                                content = replyText,
                                languageTag = parsed.detectedLanguage,
                                taskSummary = "${parsed.taskPlan.actions.size} actions • $planModelLabel"
                            )
                        )
                        setAssistantState(AssistantState.EXECUTING)
                        setVoiceLifecycle(VoiceLifecycleState.EXECUTING)
                        _statusBanner.value = "${parsed.taskPlan.actions.size} step(s) executing..."
                        if (speakReply) speakIfAllowed(replyText, parsed.detectedLanguage)

                        taskOrchestrator.executePlan(
                            scope = runtimeScope,
                            plan = parsed.taskPlan,
                            prompt = input,
                            settings = currentSettings,
                            installedApps = _installedApps.value,
                            aliases = appAliases.value,
                            onFinished = { summary ->
                                _statusBanner.value = summary
                                if (!speechOutput.isSpeaking.value) {
                                    setAssistantState(AssistantState.IDLE)
                                    finalizeNonSpokenTurn()
                                }
                            }
                        )
                        return@launch
                    } else if (parsed.assistantReply.isNotBlank()) {
                        conversationDao.insertMessage(
                            ConversationMessageEntity(
                                role = "assistant",
                                content = parsed.assistantReply,
                                languageTag = parsed.detectedLanguage,
                                taskSummary = planModelLabel
                            )
                        )
                        _statusBanner.value = "Successfully answered using: $planModelLabel"
                        setAssistantState(AssistantState.IDLE)
                        if (speakReply) speakIfAllowed(parsed.assistantReply, parsed.detectedLanguage)
                        else finalizeNonSpokenTurn()
                        return@launch
                    }
                }

                // Pure streaming conversation (with System A Accessibility ScreenContext injected ONLY for screen queries —
                // ordinary chats NEVER capture or send screenshots)
                val history = conversationDao.getRecentMessages(16).reversed()
                val memoryItems = memoryDao.getAllMemories()
                val effectivePrompt = if (accessibilityContext != null) {
                    setAssistantState(AssistantState.SCREEN_VISION)
                    "User question about current Android screen: $input\n\nStructured Accessibility ScreenContext (System A, privacy-filtered):\n${accessibilityContext.toPromptSummary()}"
                } else {
                    setAssistantState(AssistantState.THINKING)
                    input
                }
                setVoiceLifecycle(VoiceLifecycleState.PROCESSING)
                val completion = aiEngine.streamConversation(
                    userMessage = effectivePrompt,
                    historyEntities = history,
                    settings = currentSettings,
                    memories = memoryItems,
                    onPartialResponse = { partial ->
                        _streamingResponse.value = partial
                    },
                    onResetPartial = {
                        _streamingResponse.value = ""
                    },
                    onStatusUpdate = { update ->
                        _liveFailoverStatus.value = update
                        _statusBanner.value = update.message
                    }
                )
                _streamingResponse.value = ""
                if (completion.text.isNotBlank()) {
                    val detectedBcp47 = VoiceLanguageDetector.detectBcp47Language(
                        text = completion.text,
                        preferredLanguageTag = currentSettings.selectedVoiceLanguage,
                        autoDetectEnabled = currentSettings.voiceAutoLanguageDetect
                    )
                    val shortTag = when {
                        detectedBcp47.startsWith("hi", true) -> "HI"
                        detectedBcp47.startsWith("bn", true) -> "BN"
                        else -> "EN"
                    }
                    val actualVersionText = completion.displayModelVersion
                    val metaParts = buildList {
                        add(actualVersionText)
                        if (completion.latencyMs > 0L) add("${completion.latencyMs}ms")
                        if (completion.tokenUsage.totalTokens > 0) add("${completion.tokenUsage.totalTokens} tok")
                    }
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = completion.text,
                            languageTag = shortTag,
                            taskSummary = metaParts.joinToString(" • ")
                        )
                    )
                    _statusBanner.value = "Successfully answered using: $actualVersionText"
                    setAssistantState(AssistantState.IDLE)
                    if (speakReply) speakIfAllowed(completion.text, detectedBcp47)
                    else finalizeNonSpokenTurn()
                } else {
                    _lastFailedPrompt.value = input
                    _errorBanner.value = "${provider.displayName} returned an empty response."
                    setAssistantState(AssistantState.ERROR)
                    finalizeNonSpokenTurn()
                }
            } catch (e: MalformedAiPlanException) {
                Log.e(TAG, "Malformed AI plan", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                _errorBanner.value = e.message ?: "AI returned an invalid command plan. Please rephrase."
                _statusBanner.value = "Invalid task plan rejected."
                setAssistantState(AssistantState.ERROR)
                finalizeNonSpokenTurn()
            } catch (e: AiProviderException) {
                Log.e(TAG, "AI provider error (${e.kind})", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                val friendly = when (e.kind) {
                    AiErrorKind.NO_ACTIVE_KEYS -> e.message
                    AiErrorKind.NETWORK_UNAVAILABLE ->
                        "Network unavailable. Try local commands (battery, flashlight, volume, open app) or check connectivity."
                    AiErrorKind.QUOTA_EXCEEDED ->
                        "Quota reached across eligible models/keys. Wait for cooldown or add another API key in Settings -> AI Models & API Keys."
                    AiErrorKind.RATE_LIMITED ->
                        "Rate limit hit across active models/keys. Automatic cooldowns applied."
                    AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.MODEL_UNAVAILABLE -> e.message
                    else -> e.message
                }
                _errorBanner.value = friendly
                _statusBanner.value = "Attention needed (${e.kind.name})."
                setAssistantState(AssistantState.ERROR)
                if (fromBackground && speakReply) speakIfAllowed(friendly, "en-IN")
                else finalizeNonSpokenTurn()
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI request timed out", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                _errorBanner.value = "Request timed out. Check your internet connection or refresh Gemini models."
                _statusBanner.value = "Request timed out."
                setAssistantState(AssistantState.ERROR)
                finalizeNonSpokenTurn()
            } catch (e: CancellationException) {
                _streamingResponse.value = ""
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI request failed", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                _errorBanner.value = e.localizedMessage ?: "AI request failed."
                _statusBanner.value = "Attention needed."
                setAssistantState(AssistantState.ERROR)
                finalizeNonSpokenTurn()
            }
        }
    }

    private fun finalizeNonSpokenTurn() {
        backgroundCaptureInFlight.set(false)
        lastSessionWasBackground = false
        setMicOwner(MicOwner.NONE)
        if (settings.value.voiceActivationEnabled && HumeraServiceBus.isForegroundRunning.value) {
            setVoiceLifecycle(VoiceLifecycleState.RESUME_WAKE_STANDBY)
            rearmOfflineWakeStandbyIfEligible()
        } else {
            setVoiceLifecycle(VoiceLifecycleState.IDLE)
        }
    }

    private suspend fun handleOfflineOrLocalCommand(
        input: String,
        speakReply: Boolean,
        isLocalOnly: Boolean
    ) {
        val result = OfflineCommandRouter.tryExecuteOffline(
            rawInput = input,
            deviceControl = deviceControl,
            appManager = appManager,
            installedApps = _installedApps.value,
            aliases = appAliases.value,
            onOpenCamera = { openCameraVision() },
            isLocalOnlyMode = isLocalOnly
        )

        conversationDao.insertMessage(
            ConversationMessageEntity(
                role = "assistant",
                content = result.message,
                languageTag = result.languageTag,
                taskSummary = if (result.handled) "Offline local command" else "Offline notice"
            )
        )
        _statusBanner.value = result.message
        setAssistantState(AssistantState.IDLE)
        if (speakReply) speakIfAllowed(result.message, result.languageTag)
        else finalizeNonSpokenTurn()
    }

    private fun looksLikeDeviceOrMultiAction(input: String): Boolean {
        val lower = input.lowercase()
        val actionKeywords = listOf(
            "open ", "kholo", "खोलो", "খোলো", "launch ", "search ", "volume", "brightness",
            "flashlight", "torch", "टॉर्च", "টর্চ", "camera", "scroll", "swipe", "go back",
            "go home", "recents", "wifi", "wi-fi", "bluetooth", "settings", "battery", "storage",
            "device info", "play ", "pause", "next song", "previous song", "screen",
            "message", "call ", "notifications", "quick settings", "karo", "chalao", "band",
            "long press", "tap ", "click "
        )
        return actionKeywords.any { lower.contains(it) }
    }

    private fun looksLikeScreenReadingQuery(input: String): Boolean {
        val lower = input.lowercase()
        val screenReadPhrases = listOf(
            "what is on my screen", "what's on my screen", "read this screen", "read my screen",
            "summarize this screen", "summarize the screen", "explain this screen", "is screen par",
            "screen par kya", "screen padho", "screen pe kya", "स्क्रीन पर क्या", "স্ক্রিনে কী"
        )
        return screenReadPhrases.any { lower.contains(it) }
    }

    private fun looksLikeVisualScreenshotRequest(input: String): Boolean {
        val lower = input.lowercase()
        val visualHints = listOf(
            "screenshot", "look at this image", "photo on screen", "chart on screen",
            "graph on screen", "image on screen", "inspect screen visually", "visual screen"
        )
        return visualHints.any { lower.contains(it) }
    }

    private fun speakIfAllowed(text: String, langTag: String) {
        val s = settings.value
        val online = deviceControl.telemetry.value.isOnline
        val explicitLang = if (!s.voiceAutoLanguageDetect) {
            when (s.assistantLanguage) {
                "Hindi" -> "hi-IN"
                "Bengali" -> "bn-IN"
                "English" -> s.selectedVoiceLanguage
                else -> VoiceLanguageDetector.normalizeBcp47(langTag)
            }
        } else {
            null
        }
        speechOutput.speak(
            text = text,
            settings = s,
            explicitLanguageTag = explicitLang,
            isOnline = online,
            aiResponseCompletedAtMs = System.currentTimeMillis()
        )
    }

    // ==================== VISION & CAMERA AI ====================

    fun reportVisionError(message: String) {
        _visionError.value = message
        setAssistantState(AssistantState.ERROR)
    }

    fun triggerScreenAnalysis(instruction: String = "Analyze the currently visible Android screen, list key interactive controls, and summarize what is shown.") {
        runtimeScope.launch {
            val (_, summary) = analyzeCurrentScreenSuspend(instruction)
            _statusBanner.value = summary
        }
    }

    private suspend fun handleScreenVisionVoiceQuery(
        query: String,
        detailed: Boolean,
        settings: HumeraSettings,
        isOnline: Boolean,
        speakReply: Boolean
    ) {
        if (!settings.screenVisionEnabled) {
            val msg = "Screen Understanding is turned off in Settings -> Screen Vision & Device Lock."
            conversationDao.insertMessage(ConversationMessageEntity(role = "assistant", content = msg, taskSummary = "Screen Vision Off"))
            _statusBanner.value = msg
            setAssistantState(AssistantState.IDLE)
            if (speakReply) speakIfAllowed(msg, "en-IN") else finalizeNonSpokenTurn()
            return
        }

        val a11yStart = System.currentTimeMillis()
        val a11yCtx = accessibilityController.extractScreenContext()?.takeUnless { it.isEmpty }
        val a11yMs = (System.currentTimeMillis() - a11yStart).coerceAtLeast(1L)

        val wantsImageCapture = query.lowercase().let {
            it.contains("image") || it.contains("photo") || it.contains("picture") || it.contains("screenshot") || it.contains("chart")
        }
        val projectionActive = ScreenCaptureSessionHolder.isProjectionActive.value && ScreenCaptureSessionHolder.activeService != null

        // Use Layer B Visual Screen Understanding when projection is active, online, and screenshot AI processing is consented
        if (isOnline && !settings.localOnlyMode && projectionActive && settings.allowAiScreenshotProcessing &&
            (wantsImageCapture || a11yCtx == null || detailed)
        ) {
            val (ok, summary) = analyzeCurrentScreenSuspend(
                instruction = if (detailed) "$query Explain in clear detail in the user's language." else query
            )
            _statusBanner.value = summary
            if (!ok) {
                setAssistantState(AssistantState.ERROR)
                if (speakReply) speakIfAllowed(summary, "en-IN") else finalizeNonSpokenTurn()
            }
            return
        }

        if (a11yCtx != null) {
            val fused = screenFusionEngine.fuse(accessibilityContext = a11yCtx)
            if (!isOnline || settings.localOnlyMode) {
                val localSummary = buildString {
                    append("You are in ${fused.applicationName}.")
                    if (fused.screenTitle.isNotBlank()) append(" Screen: ${fused.screenTitle}.")
                    val buttons = a11yCtx.interactiveElements.take(6).map { it.displayLabel }.filter { it.isNotBlank() }
                    if (buttons.isNotEmpty()) append(" Available options: ${buttons.joinToString(", ")}.")
                }
                conversationDao.insertMessage(
                    ConversationMessageEntity(
                        role = "assistant",
                        content = localSummary,
                        taskSummary = "Layer A Accessibility (${a11yMs}ms)"
                    )
                )
                _statusBanner.value = localSummary
                setAssistantState(AssistantState.IDLE)
                if (speakReply) speakIfAllowed(localSummary, "en-IN") else finalizeNonSpokenTurn()
                return
            }

            try {
                setAssistantState(AssistantState.SCREEN_VISION)
                val history = conversationDao.getRecentMessages(10).reversed()
                val memoryItems = memoryDao.getAllMemories()
                val prompt = buildString {
                    appendLine("User question about their active Android screen: $query")
                    appendLine("Reply naturally in the user's language (Hindi/Hinglish/Bengali/English).")
                    appendLine(fused.toUnifiedPromptContext())
                }
                val completion = aiEngine.streamConversation(
                    userMessage = prompt,
                    historyEntities = history,
                    settings = settings,
                    memories = memoryItems,
                    onPartialResponse = { _streamingResponse.value = it },
                    onResetPartial = { _streamingResponse.value = "" }
                )
                _streamingResponse.value = ""
                val answer = completion.text.ifBlank { "I can see ${fused.applicationName}, with ${a11yCtx.interactiveElements.size} interactive controls." }
                conversationDao.insertMessage(
                    ConversationMessageEntity(
                        role = "assistant",
                        content = answer,
                        taskSummary = "Screen Context • ${completion.displayModelVersion}"
                    )
                )
                _statusBanner.value = "Screen analyzed (${a11yMs}ms A11y)"
                setAssistantState(AssistantState.IDLE)
                if (speakReply) speakIfAllowed(answer, "en-IN") else finalizeNonSpokenTurn()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fallback = "Visible in ${fused.applicationName}: ${a11yCtx.visibleText.take(6).joinToString(" • ")}"
                _errorBanner.value = e.localizedMessage
                _statusBanner.value = fallback
                setAssistantState(AssistantState.IDLE)
                if (speakReply) speakIfAllowed(fallback, "en-IN") else finalizeNonSpokenTurn()
            }
            return
        }

        val guide = "To inspect your screen, enable Humera Accessibility Service or start Screen Vision capture in Settings -> Screen Vision & Device Lock."
        conversationDao.insertMessage(ConversationMessageEntity(role = "assistant", content = guide, taskSummary = "Screen Vision Setup Needed"))
        _statusBanner.value = guide
        setAssistantState(AssistantState.IDLE)
        if (speakReply) speakIfAllowed(guide, "en-IN") else finalizeNonSpokenTurn()
    }

    /**
     * Layer B visual localization helper invoked by [TaskOrchestrator] dynamic recovery when an element
     * cannot be matched via Accessibility UI tree alone. Respects privacy consent and FLAG_SECURE.
     */
    private suspend fun locateElementVisuallySuspend(targetQuery: String): ElementBounds? {
        val currentSettings = settings.value
        if (!currentSettings.screenVisionEnabled || !currentSettings.allowAiScreenshotProcessing || currentSettings.localOnlyMode) {
            return null
        }
        val service = ScreenCaptureSessionHolder.activeService ?: return null
        if (!ScreenCaptureSessionHolder.isProjectionActive.value) return null
        var bmp: Bitmap? = null
        return try {
            bmp = service.captureSingleFrame(forceFresh = true) ?: return null
            if (ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(bmp)) return null
            val a11yCtx = accessibilityController.extractScreenContext()
            val dm = appContext.resources.displayMetrics
            val result = aiEngine.analyzeImage(
                bitmap = bmp,
                instruction = "Locate the exact UI element matching \"$targetQuery\" and return its visual_elements bounding box in box_2d [ymin,xmin,ymax,xmax] normalized to 0..1000.",
                settings = currentSettings,
                accessibilityHierarchyContext = a11yCtx?.toPromptSummary().orEmpty()
            )
            val snapshot = screenFusionEngine.fuse(
                accessibilityContext = a11yCtx,
                visualAnalysis = result,
                rawVisualElements = result.visualElements,
                screenWidthPx = dm.widthPixels,
                screenHeightPx = dm.heightPixels,
                frameHash = ScreenContextFusionEngine.computeFramePerceptualHash(bmp)
            )
            screenFusionEngine.matchTargetElement(targetQuery, snapshot)?.bounds?.takeIf { it.isValid }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
    }

    private suspend fun analyzeCurrentScreenSuspend(instruction: String): Pair<Boolean, String> {
        val currentSettings = settings.value
        if (!currentSettings.screenVisionEnabled) {
            val note = "Screen Understanding is disabled in Settings -> Screen Vision & Device Lock."
            _visionError.value = note
            return false to note
        }
        val service = ScreenCaptureSessionHolder.activeService
        val accessibilityContext = accessibilityController.extractScreenContext()?.takeUnless { it.isEmpty }
        if (service == null || !ScreenCaptureSessionHolder.isProjectionActive.value || !currentSettings.allowAiScreenshotProcessing) {
            if (accessibilityContext != null) {
                screenFusionEngine.fuse(accessibilityContext = accessibilityContext)
                val summary = accessibilityContext.toPromptSummary()
                _latestVisionResult.value = ScreenAnalysisResult(
                    appName = accessibilityContext.applicationName.ifBlank { accessibilityContext.packageName },
                    summary = "Accessibility Screen Context (Layer A): ${accessibilityContext.visibleText.take(6).joinToString(" • ")}",
                    visibleElements = accessibilityContext.interactiveElements.take(8).map { it.displayLabel },
                    suggestedAction = if (!currentSettings.allowAiScreenshotProcessing) {
                        "AI screenshot upload is disabled in Privacy settings (Accessibility-only mode)."
                    } else {
                        "Enable Screen Vision (MediaProjection) for visual/image analysis."
                    }
                )
                return true to summary
            }
            val note = if (!currentSettings.allowAiScreenshotProcessing) {
                "AI screenshot processing is disabled in Settings and Accessibility context is unavailable."
            } else {
                ScreenCaptureSessionHolder.lastTerminationReason.value
                    ?: "Screen capture permission is not active. Tap Screen Vision to grant Android MediaProjection consent first."
            }
            _visionError.value = note
            return false to note
        }
        _isVisionAnalyzing.value = true
        _visionError.value = null
        setAssistantState(AssistantState.SCREEN_VISION)
        var capturedBitmap: Bitmap? = null
        return try {
            val captureStart = System.currentTimeMillis()
            capturedBitmap = service.captureSingleFrame()
            val captureMs = (System.currentTimeMillis() - captureStart).coerceAtLeast(1L)
            if (capturedBitmap == null) {
                val msg = "Unable to capture screen frame. Screen sharing may be paused or ended."
                _visionError.value = msg
                setAssistantState(AssistantState.ERROR)
                return false to msg
            }
            if (ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(capturedBitmap)) {
                screenFusionEngine.fuse(
                    accessibilityContext = accessibilityContext,
                    isProtectedWindow = true
                )
                val msg = "Protected or secure screen detected. Humera respects Android FLAG_SECURE and will not capture protected content."
                _visionError.value = msg
                setAssistantState(AssistantState.IDLE)
                return false to msg
            }
            val frameHash = ScreenContextFusionEngine.computeFramePerceptualHash(capturedBitmap)
            val hierarchy = accessibilityContext?.toPromptSummary() ?: accessibilityController.inspectCurrentScreen()
            val visionStart = System.currentTimeMillis()
            val result = aiEngine.analyzeImage(
                bitmap = capturedBitmap,
                instruction = instruction,
                settings = currentSettings,
                accessibilityHierarchyContext = hierarchy
            )
            val visionMs = (System.currentTimeMillis() - visionStart).coerceAtLeast(1L)
            val dm = appContext.resources.displayMetrics
            screenFusionEngine.fuse(
                accessibilityContext = accessibilityContext,
                visualAnalysis = result,
                rawVisualElements = result.visualElements,
                screenWidthPx = dm.widthPixels,
                screenHeightPx = dm.heightPixels,
                frameHash = frameHash
            )
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.LATENCY_METRIC,
                "Screen Vision analyzed (capture=${captureMs}ms, vision=${visionMs}ms)",
                metadata = mapOf("captureMs" to captureMs.toString(), "visionMs" to visionMs.toString())
            )
            _latestVisionResult.value = result
            conversationDao.insertMessage(
                ConversationMessageEntity(
                    role = "assistant",
                    content = "[Screen Vision — ${result.appName}]\n${result.summary}\n${result.suggestedAction}",
                    languageTag = "EN",
                    taskSummary = "Screen Vision • ${captureMs + visionMs}ms"
                )
            )
            setAssistantState(AssistantState.IDLE)
            speakIfAllowed(result.summary, "en-IN")
            true to result.summary
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Screen analysis failed", e)
            val msg = e.localizedMessage ?: "Screen analysis failed."
            _visionError.value = msg
            setAssistantState(AssistantState.ERROR)
            false to msg
        } finally {
            if (capturedBitmap != null && !capturedBitmap.isRecycled) {
                capturedBitmap.recycle()
            }
            _isVisionAnalyzing.value = false
        }
    }

    fun analyzeCameraBitmap(bitmap: Bitmap, question: String) {
        runtimeScope.launch {
            _isVisionAnalyzing.value = true
            _visionError.value = null
            setAssistantState(AssistantState.THINKING)
            try {
                val result = aiEngine.analyzeImage(
                    bitmap = bitmap,
                    instruction = question,
                    settings = settings.value
                )
                _latestVisionResult.value = result
                conversationDao.insertMessage(
                    ConversationMessageEntity(
                        role = "assistant",
                        content = "[Camera AI]\n${result.summary}",
                        languageTag = "EN"
                    )
                )
                setAssistantState(AssistantState.IDLE)
                speakIfAllowed(result.summary, "en-IN")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Camera AI analysis failed", e)
                _visionError.value = e.localizedMessage ?: "Visual analysis failed."
                setAssistantState(AssistantState.ERROR)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
                _isVisionAnalyzing.value = false
            }
        }
    }

    // ==================== FOREGROUND SERVICE, BUBBLE & SCREEN CAPTURE ====================

    fun setVoiceActivationEnabled(enabled: Boolean) {
        if (enabled && !permissionTracker.hasMicrophonePermission()) {
            _errorBanner.value = "Grant Microphone permission first to enable offline foreground wake-word standby."
            return
        }
        updateSettings { it.copy(voiceActivationEnabled = enabled, backgroundAssistantEnabled = enabled || it.floatingBubbleEnabled) }
        if (enabled) {
            startOrUpdateForegroundService()
            _statusBanner.value = if (enrolledWakeTemplateCount.value > 0) {
                "Offline DSP wake-word active for \"${settings.value.wakePhrase}\" while foreground service runs."
            } else {
                "Foreground service started. Enroll 1+ voice sample in Wake-Word Calibration for offline detection."
            }
        } else {
            if (!settings.value.floatingBubbleEnabled) {
                stopForegroundAssistantService()
            }
            _statusBanner.value = "Offline wake-word standby disabled."
        }
    }

    fun startOrUpdateForegroundService() {
        val serviceIntent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(serviceIntent)
        } else {
            appContext.startService(serviceIntent)
        }
    }

    fun stopForegroundAssistantService() {
        val serviceIntent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_STOP
        }
        try {
            appContext.startService(serviceIntent)
        } catch (_: Exception) {
        }
    }

    fun startScreenCaptureService(resultCode: Int, data: Intent, singleAppMode: Boolean = false) {
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            putExtra(ScreenCaptureService.EXTRA_SINGLE_APP_MODE, singleAppMode)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent)
        } else {
            appContext.startService(intent)
        }
        updateSettings { it.copy(screenSharingEnabled = true) }
        _statusBanner.value = "Persistent Screen Vision active. Tap Inspect Screen anytime."
        refreshPermissionsAndTelemetry()
    }

    fun pauseScreenCaptureService() {
        if (!ScreenCaptureSessionHolder.isProjectionActive.value) return
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_PAUSE
        }
        appContext.startService(intent)
        _statusBanner.value = "Screen Vision paused."
    }

    fun resumeScreenCaptureService() {
        if (!ScreenCaptureSessionHolder.isProjectionActive.value) return
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_RESUME
        }
        appContext.startService(intent)
        _statusBanner.value = "Screen Vision resumed."
    }

    fun setLiveScreenVisionEnabled(enabled: Boolean) {
        updateSettings { it.copy(liveScreenVisionEnabled = enabled) }
        if (ScreenCaptureSessionHolder.isProjectionActive.value) {
            val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_SET_LIVE_MODE
                putExtra(ScreenCaptureService.EXTRA_LIVE_ENABLED, enabled)
            }
            appContext.startService(intent)
        }
    }

    fun stopScreenCaptureService() {
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        appContext.startService(intent)
        updateSettings { it.copy(screenSharingEnabled = false, liveScreenVisionEnabled = false) }
        _statusBanner.value = "Screen sharing stopped."
        refreshPermissionsAndTelemetry()
    }

    fun setFloatingBubbleEnabled(enabled: Boolean) {
        if (enabled && !permissionTracker.hasOverlayPermission()) {
            _errorBanner.value = "Allow 'Display over other apps' permission first to show the floating Humera orb."
            deviceControl.openOverlayPermissionSettings()
            return
        }
        updateSettings {
            it.copy(
                floatingBubbleEnabled = enabled,
                backgroundAssistantEnabled = enabled || it.voiceActivationEnabled
            )
        }
        if (enabled) {
            startOrUpdateForegroundService()
            _statusBanner.value = "Floating Humera orb active."
        } else {
            val hideIntent = Intent(appContext, HumeraForegroundService::class.java).apply {
                action = HumeraForegroundService.ACTION_HIDE_BUBBLE
            }
            if (HumeraServiceBus.isForegroundRunning.value) {
                appContext.startService(hideIntent)
            }
            _statusBanner.value = "Floating Humera orb hidden."
        }
    }

    // ==================== SETTINGS, MEMORY, RETENTION, EXPORT & WIPE ====================

    fun updateSettings(transform: (HumeraSettings) -> HumeraSettings) {
        runtimeScope.launch {
            preferencesRepo.updateSettings(transform)
        }
    }

    fun markOnboardingCompleted() {
        updateSettings { it.copy(onboardingCompleted = true) }
    }

    fun setDataRetentionDays(days: Int) {
        updateSettings { it.copy(dataRetentionDays = days) }
        runtimeScope.launch(Dispatchers.IO) {
            applyDataRetentionInternal(days)
        }
    }

    private suspend fun applyDataRetentionInternal(days: Int) {
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 24L * 60L * 60L * 1000L
        conversationDao.deleteOlderThan(cutoff)
        automationLogDao.deleteOlderThan(cutoff)
    }

    fun exportSafeLocalData() {
        runtimeScope.launch {
            _exportedDataJson.value = withContext(Dispatchers.IO) {
                LocalDataPortabilityManager.exportSafeJson(conversationDao, memoryDao)
            }
        }
    }

    fun dismissExportedJson() {
        _exportedDataJson.value = null
    }

    fun exportRedactedDiagnostics() {
        _exportedDiagnosticsJson.value = HumeraDiagnosticsLogger.exportRedactedJson()
    }

    fun dismissExportedDiagnostics() {
        _exportedDiagnosticsJson.value = null
    }

    fun clearDiagnosticLogs() {
        HumeraDiagnosticsLogger.clear()
    }

    fun clearAllLocalData() {
        interruptAllActivity("Clearing all local data...")
        stopForegroundAssistantService()
        runtimeScope.launch(Dispatchers.IO) {
            conversationDao.clearAll()
            memoryDao.clearAll()
            automationLogDao.clearLogs()
            apiKeyDao.clearAll()
            tokenUsageDao.clearAll()
            aiEngine.modelRegistry.clearAllCache()
            aiEngine.healthManager.resetAllHealth()
            offlineWakeDetector.clearEnrolledTemplates()
            preferencesRepo.clearAllPreferences()
            _statusBanner.value = "All local data, keys, voice templates, and settings have been wiped."
            _keyValidationBanner.value = null
            _modelTestBanner.value = null
            _wakeEnrollmentBanner.value = null
            _voiceStudioBanner.value = null
        }
    }

    fun addOrUpdateMemory(category: String, keyLabel: String, valueText: String): Boolean {
        val cleanKey = keyLabel.trim()
        val cleanVal = valueText.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return false
        if (SensitiveDataGuard.containsSensitiveSecret("$cleanKey $cleanVal")) {
            _errorBanner.value = "Humera blocks saving passwords, PINs, OTPs, API keys, or banking secrets to memory."
            return false
        }
        runtimeScope.launch {
            memoryDao.upsertMemory(
                MemoryItemEntity(
                    category = category,
                    keyLabel = cleanKey,
                    valueText = cleanVal
                )
            )
        }
        return true
    }

    fun deleteMemory(id: Long) {
        runtimeScope.launch { memoryDao.deleteMemoryById(id) }
    }

    fun clearAllConversations() {
        runtimeScope.launch {
            conversationDao.clearAll()
            _statusBanner.value = "Conversation history cleared."
        }
    }

    fun clearAutomationLogs() {
        runtimeScope.launch { automationLogDao.clearLogs() }
    }

    fun toggleFavoriteApp(packageName: String) {
        runtimeScope.launch { preferencesRepo.toggleFavoriteApp(packageName) }
    }

    fun setAppVoiceAlias(alias: String, packageName: String) {
        runtimeScope.launch { preferencesRepo.setAppAlias(alias, packageName) }
    }
}
