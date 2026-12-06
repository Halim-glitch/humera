package com.example.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.domain.models.HumeraSettings
import com.example.ui.components.HumeraGlassCard
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.ElectricBlue
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import com.example.voice.audio.WakeWordEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackgroundAssistantSection(
    isForegroundServiceRunning: Boolean,
    isServicePaused: Boolean,
    isWakeStandbyActive: Boolean,
    isMicrophoneActiveInBackground: Boolean,
    isBubbleVisible: Boolean,
    hasNotificationPermission: Boolean,
    foregroundServiceTypeLabel: String,
    lastWakeEventAtMs: Long?,
    lastWakeConfidence: Float,
    lastBackgroundError: String?,
    onEnableBackgroundHumera: () -> Unit,
    onPauseBackground: () -> Unit,
    onResumeBackground: () -> Unit,
    onStopBackground: () -> Unit,
    onDisableFloatingOrb: () -> Unit
) {
    val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    val lastWakeStr = if (lastWakeEventAtMs != null) {
        "${timeFmt.format(Date(lastWakeEventAtMs))} (${(lastWakeConfidence * 100).toInt()}%)"
    } else {
        "None yet"
    }

    HumeraGlassCard(
        borderColor = if (isForegroundServiceRunning) HoloMint.copy(alpha = 0.65f) else NeonCyan.copy(alpha = 0.45f),
        modifier = Modifier.testTag("background_assistant_section")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Bolt, contentDescription = null, tint = if (isForegroundServiceRunning) HoloMint else NeonCyan)
                Spacer(Modifier.width(8.dp))
                Text("BACKGROUND ASSISTANT", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            Text(
                text = when {
                    isForegroundServiceRunning && isServicePaused -> "PAUSED"
                    isForegroundServiceRunning -> "ACTIVE"
                    else -> "STOPPED"
                },
                style = MaterialTheme.typography.labelMedium,
                color = when {
                    isForegroundServiceRunning && isServicePaused -> AmberWarning
                    isForegroundServiceRunning -> HoloMint
                    else -> MutedSlate
                }
            )
        }

        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onEnableBackgroundHumera,
            colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("enable_background_humera_settings_button")
        ) {
            Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("ENABLE BACKGROUND HUMERA", fontWeight = FontWeight.Bold)
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = if (isServicePaused) onResumeBackground else onPauseBackground,
                enabled = isForegroundServiceRunning,
                modifier = Modifier.weight(1f).testTag("background_pause_resume_button")
            ) {
                Icon(
                    imageVector = if (isServicePaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(if (isServicePaused) "Resume" else "Pause", style = MaterialTheme.typography.labelSmall)
            }
            OutlinedButton(
                onClick = onStopBackground,
                enabled = isForegroundServiceRunning,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                modifier = Modifier.weight(1f).testTag("background_stop_button")
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Stop", style = MaterialTheme.typography.labelSmall)
            }
            if (isBubbleVisible) {
                OutlinedButton(
                    onClick = onDisableFloatingOrb,
                    modifier = Modifier.testTag("background_hide_orb_button")
                ) {
                    Text("Hide Orb", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ObsidianVoid.copy(alpha = 0.78f))
                .border(1.dp, GlassBorderSubtle, RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            StatusMetricRow("Foreground Service", if (isForegroundServiceRunning) "Running ($foregroundServiceTypeLabel)" else "Stopped", isForegroundServiceRunning)
            StatusMetricRow("Wake-Word Detector", if (isWakeStandbyActive) "Listening locally" else "Standby off", isWakeStandbyActive)
            StatusMetricRow("Background Microphone", if (isMicrophoneActiveInBackground) "Active (Foreground)" else "Idle / Off", isMicrophoneActiveInBackground)
            StatusMetricRow("Floating Humera Orb", if (isBubbleVisible) "Visible over apps" else "Hidden", isBubbleVisible)
            StatusMetricRow("Notification Permission", if (hasNotificationPermission) "Granted" else "Not granted", hasNotificationPermission)
            StatusMetricRow("Last Wake Event", lastWakeStr, lastWakeEventAtMs != null)
        }

        if (!lastBackgroundError.isNullOrBlank()) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AlertCrimson.copy(alpha = 0.14f))
                    .border(1.dp, AlertCrimson.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Text(
                    text = "Last Background Error: $lastBackgroundError",
                    style = MaterialTheme.typography.bodySmall,
                    color = AlertCrimson
                )
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Background Humera runs with a visible ongoing notification and can execute voice commands without opening the app UI. Android stops all services if you manually Force Stop the app.",
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
    }
}

@Composable
fun WakeWordCalibrationSection(
    settings: HumeraSettings,
    isWakeStandbyActive: Boolean,
    wakeStatusMessage: String,
    enrolledWakeTemplateCount: Int,
    wakeNoiseFloorRms: Float,
    isEnrollingWakeWord: Boolean,
    isTestingWakeWord: Boolean,
    wakeEnrollmentBanner: String?,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onToggleVoiceActivation: (Boolean) -> Unit,
    onEnrollWakeWordSample: () -> Unit,
    onTestWakeWordSample: () -> Unit,
    onClearWakeTemplates: () -> Unit
) {
    val wakePhrases = WakeWordEngine.SUPPORTED_WAKE_PHRASES

    HumeraGlassCard(
        borderColor = NeonCyan.copy(alpha = 0.45f),
        modifier = Modifier.testTag("wake_word_calibration_section")
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.RecordVoiceOver, contentDescription = null, tint = NeonCyan)
            Spacer(Modifier.width(8.dp))
            Text("WAKE WORD & CALIBRATION", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
        }
        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text("Offline Foreground Wake-Word Standby", style = MaterialTheme.typography.titleMedium, color = StarlightWhite)
                Text(
                    text = if (isWakeStandbyActive) {
                        "100% local AudioRecord DSP listening for \"${settings.wakePhrase}\" ($wakeStatusMessage)"
                    } else {
                        "Runs locally inside the foreground microphone service. Stops if force-stopped by Android."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = settings.voiceActivationEnabled,
                onCheckedChange = onToggleVoiceActivation,
                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan),
                modifier = Modifier.testTag("toggle_wake_word_standby")
            )
        }

        Spacer(Modifier.height(10.dp))
        Text("SELECT WAKE PHRASE", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            wakePhrases.forEach { phrase ->
                val selected = settings.wakePhrase == phrase
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) NeonCyan.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.8f))
                        .border(1.dp, if (selected) NeonCyan else GlassBorderSubtle, RoundedCornerShape(50))
                        .clickable { onUpdateSettings { it.copy(wakePhrase = phrase) } }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(phrase, style = MaterialTheme.typography.labelSmall, color = if (selected) NeonCyan else StarlightWhite)
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onEnrollWakeWordSample,
                enabled = !isEnrollingWakeWord && !isTestingWakeWord,
                colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
                modifier = Modifier.weight(1f).testTag("enroll_wake_word_button")
            ) {
                if (isEnrollingWakeWord) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ObsidianVoid)
                    Spacer(Modifier.width(6.dp))
                    Text("Recording 1.6s...")
                } else {
                    Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Enroll Sample ($enrolledWakeTemplateCount)")
                }
            }
            OutlinedButton(
                onClick = onTestWakeWordSample,
                enabled = !isEnrollingWakeWord && !isTestingWakeWord && enrolledWakeTemplateCount > 0,
                modifier = Modifier.testTag("test_wake_word_button")
            ) {
                if (isTestingWakeWord) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = NeonCyan)
                } else {
                    Text("Test Phrase", style = MaterialTheme.typography.labelSmall)
                }
            }
            if (enrolledWakeTemplateCount > 0) {
                OutlinedButton(
                    onClick = onClearWakeTemplates,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
                    modifier = Modifier.testTag("clear_wake_templates_button")
                ) {
                    Text("Clear", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        if (!wakeEnrollmentBanner.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(wakeEnrollmentBanner, style = MaterialTheme.typography.bodySmall, color = SolarGold)
        }

        Spacer(Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Wake Sensitivity", style = MaterialTheme.typography.bodyMedium, color = StarlightWhite)
            Text(
                text = "${(settings.wakeSensitivity * 100).toInt()}% • Noise floor: ${String.format("%.3f", wakeNoiseFloorRms)}",
                style = MaterialTheme.typography.labelSmall,
                color = NeonCyan
            )
        }
        Slider(
            value = settings.wakeSensitivity.coerceIn(0.3f, 1.0f),
            onValueChange = { v -> onUpdateSettings { it.copy(wakeSensitivity = v) } },
            valueRange = 0.3f..1.0f,
            colors = SliderDefaults.colors(
                thumbColor = NeonCyan,
                activeTrackColor = ElectricBlue,
                inactiveTrackColor = ObsidianVoid
            )
        )

        WakeToggleRow(
            title = "Continuous Hands-Free Conversation",
            subtitle = "Automatically resume listening right after Humera finishes speaking",
            checked = settings.continuousConversationEnabled,
            onCheckedChange = { c -> onUpdateSettings { it.copy(continuousConversationEnabled = c) } }
        )
        WakeToggleRow(
            title = "Instant Barge-In Interrupt",
            subtitle = "Stop TTS immediately when you tap the core or speak a new command",
            checked = settings.interruptModeEnabled,
            onCheckedChange = { c -> onUpdateSettings { it.copy(interruptModeEnabled = c) } }
        )
        WakeToggleRow(
            title = "Ambient Noise Filtering",
            subtitle = "Adaptive noise floor tracking reduces false triggers",
            checked = settings.noiseSuppressionEnabled,
            onCheckedChange = { c -> onUpdateSettings { it.copy(noiseSuppressionEnabled = c) } }
        )

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Honest DSP Note: Enroll 2–3 clear samples of your voice for best accuracy. On-device acoustic DSP works well near the phone, though far-field accuracy in loud rooms is lower than dedicated neural TFLite/ONNX KWS models.",
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
    }
}

@Composable
private fun StatusMetricRow(label: String, value: String, healthy: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MutedSlate)
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = if (healthy) HoloMint else StarlightWhite
        )
    }
}

@Composable
private fun WakeToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = StarlightWhite)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan)
        )
    }
}
