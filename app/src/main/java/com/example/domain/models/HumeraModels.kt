package com.example.domain.models

import android.graphics.drawable.Drawable

enum class AssistantState {
    IDLE,
    WAKE_DETECTED,
    CONNECTING,
    LISTENING,
    THINKING,
    SCREEN_VISION,
    EXECUTING,
    SPEAKING,
    ERROR,
    PAUSED
}

/**
 * Explicit, observable 8-stage voice assistant lifecycle state machine.
 */
enum class VoiceLifecycleState(val label: String) {
    IDLE("Idle"),
    WAKE_STANDBY("Wake Standby"),
    WAKE_DETECTED("Wake Detected"),
    COMMAND_CAPTURE("Command Capture"),
    PROCESSING("Processing"),
    EXECUTING("Executing"),
    SPEAKING("Speaking"),
    RESUME_WAKE_STANDBY("Resuming Wake Standby")
}

/**
 * Enforces single active microphone ownership across AudioRecord wake detector,
 * SpeechRecognizer command capture, and wake-word sample enrollment.
 */
enum class MicOwner(val label: String) {
    NONE("Idle"),
    WAKE_DETECTOR("Offline Wake Detector"),
    SPEECH_RECOGNIZER("Speech Recognizer"),
    ENROLLMENT("Wake Enrollment")
}

enum class PermissionStatus {
    GRANTED,
    NOT_GRANTED,
    NEEDS_SETUP,
    RESTRICTED,
    TEMPORARILY_UNAVAILABLE,
    REVOKED,
    REQUIRES_USER_ACTION
}

enum class PermissionCategory(val label: String) {
    ESSENTIAL_VOICE("Essential"),
    BACKGROUND_ORB("Background & Orb"),
    AUTOMATION("Automation"),
    OPTIONAL("Optional")
}

data class PermissionStatusItem(
    val id: String,
    val title: String,
    val description: String,
    val status: PermissionStatus,
    val actionLabel: String,
    val category: PermissionCategory = PermissionCategory.OPTIONAL,
    val whyNeeded: String = "",
    val recoveryHint: String = "",
    val isEssential: Boolean = false,
    val lastVerifiedAtMs: Long = System.currentTimeMillis()
)

data class PermissionSummary(
    val overallPercent: Int = 0,
    val requiredGranted: Int = 0,
    val requiredTotal: Int = 0,
    val optionalGranted: Int = 0,
    val optionalTotal: Int = 0,
    val backgroundReady: Boolean = false
)

enum class ActionRisk {
    LOW,
    MEDIUM,
    HIGH
}

