package com.example.core.permissions

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.domain.models.PermissionStatus
import com.example.domain.models.PermissionStatusItem
import com.example.screen.capture.ScreenCaptureSessionHolder
import com.example.service.HumeraNotificationListenerService

class PermissionStatusTracker(private val context: Context) {

    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(context)

    fun isAccessibilityEnabled(): Boolean {
        if (HumeraAccessibilityService.isServiceConnected.value) return true
        val expectedComponent = ComponentName(context, HumeraAccessibilityService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabledServices.split(':').any { it.equals(expectedComponent, ignoreCase = true) }
    }

    fun isNotificationListenerEnabled(): Boolean {
        val enabled = NotificationManagerCompat.getEnabledListenerPackages(context)
        return enabled.contains(context.packageName) || HumeraNotificationListenerService.isConnected.value
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isScreenCaptureActive(): Boolean = ScreenCaptureSessionHolder.isProjectionActive.value

    fun collectAllStatuses(): List<PermissionStatusItem> {
        return listOf(
            PermissionStatusItem(
                id = "microphone",
                title = "Microphone",
                description = "Required for tap-to-talk, real-time voice conversation, and active wake-word listening.",
                status = if (hasMicrophonePermission()) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                actionLabel = "Grant Mic"
            ),
            PermissionStatusItem(
                id = "camera",
                title = "Camera",
                description = "Required for CameraX preview, visual Q&A, OCR, and flashlight diagnostics.",
                status = if (hasCameraPermission()) PermissionStatus.GRANTED else PermissionStatus.NOT_GRANTED,
                actionLabel = "Grant Camera"
            ),
            PermissionStatusItem(
                id = "notifications",
                title = "Notifications & Reader",
                description = "Enables foreground assistant controls and optional notification reading.",
                status = when {
                    hasNotificationPermission() && isNotificationListenerEnabled() -> PermissionStatus.GRANTED
                    hasNotificationPermission() -> PermissionStatus.NEEDS_SETUP
                    else -> PermissionStatus.NOT_GRANTED
                },
                actionLabel = "Configure"
            ),
            PermissionStatusItem(
                id = "accessibility",
                title = "Accessibility Automation",
                description = "Enables voice-controlled taps, scrolling, typing, and UI verification. User enables in Android Settings.",
                status = if (isAccessibilityEnabled()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP,
                actionLabel = "Open Settings"
            ),
            PermissionStatusItem(
                id = "overlay",
                title = "Floating Assistant Overlay",
                description = "Displays the animated holographic Humera bubble over other apps.",
                status = if (hasOverlayPermission()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP,
                actionLabel = "Allow Overlay"
            ),
            PermissionStatusItem(
                id = "screen_capture",
                title = "Screen Capture (MediaProjection)",
                description = "Per-session user consent required by Android before Humera inspects your screen.",
                status = if (isScreenCaptureActive()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP,
                actionLabel = "Enable Session"
            ),
            PermissionStatusItem(
                id = "battery",
                title = "Battery Optimization",
                description = "Recommended to prevent Android from pausing active foreground voice sessions.",
                status = if (isIgnoringBatteryOptimizations()) PermissionStatus.GRANTED else PermissionStatus.NEEDS_SETUP,
                actionLabel = "Review"
            ),
            PermissionStatusItem(
                id = "assistant_role",
                title = "Default Digital Assistant",
                description = "Optional OS-level assistant role for hardware/gesture invocation and lock-screen safety.",
                status = PermissionStatus.RESTRICTED,
                actionLabel = "System Role"
            )
        )
    }
}
