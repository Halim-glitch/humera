package com.example.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.HumeraApplication
import com.example.MainActivity
import com.example.R
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.data.local.HumeraPreferencesRepository
import com.example.domain.models.AssistantState
import com.example.domain.models.HumeraSettings
import com.example.domain.models.MicOwner
import com.example.domain.models.VoiceLifecycleState
import com.example.floating.overlay.FloatingBubbleController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "HumeraForegroundSvc"
private const val CHANNEL_ID = "humera_assistant_channel"
private const val NOTIFICATION_ID = 7001

object HumeraServiceBus {
    private val _isForegroundRunning = MutableStateFlow(false)
    val isForegroundRunning: StateFlow<Boolean> = _isForegroundRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _currentState = MutableStateFlow(AssistantState.IDLE)
    val currentState: StateFlow<AssistantState> = _currentState.asStateFlow()

    private val _isWakeStandbyActive = MutableStateFlow(false)
    val isWakeStandbyActive: StateFlow<Boolean> = _isWakeStandbyActive.asStateFlow()

    private val _wakeStatusMessage = MutableStateFlow("Offline wake-word standby off")
    val wakeStatusMessage: StateFlow<String> = _wakeStatusMessage.asStateFlow()

    private val _isBubbleVisible = MutableStateFlow(false)
    val isBubbleVisible: StateFlow<Boolean> = _isBubbleVisible.asStateFlow()

    private val _isMicrophoneActiveInBackground = MutableStateFlow(false)
    val isMicrophoneActiveInBackground: StateFlow<Boolean> = _isMicrophoneActiveInBackground.asStateFlow()

    private val _foregroundServiceTypeLabel = MutableStateFlow("Not running")
    val foregroundServiceTypeLabel: StateFlow<String> = _foregroundServiceTypeLabel.asStateFlow()

    private val _lastWakeEventAtMs = MutableStateFlow<Long?>(null)
    val lastWakeEventAtMs: StateFlow<Long?> = _lastWakeEventAtMs.asStateFlow()

    private val _lastWakeConfidence = MutableStateFlow(0f)
    val lastWakeConfidence: StateFlow<Float> = _lastWakeConfidence.asStateFlow()

    private val _lastBackgroundError = MutableStateFlow<String?>(null)
    val lastBackgroundError: StateFlow<String?> = _lastBackgroundError.asStateFlow()

    private val _liveAudioLevel = MutableStateFlow(0f)
    val liveAudioLevel: StateFlow<Float> = _liveAudioLevel.asStateFlow()

    private val _executionProgress = MutableStateFlow(0f)
    val executionProgress: StateFlow<Float> = _executionProgress.asStateFlow()

    private val _voiceLifecycleState = MutableStateFlow(VoiceLifecycleState.IDLE)
    val voiceLifecycleState: StateFlow<VoiceLifecycleState> = _voiceLifecycleState.asStateFlow()

    private val _micOwner = MutableStateFlow(MicOwner.NONE)
    val micOwner: StateFlow<MicOwner> = _micOwner.asStateFlow()

    fun setRunning(running: Boolean) {
        _isForegroundRunning.value = running
        if (!running) {
            _isPaused.value = false
            _isWakeStandbyActive.value = false
            _isBubbleVisible.value = false
            _isMicrophoneActiveInBackground.value = false
            _foregroundServiceTypeLabel.value = "Not running"
            _voiceLifecycleState.value = VoiceLifecycleState.IDLE
            _micOwner.value = MicOwner.NONE
        }
    }

    fun setPaused(paused: Boolean) {
        _isPaused.value = paused
        _currentState.value = if (paused) AssistantState.PAUSED else AssistantState.IDLE
    }

    fun publishState(state: AssistantState) {
        if (!_isPaused.value || state == AssistantState.PAUSED) {
            _currentState.value = state
        }
    }

    fun publishWakeStatus(active: Boolean, message: String) {
        _isWakeStandbyActive.value = active
        _wakeStatusMessage.value = message
        _isMicrophoneActiveInBackground.value = active
    }

    fun publishBubbleVisible(visible: Boolean) {
        _isBubbleVisible.value = visible
    }

    fun publishForegroundServiceType(label: String) {
        _foregroundServiceTypeLabel.value = label
    }

    fun publishWakeTriggered(confidence: Float, timestampMs: Long = System.currentTimeMillis()) {
        _lastWakeEventAtMs.value = timestampMs
        _lastWakeConfidence.value = confidence
    }

