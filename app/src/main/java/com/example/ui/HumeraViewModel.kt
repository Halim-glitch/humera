package com.example.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.accessibility.controller.AccessibilityController
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.ai.gemini.HumeraAiEngine
import com.example.ai.gemini.MalformedAiPlanException
import com.example.automation.orchestrator.TaskOrchestrator
import com.example.core.database.AutomationLogEntity
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.HumeraDatabase
import com.example.core.database.MemoryItemEntity
import com.example.core.database.SensitiveDataGuard
import com.example.core.permissions.PermissionStatusTracker
import com.example.data.local.HumeraPreferencesRepository
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.ActiveNotificationItem
import com.example.domain.models.AssistantState
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.HumeraSettings
import com.example.domain.models.InstalledAppInfo
import com.example.domain.models.PermissionStatusItem
import com.example.domain.models.ScreenAnalysisResult
import com.example.domain.models.TaskExecutionState
import com.example.screen.capture.ScreenCaptureService
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.service.HumeraForegroundService
import com.example.service.HumeraNotificationListenerService
import com.example.service.HumeraServiceBus
import com.example.voice.audio.HumeraSpeechEngine
import com.example.voice.audio.HumeraTtsEngine
import com.example.voice.audio.VoiceControlCommand
import com.example.voice.audio.WakeWordEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "HumeraViewModel"

class HumeraViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val database = HumeraDatabase.getInstance(appContext)
    private val conversationDao = database.conversationDao()
    private val memoryDao = database.memoryDao()
    private val automationLogDao = database.automationLogDao()

    val preferencesRepo = HumeraPreferencesRepository(appContext)
    val deviceControl = DeviceControlManager(appContext)
    val appManager = InstalledAppManager(appContext)
    val accessibilityController = AccessibilityController(appContext)
    val permissionTracker = PermissionStatusTracker(appContext)

    private val aiEngine = HumeraAiEngine()
    private val wakeWordEngine = WakeWordEngine()
    private val speechEngine = HumeraSpeechEngine(appContext)
    private val ttsEngine = HumeraTtsEngine(appContext)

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

    val settings: StateFlow<HumeraSettings> = preferencesRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HumeraSettings())

    val messages: StateFlow<List<ConversationMessageEntity>> = conversationDao.observeMessages()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryItemEntity>> = memoryDao.observeMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val automationLogs: StateFlow<List<AutomationLogEntity>> = automationLogDao.observeLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val appAliases: StateFlow<Map<String, String>> = preferencesRepo.appAliasesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val telemetry: StateFlow<DeviceTelemetry> = deviceControl.telemetry
    val audioLevel: StateFlow<Float> = speechEngine.audioLevel
    val partialTranscript: StateFlow<String> = speechEngine.partialText
    val isListening: StateFlow<Boolean> = speechEngine.isListening
    val isSpeaking: StateFlow<Boolean> = ttsEngine.isSpeaking
    val activeNotifications: StateFlow<List<ActiveNotificationItem>> = HumeraNotificationListenerService.notifications
    val isAccessibilityConnected: StateFlow<Boolean> = HumeraAccessibilityService.isServiceConnected
    val isScreenProjectionActive: StateFlow<Boolean> = ScreenCaptureSessionHolder.isProjectionActive
    val isForegroundServiceRunning: StateFlow<Boolean> = HumeraServiceBus.isForegroundRunning
    val isWakeStandbyActive: StateFlow<Boolean> = HumeraServiceBus.isWakeStandbyActive

    val taskOrchestrator = TaskOrchestrator(
        deviceControl = deviceControl,
        appManager = appManager,
        accessibilityController = accessibilityController,
        automationLogDao = automationLogDao,
        onOpenCameraRequested = { _showCameraOverlay.value = true },
        onAnalyzeScreenRequested = { instruction -> analyzeCurrentScreenSuspend(instruction) }
    )

    val taskExecutionState: StateFlow<TaskExecutionState> = taskOrchestrator.executionState

    private var activeAiJob: Job? = null

    init {
        refreshPermissionsAndTelemetry()

        viewModelScope.launch {
            combine(preferencesRepo.favoritePackagesFlow, preferencesRepo.appAliasesFlow) { favs, aliases ->
                favs to aliases
            }.collect { (favs, aliases) ->
                _installedApps.value = appManager.loadLaunchableApps(favs, aliases)
            }
        }

        viewModelScope.launch {
            ttsEngine.isSpeaking.collect { speaking ->
                if (speaking) {
                    setAssistantState(AssistantState.SPEAKING)
                } else if (_assistantState.value == AssistantState.SPEAKING) {
                    setAssistantState(AssistantState.IDLE)
                }
            }
        }
    }

    private fun setAssistantState(state: AssistantState) {
        _assistantState.value = state
        HumeraServiceBus.publishState(state)
    }

    fun refreshPermissionsAndTelemetry() {
        deviceControl.refreshTelemetry()
        _permissionStatuses.value = permissionTracker.collectAllStatuses()
    }

    fun clearError() {
        _errorBanner.value = null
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

    /** Interrupts active TTS, active AI streaming, or active listening cleanly (Barge-In). */
    fun interruptAllActivity(reason: String = "Stopped.") {
        ttsEngine.interruptImmediately()
        speechEngine.stopListening()
        activeAiJob?.cancel()
        activeAiJob = null
        taskOrchestrator.cancelExecution()
        _streamingResponse.value = ""
        _statusBanner.value = reason
        setAssistantState(AssistantState.IDLE)
    }

    /** Tap-to-talk or barge-in trigger from the Holographic Core or Mic button. */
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
            speechEngine.stopListening()
            setAssistantState(AssistantState.IDLE)
            _statusBanner.value = "Listening stopped."
            return
        }

        // Barge-in: immediately interrupt Humera if currently speaking or generating
        if (ttsEngine.isSpeaking.value || activeAiJob?.isActive == true) {
            ttsEngine.interruptImmediately()
            activeAiJob?.cancel()
            activeAiJob = null
            _streamingResponse.value = ""
        }

        _errorBanner.value = null
        setAssistantState(AssistantState.LISTENING)
        _statusBanner.value = "Listening... speak naturally or say \"${settings.value.wakePhrase}\""

        speechEngine.startCommandListening(
            languageSetting = settings.value.assistantLanguage,
            onPartial = { partial ->
                _statusBanner.value = partial
                // Instant voice barge-in control phrases
                when (wakeWordEngine.detectControlCommand(partial)) {
                    VoiceControlCommand.STOP_LISTENING -> {
                        speechEngine.stopListening()
                        setAssistantState(AssistantState.IDLE)
                        _statusBanner.value = "Stopped listening."
                    }
                    VoiceControlCommand.BE_QUIET -> {
                        ttsEngine.interruptImmediately()
                        _statusBanner.value = "Speech silenced."
                    }
                    VoiceControlCommand.CANCEL_EVERYTHING -> {
                        interruptAllActivity("Cancelled all active tasks.")
                    }
                    VoiceControlCommand.SLEEP_MODE -> {
                        speechEngine.stopListening()
                        ttsEngine.interruptImmediately()
                        setAssistantState(AssistantState.PAUSED)
                        _statusBanner.value = "Humera entered sleep mode."
                    }
                    else -> Unit
                }
            },
            onFinalResult = { transcript ->
                handleVoiceTranscript(transcript)
            },
            onError = { err ->
                _statusBanner.value = err
                if (_assistantState.value == AssistantState.LISTENING) {
                    setAssistantState(AssistantState.IDLE)
                }
            }
        )
    }

    private fun handleVoiceTranscript(rawTranscript: String) {
        val control = wakeWordEngine.detectControlCommand(rawTranscript)
        when (control) {
            VoiceControlCommand.STOP_LISTENING -> {
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Stopped listening."
                return
            }
            VoiceControlCommand.BE_QUIET -> {
                ttsEngine.interruptImmediately()
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Audio muted."
                return
            }
            VoiceControlCommand.CANCEL_EVERYTHING -> {
                interruptAllActivity("All pending tasks cancelled.")
                return
            }
            VoiceControlCommand.SLEEP_MODE -> {
                ttsEngine.interruptImmediately()
                setAssistantState(AssistantState.PAUSED)
                _statusBanner.value = "Humera is sleeping. Tap the core to resume."
                return
            }
            VoiceControlCommand.WAKE_UP -> {
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Humera is awake and ready."
                speakIfAllowed("I'm awake and ready to assist.", "EN")
                return
            }
            null -> Unit
        }

        val cleaned = wakeWordEngine.stripWakePhrase(rawTranscript, settings.value.wakePhrase)
            .ifBlank { rawTranscript }
        submitUserCommand(cleaned, speakReply = true)
    }

    /** Main entry point for both voice and text prompts (intelligently plans tasks OR streams conversation). */
    fun submitUserCommand(
        rawInput: String,
        speakReply: Boolean = true,
        forceAutomationPlanner: Boolean = false
    ) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        // Interrupt any active speech/stream when a new command arrives
        ttsEngine.interruptImmediately()
        activeAiJob?.cancel()
        _errorBanner.value = null
        _streamingResponse.value = ""

        val currentSettings = settings.value
        val online = deviceControl.refreshTelemetry().isOnline

        activeAiJob = viewModelScope.launch {
            conversationDao.insertMessage(
                ConversationMessageEntity(role = "user", content = input)
            )

            if (currentSettings.localOnlyMode || !online) {
                handleOfflineOrLocalCommand(input, speakReply, isLocalOnly = currentSettings.localOnlyMode)
                return@launch
            }

            setAssistantState(AssistantState.THINKING)
            _statusBanner.value = "Analyzing intent & planning..."

            try {
                val likelyAction = forceAutomationPlanner || looksLikeDeviceOrMultiAction(input)
                if (likelyAction) {
                    val parsed = aiEngine.planCommand(
                        userPrompt = input,
                        settings = currentSettings,
                        knownAppAliases = appAliases.value
                    )
                    if (parsed.taskPlan.actions.isNotEmpty()) {
                        val replyText = parsed.assistantReply.ifBlank {
                            "Detected ${parsed.taskPlan.actions.size} task(s). Executing now."
                        }
                        conversationDao.insertMessage(
                            ConversationMessageEntity(
                                role = "assistant",
                                content = replyText,
                                languageTag = parsed.detectedLanguage,
                                taskSummary = "${parsed.taskPlan.actions.size} actions planned"
                            )
                        )
                        setAssistantState(AssistantState.EXECUTING)
                        _statusBanner.value = "${parsed.taskPlan.actions.size} tasks detected — executing..."
                        if (speakReply) speakIfAllowed(replyText, parsed.detectedLanguage)

                        taskOrchestrator.executePlan(
                            scope = viewModelScope,
                            plan = parsed.taskPlan,
                            prompt = input,
                            settings = currentSettings,
                            installedApps = _installedApps.value,
                            aliases = appAliases.value,
                            onFinished = { summary ->
                                _statusBanner.value = summary
                                if (!ttsEngine.isSpeaking.value) {
                                    setAssistantState(AssistantState.IDLE)
                                }
                            }
                        )
                        return@launch
                    } else if (parsed.assistantReply.isNotBlank()) {
                        conversationDao.insertMessage(
                            ConversationMessageEntity(
                                role = "assistant",
                                content = parsed.assistantReply,
                                languageTag = parsed.detectedLanguage
                            )
                        )
                        _statusBanner.value = "Response ready."
                        setAssistantState(AssistantState.IDLE)
                        if (speakReply) speakIfAllowed(parsed.assistantReply, parsed.detectedLanguage)
                        return@launch
                    }
                }

                // Pure streaming conversation with Gemini + Room memory
                val history = conversationDao.getRecentMessages(16).reversed()
                val memoryItems = memoryDao.getAllMemories()
                val reply = aiEngine.streamConversation(
                    userMessage = input,
                    historyEntities = history,
                    settings = currentSettings,
                    memories = memoryItems,
                    onPartialResponse = { partial ->
                        _streamingResponse.value = partial
                        _statusBanner.value = "Streaming response..."
                    }
                )
                _streamingResponse.value = ""
                if (reply.isNotBlank()) {
                    val langTag = detectSimpleLanguageTag(reply)
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = reply,
                            languageTag = langTag
                        )
                    )
                    _statusBanner.value = "Ready."
                    setAssistantState(AssistantState.IDLE)
                    if (speakReply) speakIfAllowed(reply, langTag)
                } else {
                    _errorBanner.value = "Gemini returned an empty response."
                    setAssistantState(AssistantState.ERROR)
                }
            } catch (e: MalformedAiPlanException) {
                Log.e(TAG, "Malformed AI plan", e)
                _streamingResponse.value = ""
                _errorBanner.value = e.message ?: "AI returned an invalid command plan. Please rephrase."
                _statusBanner.value = "Invalid task plan rejected."
                setAssistantState(AssistantState.ERROR)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI request timed out", e)
                _streamingResponse.value = ""
                _errorBanner.value = "Request timed out after failover. Please check your connection and try again."
                _statusBanner.value = "Request timed out."
                setAssistantState(AssistantState.ERROR)
            } catch (e: CancellationException) {
                _streamingResponse.value = ""
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI request failed", e)
                _streamingResponse.value = ""
                val msg = e.localizedMessage ?: "Gemini AI request failed."
                _errorBanner.value = msg
                _statusBanner.value = "Attention needed."
                setAssistantState(AssistantState.ERROR)
            }
        }
    }

    private suspend fun handleOfflineOrLocalCommand(
        input: String,
        speakReply: Boolean,
        isLocalOnly: Boolean
    ) {
        val lower = input.lowercase()
        val response = when {
            lower.contains("battery") -> {
                val t = deviceControl.refreshTelemetry()
                "Battery is at ${t.batteryLevel}% (${if (t.isCharging) "charging" else "on battery"})."
            }
            lower.contains("storage") -> {
                val t = deviceControl.refreshTelemetry()
                String.format("Available storage: %.1f GB free of %.1f GB.", t.availableStorageGb, t.totalStorageGb)
            }
            lower.contains("flashlight") || lower.contains("torch") -> {
                val state = when {
                    lower.contains("on") -> true
                    lower.contains("off") -> false
                    else -> null
                }
                deviceControl.toggleFlashlight(state)
            }
            lower.contains("wifi") || lower.contains("wi-fi") -> {
                deviceControl.openWifiSettings()
                "Opened Android Wi-Fi settings."
            }
            lower.contains("bluetooth") -> {
                deviceControl.openBluetoothSettings()
                "Opened Bluetooth settings."
            }
            lower.contains("camera") -> {
                openCameraVision()
                "Opened Camera interface."
            }
            lower.startsWith("open ") -> {
                val target = input.removePrefix("open ").removePrefix("Open ").trim()
                val match = appManager.findPackageByNameOrAlias(target, _installedApps.value, appAliases.value)
                if (match != null && appManager.launchApp(match.packageName)) {
                    "Launched ${match.appName}."
                } else {
                    "App \"$target\" was not found on this device."
                }
            }
            else -> if (isLocalOnly) {
                "Local-Only Privacy Mode is active. Basic device commands work offline; disable Local-Only Mode in Settings for Gemini cloud intelligence."
            } else {
                "You appear to be offline. Local device controls (battery, flashlight, app launch, settings) still work."
            }
        }

        conversationDao.insertMessage(
            ConversationMessageEntity(role = "assistant", content = response, languageTag = "EN")
        )
        _statusBanner.value = response
        setAssistantState(AssistantState.IDLE)
        if (speakReply) speakIfAllowed(response, "EN")
    }

    private fun looksLikeDeviceOrMultiAction(input: String): Boolean {
        val lower = input.lowercase()
        val actionKeywords = listOf(
            "open ", "kholo", "launch ", "search ", "volume", "flashlight", "torch",
            "camera", "scroll", "go back", "go home", "wifi", "wi-fi", "bluetooth",
            "settings", "battery", "storage", "play ", "pause", "next song", "screen",
            "message", "call ", "notifications", "quick settings", "karo", "chalao", "band"
        )
        return actionKeywords.any { lower.contains(it) }
    }

    private fun detectSimpleLanguageTag(text: String): String {
        return when {
            text.any { it in '\u0900'..'\u097F' } -> "HI"
            text.any { it in '\u0980'..'\u09FF' } -> "BN"
            else -> "EN"
        }
    }

    private fun speakIfAllowed(text: String, langTag: String) {
        val s = settings.value
        ttsEngine.speak(
            text = text,
            languageCode = when (s.assistantLanguage) {
                "Hindi" -> "HI"
                "Bengali" -> "BN"
                "English" -> "EN"
                else -> langTag
            },
            speed = s.speakingSpeed,
            volume = s.speakingVolume
        )
    }

    fun reportVisionError(message: String) {
        _visionError.value = message
        setAssistantState(AssistantState.ERROR)
    }

    /** Captures a screen frame via MediaProjection (if authorized) and sends to Gemini Vision. */
    fun triggerScreenAnalysis(instruction: String = "Analyze the currently visible Android screen, list key interactive controls, and summarize what is shown.") {
        viewModelScope.launch {
            val (_, summary) = analyzeCurrentScreenSuspend(instruction)
            _statusBanner.value = summary
        }
    }

    private suspend fun analyzeCurrentScreenSuspend(instruction: String): Pair<Boolean, String> {
        val service = ScreenCaptureSessionHolder.activeService
        if (service == null || !ScreenCaptureSessionHolder.isProjectionActive.value) {
            val note = ScreenCaptureSessionHolder.lastTerminationReason.value
                ?: "Screen capture permission is not active. Tap Screen Vision to grant Android MediaProjection consent first."
            _visionError.value = note
            return false to note
        }
        _isVisionAnalyzing.value = true
        _visionError.value = null
        setAssistantState(AssistantState.THINKING)
        var capturedBitmap: Bitmap? = null
        return try {
            capturedBitmap = service.captureSingleFrame()
            if (capturedBitmap == null) {
                val msg = "Unable to capture screen frame. Please re-enable screen sharing."
                _visionError.value = msg
                setAssistantState(AssistantState.ERROR)
                return false to msg
            }
            if (ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(capturedBitmap)) {
                val msg = "Protected or secure screen detected. Humera respects Android FLAG_SECURE and will not capture protected content."
                _visionError.value = msg
                setAssistantState(AssistantState.IDLE)
                return false to msg
            }
            val hierarchy = accessibilityController.inspectCurrentScreen()
            val result = aiEngine.analyzeImage(capturedBitmap, instruction, hierarchy)
            _latestVisionResult.value = result
            conversationDao.insertMessage(
                ConversationMessageEntity(
                    role = "assistant",
                    content = "[Screen Vision — ${result.appName}]\n${result.summary}\n${result.suggestedAction}",
                    languageTag = "EN"
                )
            )
            setAssistantState(AssistantState.IDLE)
            speakIfAllowed(result.summary, "EN")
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
        viewModelScope.launch {
            _isVisionAnalyzing.value = true
            _visionError.value = null
            setAssistantState(AssistantState.THINKING)
            try {
                val result = aiEngine.analyzeImage(bitmap, question)
                _latestVisionResult.value = result
                conversationDao.insertMessage(
                    ConversationMessageEntity(
                        role = "assistant",
                        content = "[Camera AI]\n${result.summary}",
                        languageTag = "EN"
                    )
                )
                setAssistantState(AssistantState.IDLE)
                speakIfAllowed(result.summary, "EN")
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

    fun setVoiceActivationEnabled(enabled: Boolean) {
        if (enabled && !permissionTracker.hasMicrophonePermission()) {
            _errorBanner.value = "Grant Microphone permission first to enable foreground wake-word standby."
            return
        }
        updateSettings { it.copy(voiceActivationEnabled = enabled) }
        if (enabled) {
            startOrUpdateForegroundService()
            _statusBanner.value = "Wake-word standby active for \"${settings.value.wakePhrase}\" while foreground service runs."
        } else {
            if (!settings.value.floatingBubbleEnabled) {
                stopForegroundAssistantService()
            }
            _statusBanner.value = "Wake-word standby disabled."
        }
    }

    private fun startOrUpdateForegroundService() {
        val serviceIntent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(serviceIntent)
        } else {
            appContext.startService(serviceIntent)
        }
    }

    private fun stopForegroundAssistantService() {
        val serviceIntent = Intent(appContext, HumeraForegroundService::class.java).apply {
            action = HumeraForegroundService.ACTION_STOP
        }
        appContext.startService(serviceIntent)
    }

    fun startScreenCaptureService(resultCode: Int, data: Intent) {
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.startForegroundService(intent)
        } else {
            appContext.startService(intent)
        }
        updateSettings { it.copy(screenSharingEnabled = true) }
        _statusBanner.value = "Screen Vision session active. Tap Inspect Screen anytime."
        refreshPermissionsAndTelemetry()
    }

    fun stopScreenCaptureService() {
        val intent = Intent(appContext, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        appContext.startService(intent)
        updateSettings { it.copy(screenSharingEnabled = false) }
        _statusBanner.value = "Screen sharing paused."
        refreshPermissionsAndTelemetry()
    }

    fun setFloatingBubbleEnabled(enabled: Boolean) {
        if (enabled && !permissionTracker.hasOverlayPermission()) {
            _errorBanner.value = "Allow 'Display over other apps' permission first to show the floating Humera bubble."
            deviceControl.openOverlayPermissionSettings()
            return
        }
        updateSettings { it.copy(floatingBubbleEnabled = enabled) }
        if (enabled) {
            startOrUpdateForegroundService()
            _statusBanner.value = "Floating Humera orb active."
        } else {
            if (!settings.value.voiceActivationEnabled) {
                stopForegroundAssistantService()
            }
            _statusBanner.value = "Floating Humera orb hidden."
        }
    }

    fun updateSettings(transform: (HumeraSettings) -> HumeraSettings) {
        viewModelScope.launch {
            preferencesRepo.updateSettings(transform)
        }
    }

    fun addOrUpdateMemory(category: String, keyLabel: String, valueText: String): Boolean {
        val cleanKey = keyLabel.trim()
        val cleanVal = valueText.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return false
        if (SensitiveDataGuard.containsSensitiveSecret("$cleanKey $cleanVal")) {
            _errorBanner.value = "Humera blocks saving passwords, PINs, OTPs, or banking secrets to memory."
            return false
        }
        viewModelScope.launch {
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
        viewModelScope.launch { memoryDao.deleteMemoryById(id) }
    }

    fun clearAllConversations() {
        viewModelScope.launch {
            conversationDao.clearAll()
            _statusBanner.value = "Conversation history cleared."
        }
    }

    fun clearAutomationLogs() {
        viewModelScope.launch { automationLogDao.clearLogs() }
    }

    fun toggleFavoriteApp(packageName: String) {
        viewModelScope.launch { preferencesRepo.toggleFavoriteApp(packageName) }
    }

    fun setAppVoiceAlias(alias: String, packageName: String) {
        viewModelScope.launch { preferencesRepo.setAppAlias(alias, packageName) }
    }

    override fun onCleared() {
        speechEngine.release()
        ttsEngine.release()
        deviceControl.release()
        super.onCleared()
    }
}
