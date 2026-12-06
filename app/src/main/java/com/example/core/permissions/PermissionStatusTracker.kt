package com.example.core.permissions

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.domain.models.PermissionCategory
import com.example.domain.models.PermissionStatus
import com.example.domain.models.PermissionStatusItem
import com.example.domain.models.PermissionSummary
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.service.HumeraNotificationListenerService

class PermissionStatusTracker(private val context: Context) {

    private val previouslyGrantedIds = mutableSetOf<String>()

    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(context)

    fun isAccessibilityEnabled(): Boolean {
        if (HumeraAccessibilityService.isServiceConnected.value) return true
        val expected = ComponentName(context, HumeraAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    fun isNotificationListenerEnabled(): Boolean {
        val expected = ComponentName(context, HumeraNotificationListenerService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isScreenCaptureActive(): Boolean = ScreenCaptureSessionHolder.isProjectionActive.value

    fun getAssistantRoleStatus(): PermissionStatus {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null) {
                return try {
                    when {
                        !roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) -> PermissionStatus.RESTRICTED
                        roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT) -> PermissionStatus.GRANTED
                        else -> PermissionStatus.NEEDS_SETUP
                    }
                } catch (_: Exception) {
                    PermissionStatus.NEEDS_SETUP
                }
            }
        }
        return PermissionStatus.NEEDS_SETUP
    }