    fun publishBackgroundError(error: String?) {
        _lastBackgroundError.value = error
    }

    fun publishAudioLevel(level: Float) {
        _liveAudioLevel.value = level.coerceIn(0f, 1f)
    }

    fun publishExecutionProgress(progress: Float) {
        _executionProgress.value = progress.coerceIn(0f, 1f)
    }

    fun publishVoiceLifecycle(state: VoiceLifecycleState) {
        if (_voiceLifecycleState.value != state) {
            _voiceLifecycleState.value = state
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.VOICE_LIFECYCLE_TRANSITION,
                "Voice lifecycle -> ${state.name}"
            )
        }
    }

    fun publishMicOwner(owner: MicOwner) {
        _micOwner.value = owner
        _isMicrophoneActiveInBackground.value = owner != MicOwner.NONE
    }
}

/**
 * Always-available Android Foreground Service for HUMERA AI ASSISTANT.
 *
 * Fixes & upgrades:
 * - Resolves the DataStore startup race condition by loading real saved settings via `.first()`
 *   before selecting foreground service type (SPECIAL_USE vs SPECIAL_USE | MICROPHONE) and
 *   syncing offline wake-word standby.
 * - Shares the single Application-level [com.example.runtime.HumeraAssistantRuntime] so background
 *   wake commands execute WITHOUT opening MainActivity and WITHOUT duplicate mic sessions.
 * - Automatically throttles Floating Orb animations in low-power / screen-off states.
 * - Uses custom monochrome HUMERA notification icon with Open / Pause / Resume / Stop actions.
 * - Honestly respects Android platform rules (never claims execution after Force Stop).
 */
class HumeraForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefsRepo: HumeraPreferencesRepository
    private lateinit var bubbleController: FloatingBubbleController
    private var latestSettings: HumeraSettings = HumeraSettings()
    private var settingsLoaded = false
    private var currentFgsIncludesMic = false
    private var startSyncJob: Job? = null

    private val powerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncOrbPowerMode()
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT -> {
                    HumeraApplication.getRuntime(this@HumeraForegroundService).onDeviceUnlockedByUser()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    if (!latestSettings.lockScreenAssistantEnabled && HumeraServiceBus.isWakeStandbyActive.value) {
                        HumeraApplication.getRuntime(this@HumeraForegroundService).offlineWakeDetector.pause()
                        HumeraServiceBus.publishWakeStatus(false, "Paused while locked (enable Lock-Screen Assistant in Settings to listen while locked)")
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (HumeraServiceBus.isForegroundRunning.value && !HumeraServiceBus.isPaused.value) {
                        syncWakeStandby(latestSettings)
                    }
                }
            }
        }
    }
    private var receiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        val runtime = HumeraApplication.getRuntime(this)
        prefsRepo = runtime.preferencesRepo
        createNotificationChannel()

        bubbleController = FloatingBubbleController(
            context = this,
            onSingleTap = { openMainActivity(launchVoice = false) },
            onDoubleTap = {
                // Double-tap Floating Orb triggers direct background voice capture WITHOUT opening UI!
                HumeraApplication.getRuntime(this).triggerBackgroundVoiceCapture(source = "Floating Orb")
            },
            onLongPress = { openMainActivity(openSettings = true) },
            onSwipeDismiss = {
                HumeraServiceBus.publishBubbleVisible(false)
                serviceScope.launch {
                    prefsRepo.updateSettings { it.copy(floatingBubbleEnabled = false) }
                }
            },
            onPositionChanged = { x, y ->
                serviceScope.launch {
                    prefsRepo.saveBubblePosition(x, y)
                }
            }
        )

        registerPowerStateReceiver()
        syncOrbPowerMode()

        // Observe settings reactively
        serviceScope.launch {
            prefsRepo.settingsFlow.collectLatest { settings ->
                latestSettings = settings
                settingsLoaded = true
                if (HumeraServiceBus.isForegroundRunning.value) {
                    applySettingsToRunningService(settings)
                }
            }
        }

        // Keep Floating Orb & ongoing notification synchronized with all live assistant states
        serviceScope.launch {
            HumeraServiceBus.currentState.collectLatest { state ->
                bubbleController.updateState(state)
                if (HumeraServiceBus.isForegroundRunning.value) {
                    updateNotification(state, latestSettings)
                }
            }
        }

        serviceScope.launch {
            HumeraServiceBus.liveAudioLevel.collectLatest { level ->
                bubbleController.updateAudioLevel(level)
            }
        }

        serviceScope.launch {
            HumeraServiceBus.executionProgress.collectLatest { progress ->
                bubbleController.updateExecutionProgress(progress)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_HIDE_BUBBLE -> {
                bubbleController.hide()
                HumeraServiceBus.publishBubbleVisible(false)
                serviceScope.launch {
                    prefsRepo.updateSettings { it.copy(floatingBubbleEnabled = false) }
                }
                if (!latestSettings.voiceActivationEnabled && !latestSettings.backgroundAssistantEnabled) {
                    stopAllAndFinish()
                    return START_NOT_STICKY
                }
                updateNotification(HumeraServiceBus.currentState.value, latestSettings)
                return START_STICKY
            }
            ACTION_PAUSE -> {
                setServicePaused(true)
                return START_STICKY
            }
            ACTION_RESUME -> {
                setServicePaused(false)
                return START_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                setServicePaused(!HumeraServiceBus.isPaused.value)
                return START_STICKY
            }
            ACTION_REARM_WAKE -> {
                if (HumeraServiceBus.isForegroundRunning.value && !HumeraServiceBus.isPaused.value) {
                    syncWakeStandby(latestSettings)
                }
                return START_STICKY
            }
            else -> {
                // Step 1: Enter foreground IMMEDIATELY within Android's 5-second FGS deadline
                val initialMicWanted = latestSettings.voiceActivationEnabled && latestSettings.microphoneAllowed
                if (!startForegroundSafely(
                        notification = buildNotification(HumeraServiceBus.currentState.value, latestSettings),
                        requestMicrophoneType = initialMicWanted
                    )
                ) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                HumeraServiceBus.setRunning(true)
                HumeraServiceBus.setPaused(false)
                HumeraServiceBus.publishBackgroundError(null)

                // Step 2: Fix DataStore startup race — load authoritative saved settings snapshot
                // BEFORE deciding whether to promote FGS to MICROPHONE and starting wake standby!
                startSyncJob?.cancel()
                startSyncJob = serviceScope.launch {
                    val authoritative = if (settingsLoaded) {
                        latestSettings
                    } else {
                        try {
                            prefsRepo.settingsFlow.first()
                        } catch (_: Exception) {
                            latestSettings
                        }
                    }
                    latestSettings = authoritative
                    settingsLoaded = true
                    if (HumeraServiceBus.isForegroundRunning.value) {
                        applySettingsToRunningService(authoritative)
                    }
                }
                return START_STICKY
            }
        }
    }

    private fun applySettingsToRunningService(settings: HumeraSettings) {
        val wantMic = settings.voiceActivationEnabled &&
            settings.microphoneAllowed &&
            !HumeraServiceBus.isPaused.value &&
            hasMicPermission()

        // Promote or demote foreground service type cleanly when authoritative settings arrive
        if (wantMic != currentFgsIncludesMic) {
            startForegroundSafely(
                notification = buildNotification(HumeraServiceBus.currentState.value, settings),
                requestMicrophoneType = wantMic
            )
        } else {
            updateNotification(HumeraServiceBus.currentState.value, settings)
        }

        syncBubble(settings)
        syncWakeStandby(settings)
    }

    private fun setServicePaused(paused: Boolean) {
        HumeraServiceBus.setPaused(paused)
        val runtime = HumeraApplication.getRuntime(this)
        if (paused) {
            runtime.offlineWakeDetector.pause()
            HumeraServiceBus.publishWakeStatus(false, "Background assistant paused")
        } else {
            syncWakeStandby(latestSettings)
        }
        updateNotification(HumeraServiceBus.currentState.value, latestSettings)
    }

    private fun stopAllAndFinish() {
        startSyncJob?.cancel()
        HumeraApplication.getRuntime(this).offlineWakeDetector.stop()
        bubbleController.hide()
        HumeraServiceBus.publishBubbleVisible(false)
        HumeraServiceBus.publishWakeStatus(false, "Offline wake-word standby off")
        HumeraServiceBus.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundSafely(notification: Notification, requestMicrophoneType: Boolean): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val canUseMicFgs = requestMicrophoneType && hasMicPermission()
                val fgsType = if (canUseMicFgs) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                try {
                    startForeground(NOTIFICATION_ID, notification, fgsType)
                    currentFgsIncludesMic = canUseMicFgs
                    HumeraServiceBus.publishForegroundServiceType(
                        if (canUseMicFgs) "SPECIAL_USE + MICROPHONE" else "SPECIAL_USE"
                    )
                } catch (sec: SecurityException) {
                    // Android 14+ may deny MICROPHONE FGS when started from background; degrade honestly to SPECIAL_USE
                    Log.w(TAG, "MICROPHONE FGS denied by Android 14+ policy; falling back to SPECIAL_USE", sec)
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    currentFgsIncludesMic = false
                    HumeraServiceBus.publishForegroundServiceType("SPECIAL_USE (Mic restricted by OS)")
                    HumeraServiceBus.publishBackgroundError(
                        "Android restricted background microphone start; open Humera once to re-arm wake-word."
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
                currentFgsIncludesMic = requestMicrophoneType && hasMicPermission()
                HumeraServiceBus.publishForegroundServiceType(
                    if (currentFgsIncludesMic) "Foreground + Microphone" else "Foreground Assistant"
                )
            }
            true
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            val msg = if (isNotAllowed) {
                "Android blocked foreground service start from background. Open Humera to activate."
            } else {
                "Foreground service failed to start: ${e.localizedMessage ?: "system error"}"
            }
            Log.e(TAG, msg, e)
            HumeraServiceBus.publishBackgroundError(msg)
            HumeraServiceBus.setRunning(false)
            false
        }
    }

    private fun syncBubble(settings: HumeraSettings) {
        if (settings.floatingBubbleEnabled && Settings.canDrawOverlays(this)) {
            val shown = bubbleController.show(
                sizeDp = settings.bubbleSizeDp,
                alpha = settings.bubbleAlpha,
                speed = settings.animationSpeed,
                edgeSnap = settings.edgeSnappingEnabled,
                posX = settings.bubblePosX,
                posY = settings.bubblePosY,
                state = HumeraServiceBus.currentState.value,
                idleAnimationEnabled = settings.idleAnimationEnabled
            )
            HumeraServiceBus.publishBubbleVisible(shown)
        } else {
            bubbleController.hide()
            HumeraServiceBus.publishBubbleVisible(false)
        }
    }

    private fun syncWakeStandby(settings: HumeraSettings) {
        val runtime = HumeraApplication.getRuntime(this)
        val detector = runtime.offlineWakeDetector

        if (!settings.voiceActivationEnabled || !settings.microphoneAllowed) {
            detector.stop()
            HumeraServiceBus.publishWakeStatus(false, "Offline wake-word standby off")
            return
        }
        if (HumeraServiceBus.isPaused.value) {
            detector.pause()
            HumeraServiceBus.publishWakeStatus(false, "Wake standby paused")
            return
        }
        if (!hasMicPermission()) {
            detector.stop()
            val msg = "Microphone permission required for offline wake-word."
            HumeraServiceBus.publishWakeStatus(false, msg)
            HumeraServiceBus.publishBackgroundError(msg)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !currentFgsIncludesMic) {
            detector.stop()
            val msg = "Open Humera once to activate Android 14+ foreground microphone access."
            HumeraServiceBus.publishWakeStatus(false, msg)
            return
        }
        // Do not fight with active foreground/background speech recognition, speaking, or enrollment
        if (runtime.isCapturingCommandNow() || HumeraServiceBus.micOwner.value == MicOwner.SPEECH_RECOGNIZER ||
            HumeraServiceBus.micOwner.value == MicOwner.ENROLLMENT
        ) {
            detector.stop()
            HumeraServiceBus.publishWakeStatus(false, "Command capture active (single mic session)")
            return
        }

        val templates = detector.getTemplatesForPhrase(settings.wakePhrase)
        if (templates.isEmpty()) {
            detector.stop()
            HumeraServiceBus.publishWakeStatus(
                false,
                "Enroll 1+ voice sample for \"${settings.wakePhrase}\" in Wake-Word Calibration."
            )
            return
        }

        HumeraServiceBus.publishMicOwner(MicOwner.WAKE_DETECTOR)
        HumeraServiceBus.publishVoiceLifecycle(VoiceLifecycleState.WAKE_STANDBY)
        detector.startDetection(
            phrase = settings.wakePhrase,
            sensitivity = settings.wakeSensitivity,
            onDetected = { confidence ->
                HumeraServiceBus.publishWakeTriggered(confidence)
                HumeraServiceBus.publishBackgroundError(null)
                // Execute full wake -> confirmed mic release -> listen -> AI -> action -> TTS -> re-arm WITHOUT opening MainActivity!
                runtime.handleBackgroundWakeTriggered(confidence)
            },
            onError = { err ->
                if (HumeraServiceBus.micOwner.value == MicOwner.WAKE_DETECTOR) {
                    HumeraServiceBus.publishMicOwner(MicOwner.NONE)
                }
                HumeraServiceBus.publishWakeStatus(false, err)
                HumeraServiceBus.publishBackgroundError(err)
            }
        )
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.WAKE_STANDBY_RESUMED,
            "Wake standby armed for \"${settings.wakePhrase}\" (${templates.size} sample(s))"
        )
        HumeraServiceBus.publishWakeStatus(
            true,
            "100% offline DSP listening for \"${settings.wakePhrase}\" (${templates.size} sample(s))"
        )
    }

    private fun openMainActivity(launchVoice: Boolean = false, openSettings: Boolean = false) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (launchVoice) putExtra(EXTRA_LAUNCH_VOICE, true)
            if (openSettings) putExtra(EXTRA_OPEN_SETTINGS, true)
        }
        startActivity(intent)
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun registerPowerStateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(powerStateReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(powerStateReceiver, filter)
            }
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register power state receiver", e)
        }
    }

    private fun syncOrbPowerMode() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val lowPower = pm != null && (!pm.isInteractive || pm.isPowerSaveMode)
        bubbleController.setLowPowerMode(lowPower)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Humera Assistant Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status and controls for Background Humera, Wake-Word, and Floating Orb"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(state: AssistantState, settings: HumeraSettings) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(state, settings))
    }

    private fun buildNotification(state: AssistantState, settings: HumeraSettings): Notification {
        val openPending = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val pausePending = PendingIntent.getService(
            this,
            11,
            Intent(this, HumeraForegroundService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopPending = PendingIntent.getService(
            this,
            12,
            Intent(this, HumeraForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusText = when (state) {
            AssistantState.IDLE -> {
                if (HumeraServiceBus.isWakeStandbyActive.value) {
                    "Listening for \"${settings.wakePhrase}\" • Tap to open"
                } else if (HumeraServiceBus.isBubbleVisible.value) {
                    "Floating Orb active • Tap to open"
                } else {
                    "Ready in background • Tap to open"
                }
            }
            AssistantState.WAKE_DETECTED -> "Wake phrase detected — activating mic..."
            AssistantState.CONNECTING -> "Connecting to AI provider..."
            AssistantState.LISTENING -> "Listening to your voice command..."
            AssistantState.THINKING -> "Thinking and planning..."
            AssistantState.SCREEN_VISION -> "Inspecting screen context..."
            AssistantState.EXECUTING -> "Executing verified action..."
            AssistantState.SPEAKING -> "Speaking reply..."
            AssistantState.ERROR -> "Attention needed — tap to inspect"
            AssistantState.PAUSED -> "Paused — tap Resume to reactivate"
        }

        val pauseLabel = if (HumeraServiceBus.isPaused.value) "Resume" else "Pause"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_humera_notification)
            .setContentTitle("HUMERA AI ASSISTANT")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPending)
            .addAction(0, "Open", openPending)
            .addAction(0, pauseLabel, pausePending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Keep foreground service running cleanly if user enabled Background Humera, Orb, or Wake-Word
        if (!latestSettings.backgroundAssistantEnabled &&
            !latestSettings.floatingBubbleEnabled &&
            !latestSettings.voiceActivationEnabled
        ) {
            stopAllAndFinish()
        }
    }

    override fun onDestroy() {
        startSyncJob?.cancel()
        if (receiverRegistered) {
            try {
                unregisterReceiver(powerStateReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        HumeraApplication.getRuntime(this).offlineWakeDetector.stop()
        bubbleController.hide()
        HumeraServiceBus.setRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.example.humera.ACTION_START_FOREGROUND"
        const val ACTION_STOP = "com.example.humera.ACTION_STOP_FOREGROUND"
        const val ACTION_PAUSE = "com.example.humera.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.humera.ACTION_RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.example.humera.ACTION_TOGGLE_PAUSE"
        const val ACTION_HIDE_BUBBLE = "com.example.humera.ACTION_HIDE_BUBBLE"
        const val ACTION_REARM_WAKE = "com.example.humera.ACTION_REARM_WAKE"
        const val EXTRA_LAUNCH_VOICE = "extra_launch_voice"
        const val EXTRA_OPEN_SETTINGS = "extra_open_settings"
        const val EXTRA_WAKE_COMMAND = "extra_wake_command"
        const val EXTRA_REQUEST_UNLOCK = "extra_request_unlock"
    }
}
