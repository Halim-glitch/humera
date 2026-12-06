package com.example

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ai.provider.AiProviderType
import com.example.service.HumeraForegroundService
import com.example.ui.HumeraViewModel
import com.example.ui.automation.AutomationScreen
import com.example.ui.camera.CameraAiScreen
import com.example.ui.conversation.ConversationScreen
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.devicecontrol.DeviceControlScreen
import com.example.ui.onboarding.PermissionOnboardingWizard
import com.example.ui.settings.SettingsScreen
import com.example.ui.theme.AbyssalNavy
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.HoloMint
import com.example.ui.theme.HumeraTheme
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.StarlightWhite

private enum class HumeraTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    HOME("home", "Home", Icons.Filled.Home, Icons.Outlined.Home),
    CHAT("chat", "Chat", Icons.Filled.ChatBubble, Icons.Outlined.ChatBubbleOutline),
    TASKS("tasks", "Tasks", Icons.Filled.AccountTree, Icons.Outlined.AccountTree),
    CONTROL("control", "Control", Icons.Filled.Devices, Icons.Outlined.Devices),
    SETTINGS("settings", "Settings", Icons.Filled.Settings, Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {

    private var launchVoiceRequested by mutableStateOf(false)
    private var openSettingsRequested by mutableStateOf(false)
    private var wakeCommandRequested by mutableStateOf<String?>(null)
    private var requestUnlockRequested by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        consumeLaunchExtras(intent)

        setContent {
            HumeraTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = ObsidianVoid
                ) {
                    HumeraRootApp(
                        launchVoiceSignal = launchVoiceRequested,
                        openSettingsSignal = openSettingsRequested,
                        wakeCommandSignal = wakeCommandRequested,
                        requestUnlockSignal = requestUnlockRequested,
                        onConsumedSignals = {
                            launchVoiceRequested = false
                            openSettingsRequested = false
                            wakeCommandRequested = null
                            requestUnlockRequested = false
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeLaunchExtras(intent)
    }

    private fun consumeLaunchExtras(intent: Intent?) {
        if (intent?.getBooleanExtra(HumeraForegroundService.EXTRA_LAUNCH_VOICE, false) == true) {
            launchVoiceRequested = true
        }
        if (intent?.getBooleanExtra(HumeraForegroundService.EXTRA_OPEN_SETTINGS, false) == true) {
            openSettingsRequested = true
        }
        val wakeCmd = intent?.getStringExtra(HumeraForegroundService.EXTRA_WAKE_COMMAND)
        if (!wakeCmd.isNullOrBlank()) {
            wakeCommandRequested = wakeCmd
        }
        if (intent?.getBooleanExtra(HumeraForegroundService.EXTRA_REQUEST_UNLOCK, false) == true) {
            requestUnlockRequested = true
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HumeraRootApp(
    launchVoiceSignal: Boolean,
    openSettingsSignal: Boolean,
    wakeCommandSignal: String?,
    requestUnlockSignal: Boolean,
    onConsumedSignals: () -> Unit,
    vm: HumeraViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var currentTab by remember { mutableStateOf(HumeraTab.HOME) }
    var showSetupWizardManually by remember { mutableStateOf(false) }

    val assistantState by vm.assistantState.collectAsStateWithLifecycle()
    val audioLevel by vm.audioLevel.collectAsStateWithLifecycle()
    val partialTranscript by vm.partialTranscript.collectAsStateWithLifecycle()
    val streamingResponse by vm.streamingResponse.collectAsStateWithLifecycle()
    val statusBanner by vm.statusBanner.collectAsStateWithLifecycle()
    val errorBanner by vm.errorBanner.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val messages by vm.messages.collectAsStateWithLifecycle()
    val memories by vm.memories.collectAsStateWithLifecycle()
    val automationLogs by vm.automationLogs.collectAsStateWithLifecycle()
    val taskState by vm.taskExecutionState.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    val activeNotifications by vm.activeNotifications.collectAsStateWithLifecycle()
    val permissions by vm.permissionStatuses.collectAsStateWithLifecycle()
    val permissionSummary by vm.permissionSummary.collectAsStateWithLifecycle()
    val isAccessibilityConnected by vm.isAccessibilityConnected.collectAsStateWithLifecycle()
    val isScreenProjectionActive by vm.isScreenProjectionActive.collectAsStateWithLifecycle()
    val isForegroundServiceRunning by vm.isForegroundServiceRunning.collectAsStateWithLifecycle()
    val isServicePaused by vm.isServicePaused.collectAsStateWithLifecycle()
    val isWakeStandbyActive by vm.isWakeStandbyActive.collectAsStateWithLifecycle()
    val wakeStatusMessage by vm.wakeStatusMessage.collectAsStateWithLifecycle()
    val isBubbleVisible by vm.isBubbleVisible.collectAsStateWithLifecycle()
    val isMicrophoneActiveInBackground by vm.isMicrophoneActiveInBackground.collectAsStateWithLifecycle()
    val foregroundServiceTypeLabel by vm.foregroundServiceTypeLabel.collectAsStateWithLifecycle()
    val lastWakeEventAtMs by vm.lastWakeEventAtMs.collectAsStateWithLifecycle()
    val lastWakeConfidence by vm.lastWakeConfidence.collectAsStateWithLifecycle()
    val lastBackgroundError by vm.lastBackgroundError.collectAsStateWithLifecycle()
    val enrolledWakeTemplateCount by vm.enrolledWakeTemplateCount.collectAsStateWithLifecycle()
    val wakeNoiseFloorRms by vm.wakeNoiseFloorRms.collectAsStateWithLifecycle()
    val isEnrollingWakeWord by vm.isEnrollingWakeWord.collectAsStateWithLifecycle()
    val isTestingWakeWord by vm.isTestingWakeWord.collectAsStateWithLifecycle()
    val wakeEnrollmentBanner by vm.wakeEnrollmentBanner.collectAsStateWithLifecycle()
    val apiKeys by vm.apiKeys.collectAsStateWithLifecycle()
    val totalTokensUsed by vm.totalTokensUsed.collectAsStateWithLifecycle()
    val validatingKeyId by vm.validatingKeyId.collectAsStateWithLifecycle()
    val keyValidationBanner by vm.keyValidationBanner.collectAsStateWithLifecycle()
    val exportedDataJson by vm.exportedDataJson.collectAsStateWithLifecycle()
    val exportedDiagnosticsJson by vm.exportedDiagnosticsJson.collectAsStateWithLifecycle()
    val voiceLifecycleState by vm.voiceLifecycleState.collectAsStateWithLifecycle()
    val micOwner by vm.micOwner.collectAsStateWithLifecycle()
    val activeAudioRoute by vm.activeAudioRoute.collectAsStateWithLifecycle()
    val screenVisionStatus by vm.screenVisionStatus.collectAsStateWithLifecycle()
    val diagnosticLogs by vm.diagnosticLogs.collectAsStateWithLifecycle()
    val showCameraOverlay by vm.showCameraOverlay.collectAsStateWithLifecycle()
    val isVisionAnalyzing by vm.isVisionAnalyzing.collectAsStateWithLifecycle()
    val latestVisionResult by vm.latestVisionResult.collectAsStateWithLifecycle()
    val visionError by vm.visionError.collectAsStateWithLifecycle()
    val geminiCatalogue by vm.geminiCatalogue.collectAsStateWithLifecycle()
    val geminiTelemetry by vm.geminiTelemetry.collectAsStateWithLifecycle()
    val liveFailoverStatus by vm.liveFailoverStatus.collectAsStateWithLifecycle()
    val modelTestBanner by vm.modelTestBanner.collectAsStateWithLifecycle()
    val isTestingModel by vm.isTestingModel.collectAsStateWithLifecycle()
    val lastFailedPrompt by vm.lastFailedPrompt.collectAsStateWithLifecycle()
    val voiceRuntimeStatus by vm.voiceRuntimeStatus.collectAsStateWithLifecycle()
    val availableVoices by vm.availableVoices.collectAsStateWithLifecycle()
    val installedTtsEngines by vm.installedTtsEngines.collectAsStateWithLifecycle()
    val isRefreshingCloudVoices by vm.isRefreshingCloudVoices.collectAsStateWithLifecycle()
    val voiceStudioBanner by vm.voiceStudioBanner.collectAsStateWithLifecycle()
    val fusedScreenSnapshot by vm.fusedScreenSnapshot.collectAsStateWithLifecycle()
    val latestScreenContext by vm.latestScreenContext.collectAsStateWithLifecycle()
    val pendingUnlockTask by vm.pendingUnlockTask.collectAsStateWithLifecycle()
    val isDeviceAdminLockActive by vm.isDeviceAdminLockActive.collectAsStateWithLifecycle()
    var showScreenVisionConsentDialog by remember { mutableStateOf(false) }
    var showDeviceAdminExplainDialog by remember { mutableStateOf(false) }

    val nowMs = System.currentTimeMillis()
    val healthyKeyCount = apiKeys.count {
        it.provider.equals(settings.selectedProvider, ignoreCase = true) &&
            it.isEnabled && !it.isQuotaExhausted && it.cooldownUntilMs <= nowMs
    }
    val isImeVisible = WindowInsets.isImeVisible
    val showBottomNav = !(currentTab == HumeraTab.CHAT && isImeVisible)

    val activeModelDisplaySubtitle = remember(settings.selectedProvider, settings.selectedModel, geminiTelemetry) {
        val provider = AiProviderType.fromId(settings.selectedProvider)
        if (provider == AiProviderType.GEMINI && geminiTelemetry.lastSuccessfulModelId.isNotBlank()) {
            "Active: ${geminiTelemetry.lastActualModelVersion}"
        } else {
            "${provider.displayName} • ${settings.selectedModel}"
        }
    }

    // Runtime & System ActivityResult Launchers
    val multiplePermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.refreshPermissionsAndTelemetry()
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        vm.refreshPermissionsAndTelemetry()
        if (granted) vm.toggleVoiceListening()
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        vm.refreshPermissionsAndTelemetry()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        vm.refreshPermissionsAndTelemetry()
    }

    val roleRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        vm.refreshPermissionsAndTelemetry()
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            vm.startScreenCaptureService(result.resultCode, result.data!!)
        }
    }

    val deviceAdminLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        vm.refreshPermissionsAndTelemetry()
    }

    fun requestEssentialRuntimePermissions() {
        val toRequest = buildList {
            if (!vm.permissionTracker.hasMicrophonePermission()) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !vm.permissionTracker.hasNotificationPermission()) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (toRequest.isNotEmpty()) {
            multiplePermissionsLauncher.launch(toRequest.toTypedArray())
        } else {
            vm.refreshPermissionsAndTelemetry()
        }
    }

    fun launchAndroidMediaProjectionConsent() {
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            mpm.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(captureIntent)
    }

    fun requestScreenProjectionOrAnalyze() {
        if (isScreenProjectionActive) {
            vm.triggerScreenAnalysis()
        } else {
            showScreenVisionConsentDialog = true
        }
    }

    fun handlePermissionAction(permId: String) {
        when (permId) {
            "microphone" -> micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            "camera" -> cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            "notifications" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !vm.permissionTracker.hasNotificationPermission()) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    vm.deviceControl.openAppNotificationSettings()
                }
            }
            "notification_listener" -> vm.deviceControl.openNotificationListenerSettings()
            "accessibility" -> vm.deviceControl.openAccessibilitySettings()
            "overlay" -> vm.deviceControl.openOverlayPermissionSettings()
            "screen_capture" -> {
                if (isScreenProjectionActive) vm.stopScreenCaptureService()
                else requestScreenProjectionOrAnalyze()
            }
            "battery" -> vm.deviceControl.openBatteryOptimizationSettings()
            "assistant_role" -> {
                val roleIntent = vm.permissionTracker.createAssistantRoleRequestIntent()
                if (roleIntent != null) {
                    roleRequestLauncher.launch(roleIntent)
                } else {
                    vm.deviceControl.openDefaultAssistantSettings()
                }
            }
        }
    }

    fun triggerMicWithPermissionCheck() {
        if (vm.permissionTracker.hasMicrophonePermission()) {
            vm.toggleVoiceListening()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Re-verify all permissions & telemetry whenever user returns from Android Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshPermissionsAndTelemetry()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(launchVoiceSignal, openSettingsSignal, wakeCommandSignal, requestUnlockSignal) {
        if (requestUnlockSignal) {
            val activity = context as? Activity
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km != null && !km.isKeyguardLocked) {
                vm.onDeviceUnlockedByUser()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity != null && km != null) {
                km.requestDismissKeyguard(
                    activity,
                    object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() {
                            vm.onDeviceUnlockedByUser()
                        }

                        override fun onDismissCancelled() {
                            vm.onDeviceUnlockCancelledOrFailed("Unlock cancelled by user.")
                        }

                        override fun onDismissError() {
                            vm.onDeviceUnlockCancelledOrFailed("Android keyguard could not be dismissed right now.")
                        }
                    }
                )
            } else {
                vm.onDeviceUnlockCancelledOrFailed("Please unlock your device on the Android lock screen.")
            }
            onConsumedSignals()
        } else if (openSettingsSignal) {
            currentTab = HumeraTab.SETTINGS
            onConsumedSignals()
        } else if (!wakeCommandSignal.isNullOrBlank()) {
            currentTab = HumeraTab.HOME
            vm.submitUserCommand(wakeCommandSignal, speakReply = true)
            onConsumedSignals()
        } else if (launchVoiceSignal) {
            currentTab = HumeraTab.HOME
            triggerMicWithPermissionCheck()
            onConsumedSignals()
        }
    }

    val shouldShowWizard = !settings.onboardingCompleted || showSetupWizardManually

    BackHandler(enabled = showSetupWizardManually) {
        showSetupWizardManually = false
    }

    BackHandler(enabled = !shouldShowWizard && currentTab != HumeraTab.HOME && !showCameraOverlay) {
        currentTab = HumeraTab.HOME
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (shouldShowWizard) {
            PermissionOnboardingWizard(
                settings = settings,
                permissions = permissions,
                summary = permissionSummary,
                voiceStatus = voiceRuntimeStatus,
                onRequestEssentialRuntimePermissions = { requestEssentialRuntimePermissions() },
                onPermissionAction = { handlePermissionAction(it) },
                onVerifyAllPermissions = { vm.refreshPermissionsAndTelemetry() },
                onUpdateSettings = { vm.updateSettings(it) },
                onPreviewVoice = { vm.previewSelectedVoice() },
                onStopVoicePreview = { vm.stopVoicePreview() },
                onEnableBackgroundHumera = { vm.enableBackgroundHumera() },
                onFinishBasicChat = {
                    vm.markOnboardingCompleted()
                    showSetupWizardManually = false
                }
            )
            return@Box
        }

        Scaffold(
            containerColor = ObsidianVoid,
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            bottomBar = {
                if (showBottomNav) {
                    NavigationBar(
                        containerColor = AbyssalNavy,
                        tonalElevation = 0.dp,
                        modifier = Modifier.border(1.dp, GlassBorderCyan.copy(alpha = 0.25f))
                    ) {
                        HumeraTab.entries.forEach { tab ->
                            val selected = currentTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { currentTab = tab },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = tab.label
                                    )
                                },
                                label = {
                                    Text(tab.label, style = MaterialTheme.typography.labelSmall)
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = NeonCyan,
                                    selectedTextColor = NeonCyan,
                                    unselectedIconColor = MutedSlate,
                                    unselectedTextColor = MutedSlate,
                                    indicatorColor = NeonCyan.copy(alpha = 0.16f)
                                ),
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
                when (currentTab) {
                    HumeraTab.HOME -> DashboardScreen(
                        assistantState = assistantState,
                        audioLevel = audioLevel,
                        partialTranscript = partialTranscript,
                        streamingResponse = streamingResponse,
                        statusBanner = statusBanner,
                        errorBanner = errorBanner,
                        telemetry = telemetry,
                        settings = settings,
                        hasMicPermission = vm.permissionTracker.hasMicrophonePermission(),
                        isScreenProjectionActive = isScreenProjectionActive,
                        isWakeStandbyActive = isWakeStandbyActive,
                        healthyKeyCount = healthyKeyCount,
                        activeModelLabel = if (geminiTelemetry.lastSuccessfulModelId.isNotBlank() &&
                            settings.selectedProvider.equals(AiProviderType.GEMINI.id, ignoreCase = true)
                        ) {
                            geminiTelemetry.lastActualModelVersion
                        } else {
                            settings.selectedModel
                        },
                        voiceLifecycleState = voiceLifecycleState,
                        micOwner = micOwner,
                        activeAudioRoute = activeAudioRoute,
                        screenVisionStatus = screenVisionStatus,
                        voiceRuntimeStatus = voiceRuntimeStatus,
                        isServicePaused = isServicePaused,
                        recentMessages = messages,
                        taskState = taskState,
                        onTapCore = { triggerMicWithPermissionCheck() },
                        onSubmitText = { vm.submitUserCommand(it, speakReply = true) },
                        onStopAll = { vm.interruptAllActivity() },
                        onDismissError = { vm.clearError() },
                        onScreenVisionClick = { requestScreenProjectionOrAnalyze() },
                        onPauseScreenVision = { vm.pauseScreenCaptureService() },
                        onResumeScreenVision = { vm.resumeScreenCaptureService() },
                        onStopScreenVision = { vm.stopScreenCaptureService() },
                        onToggleLiveScreenVision = { vm.setLiveScreenVisionEnabled(it) },
                        onPauseOrResumeBackground = {
                            if (isServicePaused) vm.resumeBackgroundAssistant()
                            else vm.pauseBackgroundAssistant()
                        },
                        onCameraVisionClick = { vm.openCameraVision() },
                        onOpenTasks = { currentTab = HumeraTab.TASKS },
                        onOpenSettings = { currentTab = HumeraTab.SETTINGS },
                        onOpenConversations = { currentTab = HumeraTab.CHAT }
                    )

                    HumeraTab.CHAT -> ConversationScreen(
                        messages = messages,
                        streamingResponse = streamingResponse,
                        assistantState = assistantState,
                        liveFailoverStatus = liveFailoverStatus,
                        activeModelSubtitle = activeModelDisplaySubtitle,
                        errorBanner = errorBanner,
                        canRetryLastPrompt = !lastFailedPrompt.isNullOrBlank(),
                        isBottomBarVisible = showBottomNav,
                        onSendMessage = { vm.submitUserCommand(it, speakReply = true) },
                        onVoiceInput = { triggerMicWithPermissionCheck() },
                        onStopSpeech = { vm.interruptAllActivity("Stopped.") },
                        onClearHistory = { vm.clearAllConversations() },
                        onRetryLastPrompt = { vm.retryLastFailedPrompt() },
                        onDismissError = { vm.clearError() }
                    )

                    HumeraTab.TASKS -> AutomationScreen(
                        taskState = taskState,
                        automationLogs = automationLogs,
                        isAccessibilityConnected = isAccessibilityConnected,
                        isScreenProjectionActive = isScreenProjectionActive,
                        onRunMultiCommand = { cmd ->
                            vm.submitUserCommand(cmd, speakReply = true, forceAutomationPlanner = true)
                        },
                        onCancelTasks = { vm.taskOrchestrator.cancelExecution() },
                        onOpenAccessibilitySettings = { vm.deviceControl.openAccessibilitySettings() },
                        onRequestScreenVision = { requestScreenProjectionOrAnalyze() },
                        onClearLogs = { vm.clearAutomationLogs() },
                        screenVisionStatus = screenVisionStatus,
                        fusedScreenSnapshot = fusedScreenSnapshot,
                        latestScreenContext = latestScreenContext,
                        pendingUnlockTask = pendingUnlockTask,
                        onEmergencyStop = {
                            vm.cancelPendingUnlockTask()
                            vm.interruptAllActivity("Emergency stop activated. All tasks and voice halted.")
                        },
                        onPauseScreenVision = { vm.pauseScreenCaptureService() },
                        onResumeScreenVision = { vm.resumeScreenCaptureService() },
                        onStopScreenVision = { vm.stopScreenCaptureService() },
                        onCancelPendingUnlockTask = { vm.cancelPendingUnlockTask() }
                    )

                    HumeraTab.CONTROL -> DeviceControlScreen(
                        telemetry = telemetry,
                        installedApps = installedApps,
                        activeNotifications = activeNotifications,
                        isNotificationListenerEnabled = vm.permissionTracker.isNotificationListenerEnabled(),
                        onVolumeChange = { vm.deviceControl.setMediaVolumePercent(it) },
                        onToggleFlashlight = { vm.deviceControl.toggleFlashlight() },
                        onOpenCamera = { vm.openCameraVision() },
                        onMediaKey = { vm.deviceControl.controlMediaPlayback(it) },
                        onOpenWifi = { vm.deviceControl.openWifiSettings() },
                        onOpenBluetooth = { vm.deviceControl.openBluetoothSettings() },
                        onOpenDisplay = { vm.deviceControl.openDisplaySettings() },
                        onOpenSound = { vm.deviceControl.openSoundSettings() },
                        onOpenLocation = { vm.deviceControl.openLocationSettings() },
                        onNavigateHome = { vm.accessibilityController.navigateHome() },
                        onOpenNotificationShade = { vm.accessibilityController.openNotifications() },
                        onOpenQuickSettings = { vm.accessibilityController.openQuickSettings() },
                        onOpenNotificationListenerSettings = { vm.deviceControl.openNotificationListenerSettings() },
                        onLaunchApp = { vm.appManager.launchApp(it) },
                        onOpenAppSettings = { vm.appManager.openAppSettings(it) },
                        onToggleFavoriteApp = { vm.toggleFavoriteApp(it) },
                        onSetAppAlias = { alias, pkg -> vm.setAppVoiceAlias(alias, pkg) },
                        isAccessibilityConnected = isAccessibilityConnected,
                        isDeviceAdminLockActive = isDeviceAdminLockActive,
                        onLockDevice = { vm.lockDeviceNow() },
                        onRequestUnlockPrompt = { vm.requestUnlockAndOptionallyResume(null, speakReply = false) }
                    )

                    HumeraTab.SETTINGS -> SettingsScreen(
                        settings = settings,
                        telemetry = telemetry,
                        permissions = permissions,
                        memories = memories,
                        apiKeys = apiKeys,
                        totalTokensUsed = totalTokensUsed,
                        validatingKeyId = validatingKeyId,
                        keyValidationBanner = keyValidationBanner,
                        isAccessibilityConnected = isAccessibilityConnected,
                        isForegroundServiceRunning = isForegroundServiceRunning,
                        isWakeStandbyActive = isWakeStandbyActive,
                        wakeStatusMessage = wakeStatusMessage,
                        enrolledWakeTemplateCount = enrolledWakeTemplateCount,
                        isEnrollingWakeWord = isEnrollingWakeWord,
                        wakeEnrollmentBanner = wakeEnrollmentBanner,
                        exportedDataJson = exportedDataJson,
                        geminiCatalogue = geminiCatalogue,
                        geminiTelemetry = geminiTelemetry,
                        isTestingModel = isTestingModel,
                        modelTestBanner = modelTestBanner,
                        permissionSummary = permissionSummary,
                        voiceRuntimeStatus = voiceRuntimeStatus,
                        availableVoices = availableVoices,
                        installedTtsEngines = installedTtsEngines,
                        isRefreshingCloudVoices = isRefreshingCloudVoices,
                        voiceStudioBanner = voiceStudioBanner,
                        isServicePaused = isServicePaused,
                        isBubbleVisible = isBubbleVisible,
                        isMicrophoneActiveInBackground = isMicrophoneActiveInBackground,
                        foregroundServiceTypeLabel = foregroundServiceTypeLabel,
                        lastWakeEventAtMs = lastWakeEventAtMs,
                        lastWakeConfidence = lastWakeConfidence,
                        lastBackgroundError = lastBackgroundError,
                        wakeNoiseFloorRms = wakeNoiseFloorRms,
                        isTestingWakeWord = isTestingWakeWord,
                        voiceLifecycleState = voiceLifecycleState,
                        micOwner = micOwner,
                        activeAudioRoute = activeAudioRoute,
                        screenVisionStatus = screenVisionStatus,
                        diagnosticLogs = diagnosticLogs,
                        exportedDiagnosticsJson = exportedDiagnosticsJson,
                        onUpdateSettings = { vm.updateSettings(it) },
                        onToggleFloatingBubble = { vm.setFloatingBubbleEnabled(it) },
                        onToggleVoiceActivation = { enabled ->
                            if (enabled && !vm.permissionTracker.hasMicrophonePermission()) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                vm.setVoiceActivationEnabled(enabled)
                            }
                        },
                        onEnrollWakeWordSample = {
                            if (!vm.permissionTracker.hasMicrophonePermission()) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                vm.enrollOfflineWakeWordSample()
                            }
                        },
                        onTestWakeWordSample = {
                            if (!vm.permissionTracker.hasMicrophonePermission()) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                vm.testOfflineWakeWordSample()
                            }
                        },
                        onClearWakeTemplates = { vm.clearOfflineWakeTemplates() },
                        onAddApiKey = { provider, label, rawKey, customUrl ->
                            vm.addApiKey(provider, label, rawKey, customUrl)
                        },
                        onDeleteApiKey = { vm.deleteApiKey(it) },
                        onSetApiKeyEnabled = { id, enabled -> vm.setApiKeyEnabled(id, enabled) },
                        onValidateApiKey = { vm.validateApiKey(it) },
                        onResetApiKeyHealth = { vm.resetApiKeyHealth(it) },
                        onRefreshGeminiModels = { vm.refreshGeminiModels(forceRefresh = true) },
                        onTestGeminiModel = { vm.testSelectedGeminiModel(it) },
                        onResetGeminiModelHealth = { vm.resetGeminiModelHealth() },
                        onRefreshCloudTtsVoices = { url, tok -> vm.refreshCloudTtsVoices(url, tok) },
                        onPreviewVoice = { voice, lang -> vm.previewSelectedVoice(voice, lang) },
                        onStopVoicePreview = { vm.stopVoicePreview() },
                        onOpenInstallTtsVoicePack = { vm.openInstallTtsVoicePack() },
                        onSwitchToLocalDeviceVoice = { vm.switchToLocalDeviceVoice() },
                        onEnableBackgroundHumera = { vm.enableBackgroundHumera() },
                        onPauseBackgroundAssistant = { vm.pauseBackgroundAssistant() },
                        onResumeBackgroundAssistant = { vm.resumeBackgroundAssistant() },
                        onStopBackgroundAssistant = { vm.stopBackgroundAssistant() },
                        onVerifyAllPermissions = { vm.refreshPermissionsAndTelemetry() },
                        onLaunchSetupWizard = { showSetupWizardManually = true },
                        onPermissionAction = { handlePermissionAction(it) },
                        onAddMemory = { cat, key, value -> vm.addOrUpdateMemory(cat, key, value) },
                        onDeleteMemory = { vm.deleteMemory(it) },
                        onClearConversations = { vm.clearAllConversations() },
                        onSetRetentionDays = { vm.setDataRetentionDays(it) },
                        onExportData = { vm.exportSafeLocalData() },
                        onDismissExport = { vm.dismissExportedJson() },
                        onExportDiagnostics = { vm.exportRedactedDiagnostics() },
                        onDismissDiagnosticsExport = { vm.dismissExportedDiagnostics() },
                        onClearDiagnosticLogs = { vm.clearDiagnosticLogs() },
                        onClearAllLocalData = { vm.clearAllLocalData() },
                        fusedScreenSnapshot = fusedScreenSnapshot,
                        latestScreenContext = latestScreenContext,
                        isScreenProjectionActive = isScreenProjectionActive,
                        isDeviceAdminLockActive = isDeviceAdminLockActive,
                        onRequestScreenVision = { requestScreenProjectionOrAnalyze() },
                        onPauseScreenVision = { vm.pauseScreenCaptureService() },
                        onResumeScreenVision = { vm.resumeScreenCaptureService() },
                        onStopScreenVision = { vm.stopScreenCaptureService() },
                        onToggleLiveScreenVision = { vm.setLiveScreenVisionEnabled(it) },
                        onOpenAccessibilitySettings = { vm.deviceControl.openAccessibilitySettings() },
                        onRequestActivateDeviceAdmin = { showDeviceAdminExplainDialog = true },
                        onDeactivateDeviceAdmin = { vm.deactivateDeviceAdminLock() }
                    )
                }
            }
        }

        // Full-screen CameraX AI Overlay
        if (showCameraOverlay) {
            CameraAiScreen(
                isAnalyzing = isVisionAnalyzing,
                latestResult = latestVisionResult,
                errorMessage = visionError,
                onAnalyzeBitmap = { bmp, question -> vm.analyzeCameraBitmap(bmp, question) },
                onCaptureError = { err -> vm.reportVisionError(err) },
                onClose = { vm.closeCameraVision() }
            )
        }

        // Sensitive Action Confirmation Gate Dialog
        taskState.pendingConfirmation?.let { sensitiveStep ->
            AlertDialog(
                onDismissRequest = { vm.taskOrchestrator.confirmPendingSensitiveAction(false) },
                containerColor = DeepGlassSurface,
                titleContentColor = StarlightWhite,
                textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                title = { Text("Confirm Sensitive Action") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Humera requests your approval before executing this high-risk action:")
                        Text(
                            text = "${sensitiveStep.label} (${sensitiveStep.target})",
                            style = MaterialTheme.typography.titleMedium,
                            color = NeonCyan
                        )
                        if (sensitiveStep.value.isNotBlank()) {
                            Text("Content: \"${sensitiveStep.value}\"", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { vm.taskOrchestrator.confirmPendingSensitiveAction(true) },
                        colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
                        modifier = Modifier.testTag("confirm_sensitive_approve")
                    ) {
                        Text("Approve")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { vm.taskOrchestrator.confirmPendingSensitiveAction(false) },
                        colors = ButtonDefaults.textButtonColors(contentColor = AlertCrimson),
                        modifier = Modifier.testTag("confirm_sensitive_deny")
                    ) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Screen Vision Analysis Result Dialog (when camera overlay is closed)
        if (!showCameraOverlay && latestVisionResult != null) {
            val result = latestVisionResult!!
            AlertDialog(
                onDismissRequest = { vm.clearLatestVisionResult() },
                containerColor = DeepGlassSurface,
                titleContentColor = NeonCyan,
                textContentColor = StarlightWhite,
                title = { Text("Screen Vision • ${result.appName}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(result.summary, style = MaterialTheme.typography.bodyLarge)
                        if (result.visibleElements.isNotEmpty()) {
                            Text(
                                text = "Key UI Elements: ${result.visibleElements.joinToString(", ")}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (result.suggestedAction.isNotBlank()) {
                            Text(
                                text = "Suggested: ${result.suggestedAction}",
                                style = MaterialTheme.typography.labelMedium,
                                color = HoloMint
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = { vm.clearLatestVisionResult() }) {
                        Text("Done")
                    }
                },
                dismissButton = {
                    if (isScreenProjectionActive) {
                        TextButton(onClick = {
                            vm.stopScreenCaptureService()
                            vm.clearLatestVisionResult()
                        }) {
                            Text("Stop Sharing", color = AlertCrimson)
                        }
                    }
                }
            )
        }

        // Transparent Screen Vision Consent Dialog (supports Android 14+ single-app or full-screen choice)
        if (showScreenVisionConsentDialog) {
            AlertDialog(
                onDismissRequest = { showScreenVisionConsentDialog = false },
                containerColor = DeepGlassSurface,
                titleContentColor = NeonCyan,
                textContentColor = StarlightWhite,
                title = { Text("Enable Screen Vision?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Humera uses Android MediaProjection with a persistent capture notification to inspect your screen only when you ask (on-demand by default)."
                        )
                        Text(
                            "• On Android 14+, you can choose either a single app or your full screen.\n• Banking, password, and FLAG_SECURE windows remain protected.\n• You can Pause or Stop Sharing anytime from the status bar or dashboard.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showScreenVisionConsentDialog = false
                            launchAndroidMediaProjectionConsent()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                        modifier = Modifier.testTag("screen_vision_consent_continue")
                    ) {
                        Text("Continue to Android Picker")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showScreenVisionConsentDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }

        // Transparent Optional Device Admin Lock Explanation Dialog (strictly force-lock only)
        if (showDeviceAdminExplainDialog) {
            AlertDialog(
                onDismissRequest = { showDeviceAdminExplainDialog = false },
                containerColor = DeepGlassSurface,
                titleContentColor = NeonCyan,
                textContentColor = StarlightWhite,
                title = { Text("Enable Optional Device Admin Lock?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Humera prefers Android's Accessibility Lock (no Device Admin required). Only enable Device Admin Lock if you want a fallback lock method."
                        )
                        Text(
                            "• Policy Scope: Strictly limited to <force-lock/> only.\n• Humera NEVER requests wipe-data, password reset, or camera disable policies.\n• You can deactivate it in one tap right here in Settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showDeviceAdminExplainDialog = false
                            deviceAdminLauncher.launch(vm.deviceControl.createActivateDeviceAdminIntent())
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                        modifier = Modifier.testTag("device_admin_consent_continue")
                    ) {
                        Text("Continue to Android Settings")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDeviceAdminExplainDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}