    fun createAssistantRoleRequestIntent(): Intent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null &&
                roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT) &&
                !roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)
            ) {
                return try {
                    roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    private fun resolveRuntimeStatus(id: String, granted: Boolean): PermissionStatus {
        return if (granted) {
            previouslyGrantedIds.add(id)
            PermissionStatus.GRANTED
        } else if (id in previouslyGrantedIds) {
            PermissionStatus.REVOKED
        } else {
            PermissionStatus.NOT_GRANTED
        }
    }

    private fun resolveSpecialStatus(id: String, enabled: Boolean): PermissionStatus {
        return if (enabled) {
            previouslyGrantedIds.add(id)
            PermissionStatus.GRANTED
        } else if (id in previouslyGrantedIds) {
            PermissionStatus.REVOKED
        } else {
            PermissionStatus.NEEDS_SETUP
        }
    }

    fun collectAllStatuses(): List<PermissionStatusItem> {
        val now = System.currentTimeMillis()
        val micStatus = resolveRuntimeStatus("microphone", hasMicrophonePermission())
        val notifStatus = resolveRuntimeStatus("notifications", hasNotificationPermission())
        val overlayStatus = resolveSpecialStatus("overlay", hasOverlayPermission())
        val accessibilityStatus = resolveSpecialStatus("accessibility", isAccessibilityEnabled())
        val cameraStatus = resolveRuntimeStatus("camera", hasCameraPermission())
        val notifListenerStatus = resolveSpecialStatus("notification_listener", isNotificationListenerEnabled())
        val screenCaptureStatus = if (isScreenCaptureActive()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP
        val batteryStatus = if (isIgnoringBatteryOptimizations()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP
        val assistantRoleStatus = getAssistantRoleStatus()

        return listOf(
            PermissionStatusItem(
                id = "microphone",
                title = "Microphone (Voice & Wake Word)",
                description = "Required for voice commands, barge-in interruption, and offline wake-word standby.",
                status = micStatus,
                actionLabel = if (micStatus == PermissionStatus.GRANTED) "Granted" else "Allow Mic",
                category = PermissionCategory.ESSENTIAL_VOICE,
                whyNeeded = "Lets Humera hear your voice commands and listen locally for your wake phrase while running in the foreground.",
                recoveryHint = "Tap Allow Mic, or open Android App Settings -> Permissions -> Microphone -> Allow while using the app.",
                isEssential = true,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "notifications",
                title = "Post Notifications",
                description = "Required on Android 13+ to display the ongoing HUMERA AI ASSISTANT foreground service notification.",
                status = notifStatus,
                actionLabel = if (notifStatus == PermissionStatus.GRANTED) "Granted" else "Allow Alerts",
                category = PermissionCategory.BACKGROUND_ORB,
                whyNeeded = "Android requires a visible ongoing notification whenever Background Humera or the Floating Orb is active.",
                recoveryHint = "Tap Allow Alerts, or open Android App Settings -> Notifications and enable Humera Assistant Service.",
                isEssential = true,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "overlay",
                title = "Display Over Other Apps (Floating Orb)",
                description = "Allows the animated holographic Humera Orb to stay accessible above other apps.",
                status = overlayStatus,
                actionLabel = if (overlayStatus == PermissionStatus.GRANTED) "Active" else "Allow Overlay",
                category = PermissionCategory.BACKGROUND_ORB,
                whyNeeded = "Shows the interactive floating Humera Orb over other apps so you can tap or double-tap anytime.",
                recoveryHint = "In Android Settings -> Display over other apps, toggle 'Allow display over other apps' ON for Humera.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "accessibility",
                title = "Accessibility Service (Automation)",
                description = "Enables safe cross-app taps, scrolling, navigation, and screen-structure reading after your explicit consent.",
                status = accessibilityStatus,
                actionLabel = if (accessibilityStatus == PermissionStatus.GRANTED) "Connected" else "Enable Service",
                category = PermissionCategory.AUTOMATION,
                whyNeeded = "Required ONLY if you want Humera to perform cross-app navigation or UI automation on your behalf. Never reads passwords.",
                recoveryHint = "Open Android Accessibility Settings -> Downloaded Apps -> Humera Accessibility Service -> Turn ON.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "camera",
                title = "Camera (Live Vision AI)",
                description = "Optional permission for CameraX visual Q&A, object recognition, and document scanning.",
                status = cameraStatus,
                actionLabel = if (cameraStatus == PermissionStatus.GRANTED) "Granted" else "Allow Camera",
                category = PermissionCategory.OPTIONAL,
                whyNeeded = "Used strictly when you open Camera AI to ask questions about what your camera sees.",
                recoveryHint = "Tap Allow Camera, or open Android App Settings -> Permissions -> Camera.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "notification_listener",
                title = "Notification Listener (Read Alerts)",
                description = "Optional access so Humera can read or summarize incoming device notifications when asked.",
                status = notifListenerStatus,
                actionLabel = if (notifListenerStatus == PermissionStatus.GRANTED) "Enabled" else "Allow Access",
                category = PermissionCategory.OPTIONAL,
                whyNeeded = "Allows commands like 'read my recent notifications' inside Device Control. Completely optional.",
                recoveryHint = "In Android Notification Access settings, enable Humera Notification Reader.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "screen_capture",
                title = "Screen Vision (MediaProjection)",
                description = "On-demand user-consented screen capture for analyzing what is currently on screen (never silent).",
                status = screenCaptureStatus,
                actionLabel = if (screenCaptureStatus == PermissionStatus.GRANTED) "Active" else "Start Session",
                category = PermissionCategory.OPTIONAL,
                whyNeeded = "Android requires explicit per-session approval before Humera can inspect a screen frame. Respects FLAG_SECURE.",
                recoveryHint = "Tap Start Session and approve Android's screen recording prompt whenever you want Screen Vision.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "battery",
                title = "Unrestricted Battery (Background Reliability)",
                description = "Helps prevent OEM battery killers from terminating Background Humera while idle.",
                status = batteryStatus,
                actionLabel = if (batteryStatus == PermissionStatus.GRANTED) "Unrestricted" else "Optimize Off",
                category = PermissionCategory.BACKGROUND_ORB,
                whyNeeded = "Reduces unexpected OEM background kills. Note: Android still stops all services if you manually Force Stop the app.",
                recoveryHint = "Open Battery Optimization settings and set Humera to Unrestricted / Don't optimize.",
                isEssential = false,
                lastVerifiedAtMs = now
            ),
            PermissionStatusItem(
                id = "assistant_role",
                title = "Default Digital Assistant (Optional)",
                description = "Optionally set Humera as your Android digital assistant app via Android's system role picker.",
                status = assistantRoleStatus,
                actionLabel = when (assistantRoleStatus) {
                    PermissionStatus.GRANTED -> "Default"
                    PermissionStatus.RESTRICTED -> "Unavailable"
                    else -> "Set Default"
                },
                category = PermissionCategory.OPTIONAL,
                whyNeeded = "Allows launching Humera from Android's system assistant gesture where supported by your OEM.",
                recoveryHint = "Open Android Default Apps -> Digital assistant app and choose Humera (optional).",
                isEssential = false,
                lastVerifiedAtMs = now
            )
        )
    }

    fun summarizePermissions(items: List<PermissionStatusItem> = collectAllStatuses()): PermissionSummary {
        val essential = items.filter { it.isEssential }
        val optional = items.filterNot { it.isEssential }
        val reqGranted = essential.count { it.status == PermissionStatus.GRANTED }
        val optGranted = optional.count { it.status == PermissionStatus.GRANTED }
        val totalGranted = items.count { it.status == PermissionStatus.GRANTED }
        val overallPct = if (items.isEmpty()) 0 else ((totalGranted * 100f) / items.size).toInt().coerceIn(0, 100)
        val bgReady = hasMicrophonePermission() && hasNotificationPermission()
        return PermissionSummary(
            overallPercent = overallPct,
            requiredGranted = reqGranted,
            requiredTotal = essential.size,
            optionalGranted = optGranted,
            optionalTotal = optional.size,
            backgroundReady = bgReady
        )
    }
}
