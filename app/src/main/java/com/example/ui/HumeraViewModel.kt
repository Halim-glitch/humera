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
import com.example.automation.planner.OfflineCommandRouter
import com.example.core.database.ApiKeyEntity
import com.example.core.database.AutomationLogEntity
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.HumeraDatabase
import com.example.core.database.LocalDataPortabilityManager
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
import com.example.voice.wakeword.OfflineWakeWordDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

private const val TAG = "HumeraViewModel"

class HumeraViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val database = HumeraDatabase.getInstance(appContext)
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
    private val aiEngine = HumeraAiEngine(apiKeyManager)
    private val wakeWordEngine = WakeWordEngine()
    private val offlineWakeDetector = OfflineWakeWordDetector(appContext)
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

    private val _validatingKeyId = MutableStateFlow<Long?>(null)
    val validatingKeyId: StateFlow<Long?> = _validatingKeyId.asStateFlow()

    private val _keyValidationBanner = MutableStateFlow<String?>(null)
    val keyValidationBanner: StateFlow<String?> = _keyValidationBanner.asStateFlow()

    private val _isEnrollingWakeWord = MutableStateFlow(false)
    val isEnrollingWakeWord: StateFlow<Boolean> = _isEnrollingWakeWord.asStateFlow()

    private val _wakeEnrollmentBanner = MutableStateFlow<String?>(null)
    val wakeEnrollmentBanner: StateFlow<String?> = _wakeEnrollmentBanner.asStateFlow()

    private val _exportedDataJson = MutableStateFlow<String?>(null)
    val exportedDataJson: StateFlow<String?> = _exportedDataJson.asStateFlow()

    private val _liveFailoverStatus = MutableStateFlow<FailoverStatusUpdate?>(null)
    val liveFailoverStatus: StateFlow<FailoverStatusUpdate?> = _liveFailoverStatus.asStateFlow()

    private val _modelTestBanner = MutableStateFlow<String?>(null)
    val modelTestBanner: StateFlow<String?> = _modelTestBanner.asStateFlow()

    private val _isTestingModel = MutableStateFlow(false)
    val isTestingModel: StateFlow<Boolean> = _isTestingModel.asStateFlow()

    private val _lastFailedPrompt = MutableStateFlow<String?>(null)
    val lastFailedPrompt: StateFlow<String?> = _lastFailedPrompt.asStateFlow()

    val geminiCatalogue: StateFlow<GeminiCatalogueSnapshot> = aiEngine.geminiCatalogue
    val geminiTelemetry: StateFlow<GeminiRuntimeTelemetry> = aiEngine.geminiTelemetry

    val settings: StateFlow<HumeraSettings> = preferencesRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HumeraSettings())

    val messages: StateFlow<List<ConversationMessageEntity>> = conversationDao.observeMessages()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryItemEntity>> = memoryDao.observeMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val automationLogs: StateFlow<List<AutomationLogEntity>> = automationLogDao.observeLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val apiKeys: StateFlow<List<ApiKeyEntity>> = apiKeyManager.allKeysFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalTokensUsed: StateFlow<Long> = tokenUsageDao.observeTotalTokens()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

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
    val wakeStatusMessage: StateFlow<String> = HumeraServiceBus.wakeStatusMessage
    val enrolledWakeTemplateCount: StateFlow<Int> = offlineWakeDetector.enrolledTemplateCount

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
    private var suppressNextContinuousRearm = false
    private var lastWasSpeaking = false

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
                    lastWasSpeaking = true
                    setAssistantState(AssistantState.SPEAKING)
                } else {
                    if (_assistantState.value == AssistantState.SPEAKING) {
                        setAssistantState(AssistantState.IDLE)
                    }
                    // Continuous hands-free conversation mode: re-arm voice listening after TTS completes
                    val shouldRearm = lastWasSpeaking &&
                        !suppressNextContinuousRearm &&
                        settings.value.continuousConversationEnabled &&
                        settings.value.microphoneAllowed &&
                        permissionTracker.hasMicrophonePermission() &&
                        _assistantState.value == AssistantState.IDLE &&
                        !taskExecutionState.value.isRunning
                    lastWasSpeaking = false
                    suppressNextContinuousRearm = false
                    if (shouldRearm) {
                        delay(350L)
                        if (_assistantState.value == AssistantState.IDLE && !isListening.value) {
                            toggleVoiceListening()
                        }
                    }
                }
            }
        }

        // Apply configured data retention window cleanly in background
        viewModelScope.launch(Dispatchers.IO) {
            delay(1500L)
            applyDataRetentionInternal(settings.value.dataRetentionDays)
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

    // ==================== MULTI-KEY VAULT MANAGEMENT ====================

    fun addApiKey(
        provider: AiProviderType,
        label: String,
        rawKey: String,
        customBaseUrl: String = ""
    ) {
        viewModelScope.launch {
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
        viewModelScope.launch(Dispatchers.IO) {
            apiKeyManager.deleteKey(id)
            aiEngine.modelRegistry.invalidateKeyCache(id)
            aiEngine.healthManager.resetKeyHealth(id)
            _keyValidationBanner.value = "API key removed from local vault."
        }
    }

    fun setApiKeyEnabled(id: Long, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            apiKeyManager.setKeyEnabled(id, enabled)
            if (enabled) {
                aiEngine.refreshGeminiModels(forceRefresh = true)
            } else {
                aiEngine.modelRegistry.invalidateKeyCache(id)
            }
        }
    }

    fun resetApiKeyHealth(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            apiKeyManager.resetKeyHealth(id)
            aiEngine.healthManager.resetKeyHealth(id)
            _keyValidationBanner.value = "Key cooldown and quota flag reset."
        }
    }

    fun validateApiKey(id: Long) {
        viewModelScope.launch {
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

    // ==================== GEMINI MODEL DISCOVERY, HEALTH & DIAGNOSTICS ====================

    fun refreshGeminiModels(forceRefresh: Boolean = true) {
        viewModelScope.launch {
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
        viewModelScope.launch {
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

    // ==================== OFFLINE WAKE-WORD VOICE ENROLLMENT ====================

    fun enrollOfflineWakeWordSample() {
        if (!permissionTracker.hasMicrophonePermission()) {
            _wakeEnrollmentBanner.value = "Grant Microphone permission first before enrolling a voice sample."
            return
        }
        if (_isEnrollingWakeWord.value) return
        val phrase = settings.value.wakePhrase
        viewModelScope.launch {
            _isEnrollingWakeWord.value = true
            _wakeEnrollmentBanner.value = "Speak \"$phrase\" clearly now (recording 1.6s offline sample)..."
            ttsEngine.interruptImmediately()
            speechEngine.stopListening()
            val (ok, message) = withContext(Dispatchers.IO) {
                offlineWakeDetector.enrollWakeSample(phrase)
            }
            _isEnrollingWakeWord.value = false
            _wakeEnrollmentBanner.value = message
            if (ok && settings.value.voiceActivationEnabled) {
                // Restart foreground detector so it picks up the newly enrolled template immediately
                startOrUpdateForegroundService()
            }
        }
    }

    fun clearOfflineWakeTemplates() {
        viewModelScope.launch(Dispatchers.IO) {
            offlineWakeDetector.clearEnrolledTemplates()
            _wakeEnrollmentBanner.value = "Cleared all local offline wake-word voice templates."
        }
    }

    // ==================== VOICE & BARGE-IN CONTROLS ====================

    /** Interrupts active TTS, active AI streaming, or active listening cleanly (Barge-In). */
    fun interruptAllActivity(reason: String = "Stopped.") {
        suppressNextContinuousRearm = true
        ttsEngine.interruptImmediately()
        speechEngine.stopListening()
        activeAiJob?.cancel()
        activeAiJob = null
        taskOrchestrator.cancelExecution()
        _streamingResponse.value = ""
        _liveFailoverStatus.value = null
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
            suppressNextContinuousRearm = true
            speechEngine.stopListening()
            setAssistantState(AssistantState.IDLE)
            _statusBanner.value = "Listening stopped."
            return
        }

        // Barge-in: immediately interrupt Humera if currently speaking or generating
        if (ttsEngine.isSpeaking.value || activeAiJob?.isActive == true) {
            suppressNextContinuousRearm = true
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
                when (wakeWordEngine.detectControlCommand(partial)) {
                    VoiceControlCommand.STOP_LISTENING -> {
                        suppressNextContinuousRearm = true
                        speechEngine.stopListening()
                        setAssistantState(AssistantState.IDLE)
                        _statusBanner.value = "Stopped listening."
                    }
                    VoiceControlCommand.BE_QUIET -> {
                        suppressNextContinuousRearm = true
                        ttsEngine.interruptImmediately()
                        _statusBanner.value = "Speech silenced."
                    }
                    VoiceControlCommand.CANCEL_EVERYTHING -> {
                        interruptAllActivity("Cancelled all active tasks.")
                    }
                    VoiceControlCommand.SLEEP_MODE -> {
                        suppressNextContinuousRearm = true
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
                suppressNextContinuousRearm = true
                setAssistantState(AssistantState.IDLE)
                _statusBanner.value = "Stopped listening."
                return
            }
            VoiceControlCommand.BE_QUIET -> {
                suppressNextContinuousRearm = true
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
                suppressNextContinuousRearm = true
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

    // ==================== INTELLIGENT COMMAND & STREAMING ENGINE ====================

    /** Main entry point for both voice and text prompts (offline router, AI task planner, or streaming chat). */
    fun submitUserCommand(
        rawInput: String,
        speakReply: Boolean = true,
        forceAutomationPlanner: Boolean = false
    ) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        suppressNextContinuousRearm = false
        ttsEngine.interruptImmediately()
        activeAiJob?.cancel()
        _errorBanner.value = null
        _lastFailedPrompt.value = null
        _streamingResponse.value = ""
        _liveFailoverStatus.value = null

        val currentSettings = settings.value
        val online = deviceControl.refreshTelemetry().isOnline
        val provider = AiProviderType.fromId(currentSettings.selectedProvider)

        activeAiJob = viewModelScope.launch {
            conversationDao.insertMessage(
                ConversationMessageEntity(role = "user", content = input)
            )

            // Genuine Offline / Local-Only execution without cloud AI
            if (currentSettings.localOnlyMode || !online) {
                handleOfflineOrLocalCommand(input, speakReply, isLocalOnly = currentSettings.localOnlyMode)
                return@launch
            }

            setAssistantState(AssistantState.CONNECTING)
            _statusBanner.value = "Connecting to ${provider.displayName}..."

            try {
                val likelyAction = forceAutomationPlanner || looksLikeDeviceOrMultiAction(input)
                if (likelyAction) {
                    setAssistantState(AssistantState.THINKING)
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
                        _statusBanner.value = "${parsed.taskPlan.actions.size} step(s) executing..."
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
                                languageTag = parsed.detectedLanguage,
                                taskSummary = planModelLabel
                            )
                        )
                        _statusBanner.value = "Successfully answered using: $planModelLabel"
                        setAssistantState(AssistantState.IDLE)
                        if (speakReply) speakIfAllowed(parsed.assistantReply, parsed.detectedLanguage)
                        return@launch
                    }
                }

                // Pure streaming conversation with multi-turn context + Room memory + multi-model failover
                val history = conversationDao.getRecentMessages(16).reversed()
                val memoryItems = memoryDao.getAllMemories()
                setAssistantState(AssistantState.THINKING)
                val completion = aiEngine.streamConversation(
                    userMessage = input,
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
                    val langTag = detectSimpleLanguageTag(completion.text)
                    val actualVersionText = completion.displayModelVersion
                    val metaParts = buildList {
                        add(actualVersionText)
                        if (completion.latencyMs > 0L) add("${completion.latencyMs}ms")
                        if (completion.tokenUsage.totalTokens > 0) add("${completion.tokenUsage.totalTokens} tok")
                    }
                    val tokenSummary = metaParts.joinToString(" • ")
                    conversationDao.insertMessage(
                        ConversationMessageEntity(
                            role = "assistant",
                            content = completion.text,
                            languageTag = langTag,
                            taskSummary = tokenSummary
                        )
                    )
                    _statusBanner.value = "Successfully answered using: $actualVersionText"
                    setAssistantState(AssistantState.IDLE)
                    if (speakReply) speakIfAllowed(completion.text, langTag)
                } else {
                    _lastFailedPrompt.value = input
                    _errorBanner.value = "${provider.displayName} returned an empty response."
                    setAssistantState(AssistantState.ERROR)
                }
            } catch (e: MalformedAiPlanException) {
                Log.e(TAG, "Malformed AI plan", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                _errorBanner.value = e.message ?: "AI returned an invalid command plan. Please rephrase."
                _statusBanner.value = "Invalid task plan rejected."
                setAssistantState(AssistantState.ERROR)
            } catch (e: AiProviderException) {
                Log.e(TAG, "AI provider error (${e.kind})", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                val friendly = when (e.kind) {
                    AiErrorKind.NO_ACTIVE_KEYS -> e.message
                    AiErrorKind.NETWORK_UNAVAILABLE ->
                        "Network unavailable. Try local commands (battery, flashlight, volume, open app) or check connectivity."
                    AiErrorKind.QUOTA_EXCEEDED ->
                        "Quota reached across eligible models/keys. Wait for cooldown or add another API key in Settings -> AI Engine & Vault."
                    AiErrorKind.RATE_LIMITED ->
                        "Rate limit hit across active models/keys. Automatic cooldowns applied."
                    AiErrorKind.MODEL_NOT_FOUND, AiErrorKind.MODEL_UNAVAILABLE ->
                        e.message
                    else -> e.message
                }
                _errorBanner.value = friendly
                _statusBanner.value = "Attention needed (${e.kind.name})."
                setAssistantState(AssistantState.ERROR)
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI request timed out", e)
                _streamingResponse.value = ""
                _lastFailedPrompt.value = input
                _errorBanner.value = "Request timed out. Check your internet connection or refresh Gemini models."
                _statusBanner.value = "Request timed out."
                setAssistantState(AssistantState.ERROR)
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
            }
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

    // ==================== VISION & CAMERA AI ====================

    fun reportVisionError(message: String) {
        _visionError.value = message
        setAssistantState(AssistantState.ERROR)
    }

    /** Captures a screen frame via MediaProjection (if authorized) and sends to active Vision AI provider. */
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
            val result = aiEngine.analyzeImage(
                bitmap = capturedBitmap,
                instruction = instruction,
                settings = settings.value,
                accessibilityHierarchyContext = hierarchy
            )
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

    // ==================== FOREGROUND SERVICE, BUBBLE & SCREEN CAPTURE ====================

    fun setVoiceActivationEnabled(enabled: Boolean) {
        if (enabled && !permissionTracker.hasMicrophonePermission()) {
            _errorBanner.value = "Grant Microphone permission first to enable offline foreground wake-word standby."
            return
        }
        updateSettings { it.copy(voiceActivationEnabled = enabled) }
        if (enabled) {
            startOrUpdateForegroundService()
            _statusBanner.value = if (enrolledWakeTemplateCount.value > 0) {
                "Offline DSP wake-word active for \"${settings.value.wakePhrase}\" while foreground service runs."
            } else {
                "Foreground service started. Enroll 1+ voice sample in Settings -> Voice & Wake Word for offline detection."
            }
        } else {
            if (!settings.value.floatingBubbleEnabled) {
                stopForegroundAssistantService()
            }
            _statusBanner.value = "Offline wake-word standby disabled."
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

    // ==================== SETTINGS, MEMORY, RETENTION, EXPORT & WIPE ====================

    fun updateSettings(transform: (HumeraSettings) -> HumeraSettings) {
        viewModelScope.launch {
            preferencesRepo.updateSettings(transform)
        }
    }

    fun setDataRetentionDays(days: Int) {
        updateSettings { it.copy(dataRetentionDays = days) }
        viewModelScope.launch(Dispatchers.IO) {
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
        viewModelScope.launch {
            _exportedDataJson.value = withContext(Dispatchers.IO) {
                LocalDataPortabilityManager.exportSafeJson(conversationDao, memoryDao)
            }
        }
    }

    fun dismissExportedJson() {
        _exportedDataJson.value = null
    }

    fun clearAllLocalData() {
        interruptAllActivity("Clearing all local data...")
        viewModelScope.launch(Dispatchers.IO) {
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
        offlineWakeDetector.stop()
        deviceControl.release()
        super.onCleared()
    }
}
