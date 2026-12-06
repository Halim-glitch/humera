package com.example.automation.planner

import android.view.KeyEvent
import com.example.device.DeviceControlManager
import com.example.device.InstalledAppManager
import com.example.domain.models.InstalledAppInfo

data class OfflineCommandResult(
    val handled: Boolean,
    val message: String,
    val languageTag: String = "EN"
)

/**
 * Genuine 100% local/offline command interpreter supporting English, Hindi, Hinglish, and Bengali
 * device controls without requiring internet or cloud AI reasoning.
 */
object OfflineCommandRouter {

    fun tryExecuteOffline(
        rawInput: String,
        deviceControl: DeviceControlManager,
        appManager: InstalledAppManager,
        installedApps: List<InstalledAppInfo>,
        aliases: Map<String, String>,
        onOpenCamera: () -> Unit,
        isLocalOnlyMode: Boolean
    ): OfflineCommandResult {
        val input = rawInput.trim()
        val lower = input.lowercase()
        val langTag = detectLanguageTag(input)

        val numberMatch = Regex("\\b(\\d{1,3})\\b").find(lower)?.groupValues?.get(1)?.toIntOrNull()

        return when {
            lower.contains("battery") || lower.contains("बैटरी") || lower.contains("ব্যাটারি") -> {
                val t = deviceControl.refreshTelemetry()
                val msg = "Battery is at ${t.batteryLevel}% (${if (t.isCharging) "charging" else "on battery"})."
                OfflineCommandResult(true, msg, langTag)
            }
            lower.contains("storage") || lower.contains("memory space") || lower.contains("स्टोरेज") -> {
                val t = deviceControl.refreshTelemetry()
                val msg = String.format("Available storage: %.1f GB free of %.1f GB.", t.availableStorageGb, t.totalStorageGb)
                OfflineCommandResult(true, msg, langTag)
            }
            lower.contains("device info") || lower.contains("phone info") || lower.contains("about phone") -> {
                OfflineCommandResult(true, deviceControl.getDeviceInfoSummary(), langTag)
            }
            lower.contains("flashlight") || lower.contains("torch") || lower.contains("टॉर्च") || lower.contains("টর্চ") -> {
                val desired = when {
                    lower.contains("on") || lower.contains("jalao") || lower.contains("चालू") || lower.contains("অন") -> true
                    lower.contains("off") || lower.contains("band") || lower.contains("बंद") || lower.contains("অফ") -> false
                    else -> null
                }
                OfflineCommandResult(true, deviceControl.toggleFlashlight(desired), langTag)
            }
            lower.contains("volume") || lower.contains("आवाज़") || lower.contains("ভলিউম") -> {
                val targetPct = when {
                    numberMatch != null -> numberMatch.coerceIn(0, 100)
                    lower.contains("mute") || lower.contains("zero") || lower.contains("silent") -> 0
                    lower.contains("max") || lower.contains("full") -> 100
                    lower.contains("up") || lower.contains("increase") || lower.contains("badhao") ->
                        (deviceControl.refreshTelemetry().mediaVolumePercent + 15).coerceAtMost(100)
                    lower.contains("down") || lower.contains("decrease") || lower.contains("kam") ->
                        (deviceControl.refreshTelemetry().mediaVolumePercent - 15).coerceAtLeast(0)
                    else -> 50
                }
                OfflineCommandResult(true, deviceControl.setMediaVolumePercent(targetPct), langTag)
            }
            lower.contains("brightness") || lower.contains("चमक") -> {
                val targetPct = (numberMatch ?: 60).coerceIn(5, 100)
                val (_, note) = deviceControl.setScreenBrightnessIfPermitted(targetPct)
                OfflineCommandResult(true, note, langTag)
            }
            lower.contains("next song") || lower.contains("next track") -> {
                OfflineCommandResult(true, deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_NEXT), langTag)
            }
            lower.contains("previous song") || lower.contains("previous track") -> {
                OfflineCommandResult(true, deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_PREVIOUS), langTag)
            }
            lower.contains("play music") || lower.contains("pause music") || lower == "pause" || lower == "play" -> {
                OfflineCommandResult(true, deviceControl.controlMediaPlayback(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE), langTag)
            }
            lower.contains("wi-fi") || lower.contains("wifi") -> {
                deviceControl.openWifiSettings()
                OfflineCommandResult(true, "Opened Android Wi-Fi settings.", langTag)
            }
            lower.contains("bluetooth") -> {
                deviceControl.openBluetoothSettings()
                OfflineCommandResult(true, "Opened Android Bluetooth settings.", langTag)
            }
            lower.contains("display setting") -> {
                deviceControl.openDisplaySettings()
                OfflineCommandResult(true, "Opened Display settings.", langTag)
            }
            lower.contains("sound setting") -> {
                deviceControl.openSoundSettings()
                OfflineCommandResult(true, "Opened Sound settings.", langTag)
            }
            lower.contains("location setting") -> {
                deviceControl.openLocationSettings()
                OfflineCommandResult(true, "Opened Location settings.", langTag)
            }
            lower.contains("notification setting") -> {
                deviceControl.openAppNotificationSettings()
                OfflineCommandResult(true, "Opened Notification settings.", langTag)
            }
            lower.contains("app setting") -> {
                deviceControl.openAllAppsSettings()
                OfflineCommandResult(true, "Opened Application settings.", langTag)
            }
            lower.contains("camera") || lower.contains("कैमरा") -> {
                onOpenCamera()
                OfflineCommandResult(true, "Opened Humera Camera interface.", langTag)
            }
            lower.startsWith("search app ") || lower.startsWith("find app ") -> {
                val query = input.substringAfter("app ", "").trim()
                val matches = appManager.searchInstalledApps(query, installedApps, aliases)
                val msg = if (matches.isEmpty()) {
                    "No installed launchable apps matched \"$query\"."
                } else {
                    "Found apps: " + matches.take(6).joinToString(", ") { it.appName }
                }
                OfflineCommandResult(true, msg, langTag)
            }
            extractOpenAppTarget(input) != null -> {
                val target = extractOpenAppTarget(input)!!
                val match = appManager.findPackageByNameOrAlias(target, installedApps, aliases)
                val msg = if (match != null && appManager.launchApp(match.packageName)) {
                    "Launched ${match.appName}."
                } else {
                    "App \"$target\" was not found among installed launchable apps."
                }
                OfflineCommandResult(true, msg, langTag)
            }
            else -> {
                val honestMsg = if (isLocalOnlyMode) {
                    "Offline / Local-Only Mode is active. Local commands (battery, storage, device info, volume, flashlight, open apps, system settings) work offline; disable Local-Only Mode in Settings for cloud AI reasoning."
                } else {
                    "Humera is currently offline. Cloud AI reasoning requires internet access, while local commands (battery, storage, flashlight, volume, brightness, open apps, and Android settings) continue working offline."
                }
                OfflineCommandResult(false, honestMsg, langTag)
            }
        }
    }

    internal fun extractOpenAppTarget(raw: String): String? {
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        return when {
            lower.startsWith("open ") -> trimmed.substring(5).trim().takeIf { it.isNotEmpty() }
            lower.startsWith("launch ") -> trimmed.substring(7).trim().takeIf { it.isNotEmpty() }
            lower.endsWith(" kholo") -> trimmed.dropLast(6).trim().takeIf { it.isNotEmpty() }
            lower.endsWith(" खोलो") -> trimmed.dropLast(5).trim().takeIf { it.isNotEmpty() }
            lower.endsWith(" খোলো") -> trimmed.dropLast(5).trim().takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun detectLanguageTag(text: String): String = when {
        text.any { it in '\u0900'..'\u097F' } -> "HI"
        text.any { it in '\u0980'..'\u09FF' } -> "BN"
        else -> "EN"
    }
}
