package com.example.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import com.example.HumeraApplication
import com.example.accessibility.controller.AccessibilityController
import com.example.ai.gemini.GeminiCatalogueSnapshot
import com.example.ai.gemini.GeminiRuntimeTelemetry
import com.example.ai.keymanager.ApiKeyManager
import com.example.ai.provider.AiProviderType
import com.example.ai.provider.FailoverStatusUpdate
import com.example.automation.orchestrator.TaskOrchestrator
import com.example.core.database.ApiKeyEntity
import com.example.core.database.AutomationLogEntity
import com.example.core.database.ConversationMessageEntity
import com.example.core.database.MemoryItemEntity
import com.example.core.diagnostics.DiagnosticLogEntry
import com.example.core.permissions.PermissionStatusTracker
import com.example.data.local.HumeraPreferencesRepository
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.ActiveNotificationItem
import com.example.domain.models.AssistantState
import com.example.domain.models.DeviceTelemetry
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
import com.example.runtime.HumeraAssistantRuntime
import com.example.voice.tts.InstalledTtsEngineInfo
import com.example.voice.tts.VoiceProfile
import com.example.voice.tts.VoiceRuntimeStatus
import kotlinx.coroutines.flow.StateFlow

/**
 * Thin lifecycle-aware UI facade delegating all state and orchestration to the single
 * Application-level [HumeraAssistantRuntime]. Destroying the Activity or ViewModel never kills
 * the active background service, floating orb, or wake-word standby.
 */
class HumeraViewModel(application: Application) : AndroidViewModel(application) {

    val runtime: HumeraAssistantRuntime = HumeraApplication.getRuntime(application)

    val preferencesRepo: HumeraPreferencesRepository get() = runtime.preferencesRepo
    val deviceControl: DeviceControlManager get() = runtime.deviceControl
    val appManager: InstalledAppManager get() = runtime.appManager
    val accessibilityController: AccessibilityController get() = runtime.accessibilityController
    val permissionTracker: PermissionStatusTracker get() = runtime.permissionTracker
    val apiKeyManager: ApiKeyManager get() = runtime.apiKeyManager
    val taskOrchestrator: TaskOrchestrator get() = runtime.taskOrchestrator

    val assistantState: StateFlow<AssistantState> = runtime.assistantState
    val streamingResponse: StateFlow<String> = runtime.streamingResponse
    val statusBanner: StateFlow<String> = runtime.statusBanner
    val errorBanner: StateFlow<String?> = runtime.errorBanner
    val showCameraOverlay: StateFlow<Boolean> = runtime.showCameraOverlay
    val isVisionAnalyzing: StateFlow<Boolean> = runtime.isVisionAnalyzing
    val latestVisionResult: StateFlow<ScreenAnalysisResult?> = runtime.latestVisionResult
    val visionError: StateFlow<String?> = runtime.visionError
    val installedApps: StateFlow<List<InstalledAppInfo>> = runtime.installedApps
    val permissionStatuses: StateFlow<List<PermissionStatusItem>> = runtime.permissionStatuses
    val permissionSummary: StateFlow<PermissionSummary> = runtime.permissionSummary
    val validatingKeyId: StateFlow<Long?> = runtime.validatingKeyId
    val keyValidationBanner: StateFlow<String?> = runtime.keyValidationBanner
    val isEnrollingWakeWord: StateFlow<Boolean> = runtime.isEnrollingWakeWord
    val isTestingWakeWord: StateFlow<Boolean> = runtime.isTestingWakeWord
    val wakeEnrollmentBanner: StateFlow<String?> = runtime.wakeEnrollmentBanner
    val exportedDataJson: StateFlow<String?> = runtime.exportedDataJson
    val exportedDiagnosticsJson: StateFlow<String?> = runtime.exportedDiagnosticsJson
    val liveFailoverStatus: StateFlow<FailoverStatusUpdate?> = runtime.liveFailoverStatus
    val modelTestBanner: StateFlow<String?> = runtime.modelTestBanner
    val isTestingModel: StateFlow<Boolean> = runtime.isTestingModel
    val lastFailedPrompt: StateFlow<String?> = runtime.lastFailedPrompt
    val voiceStudioBanner: StateFlow<String?> = runtime.voiceStudioBanner
    val isRefreshingCloudVoices: StateFlow<Boolean> = runtime.isRefreshingCloudVoices

