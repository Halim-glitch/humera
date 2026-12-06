package com.example.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.domain.models.FusedScreenSnapshot
import com.example.domain.models.HumeraSettings
import com.example.domain.models.ScreenContext
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.ScreenVisionStatus
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.StatusPillBadge
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.StarlightWhite

/**
 * Dedicated Settings section for:
 * - 4-Layer Screen Vision & Adaptive Monitoring controls
 * - AI Screenshot Processing privacy gate
 * - Supported Phone Lock setup (Accessibility Service primary + optional Device Admin fallback)
 * - Lock-Screen Assistant mode with honest Android 14+ / OEM disclosures
 * - Live Screen Context Diagnostics summary
 */
@Composable
fun ScreenVisionSettingsSection(
    settings: HumeraSettings,
    screenVisionStatus: ScreenVisionStatus,
    fusedScreenSnapshot: FusedScreenSnapshot?,
    latestScreenContext: ScreenContext?,
    isAccessibilityConnected: Boolean,
    isScreenProjectionActive: Boolean,
    isDeviceAdminLockActive: Boolean,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onRequestScreenVision: () -> Unit,
    onPauseScreenVision: () -> Unit,
    onResumeScreenVision: () -> Unit,
    onStopScreenVision: () -> Unit,
    onToggleLiveScreenVision: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestActivateDeviceAdmin: () -> Unit,
    onDeactivateDeviceAdmin: () -> Unit
) {
    val visionColor = when (screenVisionStatus.state) {
        ScreenVisionState.ACTIVE -> HoloMint
        ScreenVisionState.PAUSED -> AmberWarning
        ScreenVisionState.OFF -> MutedSlate
    }

    HumeraGlassCard(
        borderColor = GlassBorderCyan.copy(alpha = 0.6f),
        modifier = Modifier.testTag("screen_vision_settings_section")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Visibility, contentDescription = null, tint = NeonCyan)
                Spacer(Modifier.width(8.dp))
                Text("SCREEN VISION & DEVICE LOCK", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            StatusPillBadge(
                label = screenVisionStatus.state.label,
                dotColor = visionColor
            )
        }

        Spacer(Modifier.height(8.dp))

        VisionToggleRow(
            title = "Screen Understanding",
            subtitle = "Use Accessibility UI tree + visual screen fusion for voice automation and Q&A",
            checked = settings.screenVisionEnabled,
            testTag = "toggle_screen_vision_enabled",
            onCheckedChange = { c -> onUpdateSettings { it.copy(screenVisionEnabled = c) } }
        )

        VisionToggleRow(
            title = "Allow AI Screenshot Processing",
            subtitle = "Send on-demand screen captures to your configured AI model when Accessibility labels are missing. Turn off for Layer A Accessibility-only mode.",
            checked = settings.allowAiScreenshotProcessing,
            testTag = "toggle_allow_ai_screenshot",
            onCheckedChange = { c -> onUpdateSettings { it.copy(allowAiScreenshotProcessing = c) } }
        )

        VisionToggleRow(
            title = "Live Screen Vision Session",
            subtitle = "Keep MediaProjection ready for instant visual inspection while capture is active",
            checked = settings.liveScreenVisionEnabled,
            testTag = "toggle_live_screen_vision",
            onCheckedChange = onToggleLiveScreenVision
        )

        VisionToggleRow(
            title = "Adaptive Frame Monitoring",
            subtitle = "Skip identical frames and auto-pause capture when screen turns off to save battery",
            checked = settings.adaptiveScreenMonitoring,
            testTag = "toggle_adaptive_screen_monitoring",
            onCheckedChange = { c -> onUpdateSettings { it.copy(adaptiveScreenMonitoring = c) } }
        )

        Spacer(Modifier.height(8.dp))

        // Screen Capture Action Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!isScreenProjectionActive) {
                Button(
                    onClick = onRequestScreenVision,
                    colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_start_screen_vision")
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Start Screen Vision")
                }
            } else {
                if (screenVisionStatus.state == ScreenVisionState.PAUSED) {
                    Button(
                        onClick = onResumeScreenVision,
                        colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_resume_screen_vision")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Resume")
                    }
                } else {
                    OutlinedButton(
                        onClick = onPauseScreenVision,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("settings_pause_screen_vision")
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Pause")
                    }
                }
                OutlinedButton(
                    onClick = onStopScreenVision,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_stop_screen_vision")
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stop")
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Screen Context Diagnostics Box
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ObsidianVoid.copy(alpha = 0.78f))
                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text("SCREEN CONTEXT DIAGNOSTICS", style = MaterialTheme.typography.labelSmall, color = ElectricBlue)
            val activeApp = fusedScreenSnapshot?.applicationName?.ifBlank { fusedScreenSnapshot.packageName }
                ?: latestScreenContext?.applicationName?.ifBlank { latestScreenContext.packageName }
                ?: "Waiting for Accessibility context"
            val elementCount = latestScreenContext?.interactiveElements?.size ?: 0
            val visualCount = fusedScreenSnapshot?.visualElements?.size ?: 0
            Text(
                text = "Active App: $activeApp",
                style = MaterialTheme.typography.bodySmall,
                color = StarlightWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "Layer A Controls: $elementCount • Layer B Visual Elements: $visualCount • Keyboard: ${if (latestScreenContext?.isKeyboardVisible == true) "Visible" else "Hidden"}",
                style = MaterialTheme.typography.labelSmall,
                color = MutedSlate
            )
            Text(
                text = "Frames: ${screenVisionStatus.framesCapturedCount} captured • ${screenVisionStatus.skippedIdenticalFramesCount} skipped • Interval: ${screenVisionStatus.adaptiveIntervalMs}ms",
                style = MaterialTheme.typography.labelSmall,
                color = MutedSlate
            )
            if (fusedScreenSnapshot?.isProtectedWindow == true || latestScreenContext?.redactedSensitiveFields == true) {
                Text(
                    text = "Privacy Guard Active: Sensitive / FLAG_SECURE fields are automatically redacted.",
                    style = MaterialTheme.typography.labelSmall,
                    color = HoloMint
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Voice Phone Lock & Lock-Screen Assistant Controls
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = PlasmaViolet, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("PHONE LOCK & LOCK-SCREEN ASSISTANT", style = MaterialTheme.typography.labelLarge, color = PlasmaViolet)
        }
        Spacer(Modifier.height(8.dp))

        // Lock Methods Status Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusPillBadge(
                label = if (isAccessibilityConnected) "ACCESSIBILITY LOCK READY" else "ACCESSIBILITY OFF",
                dotColor = if (isAccessibilityConnected) HoloMint else AmberWarning
            )
            StatusPillBadge(
                label = if (isDeviceAdminLockActive) "DEVICE ADMIN ACTIVE" else "DEVICE ADMIN OFF",
                dotColor = if (isDeviceAdminLockActive) HoloMint else MutedSlate
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!isAccessibilityConnected) {
                OutlinedButton(
                    onClick = onOpenAccessibilitySettings,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_open_accessibility_lock")
                ) {
                    Icon(Icons.Default.AccessibilityNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Enable Accessibility")
                }
            }
            if (isDeviceAdminLockActive) {
                OutlinedButton(
                    onClick = onDeactivateDeviceAdmin,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_deactivate_device_admin")
                ) {
                    Text("Deactivate Admin Lock")
                }
            } else {
                OutlinedButton(
                    onClick = onRequestActivateDeviceAdmin,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("settings_activate_device_admin")
                ) {
                    Icon(Icons.Default.Shield, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Optional Admin Lock")
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        VisionToggleRow(
            title = "Lock-Screen Assistant Mode",
            subtitle = "Keep background wake-word standby available while screen is locked (subject to Android 14+ & OEM battery policies). Unlocking always requires your PIN, pattern, or biometrics.",
            checked = settings.lockScreenAssistantEnabled,
            testTag = "toggle_lock_screen_assistant",
            onCheckedChange = { c -> onUpdateSettings { it.copy(lockScreenAssistantEnabled = c) } }
        )
    }
}

@Composable
private fun VisionToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan),
            modifier = Modifier.testTag(testTag)
        )
    }
}
