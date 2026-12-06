package com.example.device

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import com.example.MainActivity
import com.example.accessibility.controller.AccessibilityController
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.DeviceTelemetry
import com.example.service.HumeraForegroundService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "DeviceControlManager"

class DeviceControlManager(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val devicePolicyManager = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
    private val adminComponent = ComponentName(context, HumeraDeviceAdminReceiver::class.java)

    private var flashlightOn = false

    private val _telemetry = MutableStateFlow(readTelemetrySnapshot())
    val telemetry: StateFlow<DeviceTelemetry> = _telemetry.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshTelemetry()
        }

        override fun onLost(network: Network) {
            refreshTelemetry()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refreshTelemetry()
        }
    }

    init {
        try {
            connectivityManager.registerDefaultNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register default network callback", e)
        }
    }

    fun refreshTelemetry(): DeviceTelemetry {
        val snapshot = readTelemetrySnapshot()
        _telemetry.value = snapshot
        return snapshot
    }

    private fun readTelemetrySnapshot(): DeviceTelemetry {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val activeNetwork = connectivityManager.activeNetwork
        val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
        val isOnline = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val netLabel = when {
            caps == null || !isOnline -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Online"
        }

        val stat = StatFs(Environment.getDataDirectory().path)
        val availGb = (stat.availableBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))
        val totalGb = (stat.totalBytes.toDouble() / (1024.0 * 1024.0 * 1024.0))

        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volPct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).toInt().coerceIn(0, 100)

        val brightnessRaw = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        } catch (_: Exception) {
            128
        }
        val brightnessPct = ((brightnessRaw.coerceIn(0, 255) / 255f) * 100f).toInt()

        val modelLabel = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Android Device" }

        return DeviceTelemetry(
            batteryLevel = batteryPct,
            isCharging = isCharging,
            networkStatus = netLabel,
            isOnline = isOnline,
            availableStorageGb = availGb,
            totalStorageGb = totalGb,
            mediaVolumePercent = volPct,
            screenBrightnessPercent = brightnessPct,
            isFlashlightOn = flashlightOn,
            isDeviceLocked = keyguardManager.isKeyguardLocked,
            deviceModelLabel = modelLabel
        )
    }

    fun getDeviceInfoSummary(): String {
        val t = refreshTelemetry()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val ramStr = if (am != null) {
            am.getMemoryInfo(memInfo)
            val totalRamGb = memInfo.totalMem.toDouble() / (1024.0 * 1024.0 * 1024.0)
            String.format(Locale.US, "%.1f GB RAM", totalRamGb)
        } else "RAM unavailable"
        return "${t.deviceModelLabel} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • $ramStr • " +
            String.format(Locale.US, "%.1f/%.1f GB storage • Battery %d%%", t.availableStorageGb, t.totalStorageGb, t.batteryLevel)
    }

    fun isDeviceLocked(): Boolean = keyguardManager.isKeyguardLocked

    fun isDeviceAdminActive(): Boolean {
        return try {
            devicePolicyManager?.isAdminActive(adminComponent) == true
        } catch (_: Exception) {
            false
        }
    }

    fun createActivateDeviceAdminIntent(): Intent {
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Optional fallback so Humera can lock your screen by voice if Accessibility lock is unavailable. Humera only requests force-lock permission."
            )
        }
    }

    fun deactivateDeviceAdmin(): Boolean {
        return try {
            if (isDeviceAdminActive()) {
                devicePolicyManager?.removeActiveAdmin(adminComponent)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Supported Android screen lock:
     * 1. Preferred: AccessibilityService.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) on API 28+.
     * 2. Optional fallback: DevicePolicyManager.lockNow() ONLY when user explicitly activated Device Admin.
     * 3. Otherwise: returns an honest failure with exact Settings guidance (never fakes success).
     */
    fun lockDevice(accessibilityController: AccessibilityController): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && accessibilityController.isConnected()) {
            val (ok, note) = accessibilityController.lockScreenGlobal()
            if (ok) {
                refreshTelemetry()
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.DEVICE_LOCK_RESULT,
                    "Locked device via Accessibility GLOBAL_ACTION_LOCK_SCREEN",
                    metadata = mapOf("method" to "accessibility", "keyguardLocked" to isDeviceLocked().toString())
                )
                return true to "Phone locked via Android Accessibility Service."
            }
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.DEVICE_LOCK_RESULT,
                "Accessibility lock attempt did not lock ($note); checking optional Device Admin fallback"
            )
        }

        if (isDeviceAdminActive()) {
            return try {
                devicePolicyManager?.lockNow()
                refreshTelemetry()
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.DEVICE_LOCK_RESULT,
                    "Locked device via optional DevicePolicyManager.lockNow()",
                    metadata = mapOf("method" to "device_admin", "keyguardLocked" to isDeviceLocked().toString())
                )
                true to "Phone locked via optional Device Admin lock."
            } catch (e: SecurityException) {
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.DEVICE_LOCK_RESULT,
                    "Device Admin lock denied: ${e.localizedMessage}"
                )
                false to "Device Admin lock permission was revoked or denied by Android."
            }
        }

        val guidance = "Cannot lock phone yet. Enable Humera Accessibility Service (recommended) or optional Device Admin Lock in Settings -> Screen Vision & Device Lock."
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.DEVICE_LOCK_RESULT,
            "Phone lock unavailable: neither Accessibility Service nor optional Device Admin is active"
        )
        return false to guidance
    }

    /**
     * Launches MainActivity to invoke Android's native `KeyguardManager.requestDismissKeyguard(...)`.
     * Android itself handles PIN, pattern, password, or biometric verification.
     */
    fun launchNativeUnlockPrompt(): Pair<Boolean, String> {
        if (!isDeviceLocked()) {
            return true to "Your phone is already unlocked."
        }
        return try {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(HumeraForegroundService.EXTRA_REQUEST_UNLOCK, true)
            }
            context.startActivity(intent)
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.KEYGUARD_UNLOCK_EVENT,
                "Launched MainActivity for native KeyguardManager.requestDismissKeyguard()"
            )
            true to "Opened Android unlock prompt. Authenticate with your PIN, pattern, or biometrics."
        } catch (e: Exception) {
            false to "Unable to open Android unlock prompt from background (${e.localizedMessage ?: "OS restriction"}). Please unlock your device directly."
        }
    }

    fun getCurrentTimeDateSummary(nowMs: Long = System.currentTimeMillis()): String {
        val date = Date(nowMs)
        val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        val dateFmt = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault())
        return "It is ${timeFmt.format(date)} on ${dateFmt.format(date)}."
    }

    fun getNetworkStatusSummary(): String {
        val t = refreshTelemetry()
        return if (t.isOnline) {
            "Connected to the internet via ${t.networkStatus}."
        } else {
            "Your device is currently offline (no active internet connection)."
        }
    }

    fun setMediaVolumePercent(percent: Int): String {
        val clamped = percent.coerceIn(0, 100)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetIndex = ((clamped / 100f) * maxVol).toInt().coerceIn(0, maxVol)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, AudioManager.FLAG_SHOW_UI)
        refreshTelemetry()
        return "Media volume set to $clamped%."
    }

    /**
     * Adjusts screen brightness ONLY if Android WRITE_SETTINGS permission is granted;
     * otherwise opens Android Display Settings instead of faking a toggle.
     */
    fun setScreenBrightnessIfPermitted(percent: Int): Pair<Boolean, String> {
        val clamped = percent.coerceIn(5, 100)
        return if (Settings.System.canWrite(context)) {
            try {
                val value = ((clamped / 100f) * 255f).toInt().coerceIn(10, 255)
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
                refreshTelemetry()
                true to "Screen brightness set to $clamped%."
            } catch (e: Exception) {
                openDisplaySettings()
                false to "Unable to write system brightness (${e.localizedMessage}); opened Display Settings."
            }
        } else {
            openDisplaySettings()
            false to "Modify System Settings permission is not granted. Opened Android Display Settings for manual adjustment."
        }
    }

    fun toggleFlashlight(desiredState: Boolean? = null): String {
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "No camera flash hardware detected on this device."

            val next = desiredState ?: !flashlightOn
            cameraManager.setTorchMode(cameraId, next)
            flashlightOn = next
            refreshTelemetry()
            if (next) "Flashlight turned on." else "Flashlight turned off."
        } catch (e: Exception) {
            Log.e(TAG, "Flashlight toggle failed", e)
            "Unable to toggle flashlight: ${e.localizedMessage ?: "hardware busy or unavailable"}"
        }
    }

    fun controlMediaPlayback(keyCode: Int): String {
        return try {
            val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            audioManager.dispatchMediaKeyEvent(down)
            audioManager.dispatchMediaKeyEvent(up)
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "Toggled media play/pause."
                KeyEvent.KEYCODE_MEDIA_NEXT -> "Skipped to next track."
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "Returned to previous track."
                else -> "Sent media control command."
            }
        } catch (e: Exception) {
            "Media control unavailable: ${e.localizedMessage}"
        }
    }

    fun openWebSearch(query: String): String {
        return try {
            val encoded = Uri.encode(query)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened web search for \"$query\"."
        } catch (e: Exception) {
            "Could not launch web browser: ${e.localizedMessage}"
        }
    }

    fun openDialerWithNumber(numberOrName: String): String {
        return try {
            val cleanNumber = numberOrName.filter { it.isDigit() || it == '+' }
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$cleanNumber")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened phone dialer for $numberOrName (user confirmation required to place call)."
        } catch (e: Exception) {
            "Could not open dialer: ${e.localizedMessage}"
        }
    }

    fun openSmsDraft(recipient: String, messageBody: String): String {
        return try {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(recipient)}")).apply {
                putExtra("sms_body", messageBody)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Prepared message draft for $recipient. Review and tap send."
        } catch (e: Exception) {
            "Could not open messaging app: ${e.localizedMessage}"
        }
    }

    fun openSettingsScreen(action: String, fallbackAction: String = Settings.ACTION_SETTINGS): Boolean {
        return try {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            try {
                context.startActivity(Intent(fallbackAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun openWifiSettings() = openSettingsScreen(Settings.ACTION_WIFI_SETTINGS)
    fun openBluetoothSettings() = openSettingsScreen(Settings.ACTION_BLUETOOTH_SETTINGS)
    fun openDisplaySettings() = openSettingsScreen(Settings.ACTION_DISPLAY_SETTINGS)
    fun openSoundSettings() = openSettingsScreen(Settings.ACTION_SOUND_SETTINGS)
    fun openLocationSettings() = openSettingsScreen(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    fun openAllAppsSettings() = openSettingsScreen(Settings.ACTION_APPLICATION_SETTINGS)
    fun openAccessibilitySettings() = openSettingsScreen(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    fun openNotificationListenerSettings() = openSettingsScreen(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    fun openBatteryOptimizationSettings() = openSettingsScreen(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    fun openDefaultAssistantSettings() = openSettingsScreen(Settings.ACTION_VOICE_INPUT_SETTINGS)

    fun openAppNotificationSettings(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            } catch (_: Exception) {
                openSettingsScreen(Settings.ACTION_SETTINGS)
            }
        } else {
            openAppDetailsSettings()
        }
    }

    fun openOverlayPermissionSettings(): Boolean {
        return try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            openSettingsScreen(Settings.ACTION_SETTINGS)
        }
    }

    fun openAppDetailsSettings(packageName: String = context.packageName): Boolean {
        return try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun release() {
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }
}