    val geminiCatalogue: StateFlow<GeminiCatalogueSnapshot> = runtime.geminiCatalogue
    val geminiTelemetry: StateFlow<GeminiRuntimeTelemetry> = runtime.geminiTelemetry
    val settings: StateFlow<HumeraSettings> = runtime.settings
    val messages: StateFlow<List<ConversationMessageEntity>> = runtime.messages
    val memories: StateFlow<List<MemoryItemEntity>> = runtime.memories
    val automationLogs: StateFlow<List<AutomationLogEntity>> = runtime.automationLogs
    val apiKeys: StateFlow<List<ApiKeyEntity>> = runtime.apiKeys
    val totalTokensUsed: StateFlow<Long> = runtime.totalTokensUsed
    val appAliases: StateFlow<Map<String, String>> = runtime.appAliases
    val telemetry: StateFlow<DeviceTelemetry> = runtime.telemetry
    val audioLevel: StateFlow<Float> = runtime.audioLevel
    val partialTranscript: StateFlow<String> = runtime.partialTranscript
    val isListening: StateFlow<Boolean> = runtime.isListening
    val isSpeaking: StateFlow<Boolean> = runtime.isSpeaking
    val voiceRuntimeStatus: StateFlow<VoiceRuntimeStatus> = runtime.voiceRuntimeStatus
    val availableVoices: StateFlow<List<VoiceProfile>> = runtime.availableVoices
    val installedTtsEngines: StateFlow<List<InstalledTtsEngineInfo>> = runtime.installedTtsEngines
    val activeNotifications: StateFlow<List<ActiveNotificationItem>> = runtime.activeNotifications
    val isAccessibilityConnected: StateFlow<Boolean> = runtime.isAccessibilityConnected
    val latestScreenContext: StateFlow<ScreenContext?> = runtime.latestScreenContext
    val isScreenProjectionActive: StateFlow<Boolean> = runtime.isScreenProjectionActive
    val screenVisionStatus: StateFlow<ScreenVisionStatus> = runtime.screenVisionStatus
    val isForegroundServiceRunning: StateFlow<Boolean> = runtime.isForegroundServiceRunning
    val isServicePaused: StateFlow<Boolean> = runtime.isServicePaused
    val isWakeStandbyActive: StateFlow<Boolean> = runtime.isWakeStandbyActive
    val wakeStatusMessage: StateFlow<String> = runtime.wakeStatusMessage
    val isBubbleVisible: StateFlow<Boolean> = runtime.isBubbleVisible
    val isMicrophoneActiveInBackground: StateFlow<Boolean> = runtime.isMicrophoneActiveInBackground
    val foregroundServiceTypeLabel: StateFlow<String> = runtime.foregroundServiceTypeLabel
    val lastWakeEventAtMs: StateFlow<Long?> = runtime.lastWakeEventAtMs
    val lastWakeConfidence: StateFlow<Float> = runtime.lastWakeConfidence
    val lastBackgroundError: StateFlow<String?> = runtime.lastBackgroundError
    val voiceLifecycleState: StateFlow<VoiceLifecycleState> = runtime.voiceLifecycleState
    val micOwner: StateFlow<MicOwner> = runtime.micOwner
    val activeAudioRoute: StateFlow<String> = runtime.activeAudioRoute
    val enrolledWakeTemplateCount: StateFlow<Int> = runtime.enrolledWakeTemplateCount
    val wakeNoiseFloorRms: StateFlow<Float> = runtime.wakeNoiseFloorRms
    val diagnosticLogs: StateFlow<List<DiagnosticLogEntry>> = runtime.diagnosticLogs
    val taskExecutionState: StateFlow<TaskExecutionState> = runtime.taskExecutionState
    val fusedScreenSnapshot: StateFlow<FusedScreenSnapshot?> = runtime.fusedScreenSnapshot
    val pendingUnlockTask: StateFlow<PendingUnlockTask?> = runtime.pendingUnlockTask
    val unlockResumeState: StateFlow<UnlockResumeState> = runtime.unlockResumeState
    val isDeviceAdminLockActive: StateFlow<Boolean> = runtime.isDeviceAdminLockActive

    fun refreshPermissionsAndTelemetry() = runtime.refreshPermissionsAndTelemetry()
    fun lockDeviceNow(): Pair<Boolean, String> = runtime.lockDeviceNow()
    fun deactivateDeviceAdminLock(): Boolean = runtime.deactivateDeviceAdminLock()
    fun requestUnlockAndOptionallyResume(postUnlockCommand: String? = null, speakReply: Boolean = true): Pair<Boolean, String> =
        runtime.requestUnlockAndOptionallyResume(postUnlockCommand, speakReply)
    fun onDeviceUnlockedByUser() = runtime.onDeviceUnlockedByUser()
    fun onDeviceUnlockCancelledOrFailed(reason: String = "Unlock cancelled by user.") =
        runtime.onDeviceUnlockCancelledOrFailed(reason)
    fun cancelPendingUnlockTask() = runtime.cancelPendingUnlockTask()
    fun clearError() = runtime.clearError()
    fun openCameraVision() = runtime.openCameraVision()
    fun closeCameraVision() = runtime.closeCameraVision()
    fun clearLatestVisionResult() = runtime.clearLatestVisionResult()

    fun addApiKey(provider: AiProviderType, label: String, rawKey: String, customBaseUrl: String = "") =
        runtime.addApiKey(provider, label, rawKey, customBaseUrl)

    fun deleteApiKey(id: Long) = runtime.deleteApiKey(id)
    fun setApiKeyEnabled(id: Long, enabled: Boolean) = runtime.setApiKeyEnabled(id, enabled)
    fun resetApiKeyHealth(id: Long) = runtime.resetApiKeyHealth(id)
    fun validateApiKey(id: Long) = runtime.validateApiKey(id)