enum class StepExecutionStatus {
    PENDING,
    WAITING_CONFIRMATION,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class PlannedAction(
    val id: String,
    val type: String,
    val target: String,
    val value: String = "",
    val label: String = "",
    val dependsOn: List<String> = emptyList(),
    val risk: ActionRisk = ActionRisk.LOW,
    val permissionRequired: String = "none",
    val status: StepExecutionStatus = StepExecutionStatus.PENDING,
    val verified: Boolean = false,
    val resultNote: String = "",
    val errorMessage: String = ""
)

data class TaskPlan(
    val taskId: String,
    val intent: String,
    val summary: String,
    val actions: List<PlannedAction>,
    val clarificationQuestion: String = ""
)

data class TaskExecutionState(
    val taskId: String = "",
    val prompt: String = "",
    val actions: List<PlannedAction> = emptyList(),
    val isRunning: Boolean = false,
    val pendingConfirmation: PlannedAction? = null,
    val summaryMessage: String = "",
    val currentVoiceCommand: String = "",
    val lastActionResultNote: String = "",
    val latencyMetrics: AutomationLatencyMetrics? = null
) {
    val totalCount: Int get() = actions.size
    val completedCount: Int get() = actions.count { it.status == StepExecutionStatus.COMPLETED }
    val failedCount: Int get() = actions.count { it.status == StepExecutionStatus.FAILED }
    val pendingCount: Int get() = actions.count {
        it.status == StepExecutionStatus.PENDING || it.status == StepExecutionStatus.WAITING_CONFIRMATION
    }
    val currentAction: PlannedAction? get() = actions.firstOrNull {
        it.status == StepExecutionStatus.RUNNING || it.status == StepExecutionStatus.WAITING_CONFIRMATION
    }
    val progress: Float
        get() = if (actions.isEmpty()) 0f else (completedCount + failedCount).toFloat() / actions.size.toFloat()
}

data class ScreenAnalysisResult(
    val appName: String,
    val summary: String,
    val visibleElements: List<String>,
    val suggestedAction: String,
    val redactedSensitiveFields: Boolean = false,
    val timestamp: Long = System.currentTimeMillis(),
    val visualElements: List<VisualUiElement> = emptyList()
)

data class DeviceTelemetry(
    val batteryLevel: Int = 0,
    val isCharging: Boolean = false,
    val networkStatus: String = "Checking",
    val isOnline: Boolean = true,
    val availableStorageGb: Double = 0.0,
    val totalStorageGb: Double = 0.0,
    val mediaVolumePercent: Int = 50,
    val screenBrightnessPercent: Int = 50,
    val isFlashlightOn: Boolean = false,
    val isDeviceLocked: Boolean = false,
    val deviceModelLabel: String = ""
)

data class InstalledAppInfo(
    val appName: String,
    val packageName: String,
    val icon: Drawable? = null,
    val isFavorite: Boolean = false,
    val voiceAlias: String = ""
)

data class ActiveNotificationItem(
    val id: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val postTime: Long
)

data class HumeraSettings(
    // AI Provider & Model Settings (Strictly Direct REST / Multi-Provider — No Firebase)
    val selectedProvider: String = "GEMINI", // GEMINI, GROQ, OPENAI_COMPATIBLE
    val selectedModel: String = "gemini-2.5-flash",
    val customProviderBaseUrl: String = "",
    val creativity: Float = 0.7f,
    val maxOutputTokens: Int = 2048,
    val responseLength: String = "Balanced", // Concise, Balanced, Detailed
    val personalityPreset: String = "Jarvis Precision", // Jarvis Precision, Warm Companion, Ultra-Concise, Custom
    val customSystemPrompt: String = "",
    val memoryEnabled: Boolean = true,

    // Gemini Dynamic Model Discovery & Automatic Failover Settings
    val autoModelSwitchEnabled: Boolean = true,
    val maxFallbackAttempts: Int = 8,
    val preferredModelPriority: String = "gemini-3.8-flash,gemini-3.5-flash-lite,gemini-3.1-flash-lite,gemini-4-hydrogen,gemini-2.5-flash,gemini-2.5-flash-lite",
    val modelCacheTtlMinutes: Int = 30,
    val rateLimitCooldownSeconds: Int = 30,

    // Voice Studio & Neural / Local TTS Settings
    val ttsProvider: String = "LOCAL_DEVICE_VOICE", // PREMIUM_NEURAL_VOICE, LOCAL_DEVICE_VOICE
    val selectedVoiceId: String = "",
    val selectedVoiceGender: String = "FEMALE", // FEMALE, MALE
    val selectedVoiceLanguage: String = "en-IN", // en-IN, en-US, hi-IN, bn-IN
    val voiceAutoLanguageDetect: Boolean = true,
    val voiceStyle: String = "Conversational", // Conversational, Warm & Calm, Crisp Jarvis
    val cloudTtsProxyUrl: String = "",
    val cloudTtsAuthToken: String = "",

    // Voice & Offline Wake-Word Settings
    val wakePhrase: String = "Hey Humera",
    val wakeSensitivity: Float = 0.7f,
    val assistantLanguage: String = "Auto", // Auto, English, Hindi, Bengali
    val speakingSpeed: Float = 1.0f,
    val speakingVolume: Float = 0.92f,
    val voiceActivationEnabled: Boolean = false,
    val backgroundAssistantEnabled: Boolean = false,
    val continuousConversationEnabled: Boolean = false,
    val noiseSuppressionEnabled: Boolean = true,
    val interruptModeEnabled: Boolean = true,

    // Floating Logo Settings
    val floatingBubbleEnabled: Boolean = false,
    val bubbleSizeDp: Float = 64f,
    val bubbleAlpha: Float = 0.92f,
    val animationSpeed: Float = 1.0f,
    val edgeSnappingEnabled: Boolean = true,
    val idleAnimationEnabled: Boolean = true,
    val bubblePosX: Int = 24,
    val bubblePosY: Int = 360,

    // Automation Settings
    val maxConcurrentApiRequests: Int = 3,
    val maxTaskCount: Int = 10,
    val actionTimeoutSeconds: Int = 15,
    val retryCount: Int = 1,
    val confirmSensitiveActions: Boolean = true,

    // Privacy, Retention, Screen Vision & First-Launch Onboarding
    val localOnlyMode: Boolean = false,
    val screenSharingEnabled: Boolean = false,
    val liveScreenVisionEnabled: Boolean = false,
    val screenVisionEnabled: Boolean = true,
    val allowAiScreenshotProcessing: Boolean = true,
    val adaptiveScreenMonitoring: Boolean = true,
    val lockScreenAssistantEnabled: Boolean = false,
    val microphoneAllowed: Boolean = true,
    val cameraAllowed: Boolean = true,
    val personalizationEnabled: Boolean = true,
    val preferredUserName: String = "",
    val dataRetentionDays: Int = 30, // 7, 30, 90, 0 (Forever)
    val onboardingCompleted: Boolean = false
)