    fun refreshGeminiModels(forceRefresh: Boolean = true) = runtime.refreshGeminiModels(forceRefresh)
    fun testSelectedGeminiModel(modelId: String = settings.value.selectedModel) =
        runtime.testSelectedGeminiModel(modelId)

    fun resetGeminiModelHealth() = runtime.resetGeminiModelHealth()
    fun retryLastFailedPrompt() = runtime.retryLastFailedPrompt()

    // Voice Studio
    fun refreshCloudTtsVoices(
        proxyUrl: String = settings.value.cloudTtsProxyUrl,
        authToken: String = settings.value.cloudTtsAuthToken
    ) = runtime.refreshCloudTtsVoices(proxyUrl, authToken)

    fun previewSelectedVoice(voice: VoiceProfile? = null, languageTag: String = settings.value.selectedVoiceLanguage) =
        runtime.previewSelectedVoice(voice, languageTag)

    fun stopVoicePreview() = runtime.stopVoicePreview()
    fun openInstallTtsVoicePack() = runtime.openInstallTtsVoicePack()
    fun switchToLocalDeviceVoice() = runtime.switchToLocalDeviceVoice()

    // Background Assistant & One-Tap Activation
    fun enableBackgroundHumera(): Pair<Boolean, String> = runtime.enableBackgroundHumera()
    fun pauseBackgroundAssistant() = runtime.pauseBackgroundAssistant()
    fun resumeBackgroundAssistant() = runtime.resumeBackgroundAssistant()
    fun stopBackgroundAssistant() = runtime.stopBackgroundAssistant()

    // Wake-Word Calibration
    fun enrollOfflineWakeWordSample() = runtime.enrollOfflineWakeWordSample()
    fun testOfflineWakeWordSample() = runtime.testOfflineWakeWordSample()
    fun clearOfflineWakeTemplates() = runtime.clearOfflineWakeTemplates()

    // Voice & Commands
    fun interruptAllActivity(reason: String = "Stopped.") = runtime.interruptAllActivity(reason)
    fun toggleVoiceListening() = runtime.toggleVoiceListening()
    fun submitUserCommand(
        rawInput: String,
        speakReply: Boolean = true,
        forceAutomationPlanner: Boolean = false
    ) = runtime.submitUserCommand(rawInput, speakReply, forceAutomationPlanner)

    // Vision & Services
    fun reportVisionError(message: String) = runtime.reportVisionError(message)
    fun triggerScreenAnalysis(instruction: String = "Analyze the currently visible Android screen, list key interactive controls, and summarize what is shown.") =
        runtime.triggerScreenAnalysis(instruction)

    fun analyzeCameraBitmap(bitmap: Bitmap, question: String) = runtime.analyzeCameraBitmap(bitmap, question)
    fun setVoiceActivationEnabled(enabled: Boolean) = runtime.setVoiceActivationEnabled(enabled)
    fun startScreenCaptureService(resultCode: Int, data: Intent, singleAppMode: Boolean = false) =
        runtime.startScreenCaptureService(resultCode, data, singleAppMode)
    fun pauseScreenCaptureService() = runtime.pauseScreenCaptureService()
    fun resumeScreenCaptureService() = runtime.resumeScreenCaptureService()
    fun setLiveScreenVisionEnabled(enabled: Boolean) = runtime.setLiveScreenVisionEnabled(enabled)
    fun stopScreenCaptureService() = runtime.stopScreenCaptureService()
    fun setFloatingBubbleEnabled(enabled: Boolean) = runtime.setFloatingBubbleEnabled(enabled)

    // Settings, Onboarding, Memory, Diagnostics & Privacy
    fun updateSettings(transform: (HumeraSettings) -> HumeraSettings) = runtime.updateSettings(transform)
    fun markOnboardingCompleted() = runtime.markOnboardingCompleted()
    fun setDataRetentionDays(days: Int) = runtime.setDataRetentionDays(days)
    fun exportSafeLocalData() = runtime.exportSafeLocalData()
    fun dismissExportedJson() = runtime.dismissExportedJson()
    fun exportRedactedDiagnostics() = runtime.exportRedactedDiagnostics()
    fun dismissExportedDiagnostics() = runtime.dismissExportedDiagnostics()
    fun clearDiagnosticLogs() = runtime.clearDiagnosticLogs()
    fun clearAllLocalData() = runtime.clearAllLocalData()
    fun addOrUpdateMemory(category: String, keyLabel: String, valueText: String): Boolean =
        runtime.addOrUpdateMemory(category, keyLabel, valueText)

    fun deleteMemory(id: Long) = runtime.deleteMemory(id)
    fun clearAllConversations() = runtime.clearAllConversations()
    fun clearAutomationLogs() = runtime.clearAutomationLogs()
    fun toggleFavoriteApp(packageName: String) = runtime.toggleFavoriteApp(packageName)
    fun setAppVoiceAlias(alias: String, packageName: String) = runtime.setAppVoiceAlias(alias, packageName)
}
