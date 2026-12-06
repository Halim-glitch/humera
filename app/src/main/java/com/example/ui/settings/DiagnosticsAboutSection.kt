package com.example.ui.settings

import android.os.Build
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.ai.provider.AiProviderType
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.HumeraSettings
import com.example.ui.components.HumeraGlassCard
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.DeepGlassSurface
import com.example.ui.theme.GlassBorderCyan
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite

@Composable
fun DiagnosticsAboutSection(
    settings: HumeraSettings,
    telemetry: DeviceTelemetry,
    healthyKeyCount: Int,
    totalKeyCount: Int,
    totalTokensUsed: Long,
    enrolledWakeTemplateCount: Int,
    isAccessibilityConnected: Boolean,
    isForegroundServiceRunning: Boolean,
    isWakeStandbyActive: Boolean,
    exportedDataJson: String?,
    onSetRetentionDays: (Int) -> Unit,
    onExportData: () -> Unit,
    onDismissExport: () -> Unit,
    onClearAllLocalData: () -> Unit
) {
    var showClearAllConfirm by remember { mutableStateOf(false) }
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val retentionOptions = listOf(7 to "7 Days", 30 to "30 Days", 90 to "90 Days", 0 to "Keep All")
    val provider = AiProviderType.fromId(settings.selectedProvider)

    HumeraGlassCard(borderColor = GlassBorderCyan) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Build, contentDescription = null, tint = NeonCyan)
            Spacer(Modifier.width(8.dp))
            Text("DIAGNOSTICS & DATA PORTABILITY", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
        }
        Spacer(Modifier.height(10.dp))

        DiagnosticRow("Architecture", "Zero-Firebase Native Kotlin + Room v2")
        DiagnosticRow("Active AI Engine", "${provider.displayName} • ${settings.selectedModel}")
        DiagnosticRow("API Key Vault", "$healthyKeyCount healthy / $totalKeyCount stored (AES-256-GCM)")
        DiagnosticRow("Token Usage", "$totalTokensUsed total tokens logged")
        DiagnosticRow("Network", if (telemetry.isOnline) "Online (${telemetry.networkStatus})" else "Offline (Local Commands Active)")
        DiagnosticRow("Offline Wake-Word", "$enrolledWakeTemplateCount local DSP voice sample(s) • ${if (isWakeStandbyActive) "ACTIVE" else "STANDBY"}")
        DiagnosticRow("Accessibility", if (isAccessibilityConnected) "Connected" else "Not Enabled")
        DiagnosticRow("Foreground Service", if (isForegroundServiceRunning) "Running" else "Stopped")
        DiagnosticRow("Device", "${telemetry.deviceModelLabel} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")

        Spacer(Modifier.height(12.dp))
        Text("DATA RETENTION POLICY", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            retentionOptions.forEach { (days, label) ->
                val selected = settings.dataRetentionDays == days
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) NeonCyan.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.8f))
                        .border(1.dp, if (selected) NeonCyan else GlassBorderSubtle, RoundedCornerShape(50))
                        .clickable { onSetRetentionDays(days) }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) NeonCyan else StarlightWhite
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onExportData,
            modifier = Modifier.fillMaxWidth().testTag("export_local_data_button")
        ) {
            Icon(Icons.Default.Download, contentDescription = null)
            Spacer(Modifier.width(6.dp))
            Text("Export Safe Local Data (Excludes API Keys)")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { showClearAllConfirm = true },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCrimson),
            modifier = Modifier.fillMaxWidth().testTag("clear_all_local_data_button")
        ) {
            Text("Clear All Local Data & Reset Vault")
        }

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Info, contentDescription = null, tint = SolarGold)
            Spacer(Modifier.width(8.dp))
            Text("ABOUT HUMERA AI", style = MaterialTheme.typography.labelSmall, color = SolarGold)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "HUMERA AI v1.0 • Privacy-first Jarvis-style Android assistant. Uses Android Keystore encryption, Room migrations, offline acoustic wake-word DSP, and direct HTTPS AI APIs with zero Firebase dependencies.",
            style = MaterialTheme.typography.bodyMedium,
            color = MutedSlate
        )
    }

    if (showClearAllConfirm) {
        AlertDialog(
            onDismissRequest = { showClearAllConfirm = false },
            containerColor = DeepGlassSurface,
            titleContentColor = StarlightWhite,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Wipe All Local Data?") },
            text = {
                Text("This permanently clears all conversation history, saved memories, automation logs, token logs, encrypted API keys, enrolled offline wake-word voice templates, and preferences.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearAllConfirm = false
                        onClearAllLocalData()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AlertCrimson, contentColor = StarlightWhite)
                ) {
                    Text("Wipe Everything")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (!exportedDataJson.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = onDismissExport,
            containerColor = DeepGlassSurface,
            titleContentColor = HoloMint,
            textContentColor = StarlightWhite,
            title = { Text("Safe Local Data Export (JSON)") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = "API keys and sensitive secrets are strictly excluded.",
                        style = MaterialTheme.typography.labelSmall,
                        color = HoloMint
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = exportedDataJson.take(3500),
                        style = MaterialTheme.typography.bodySmall,
                        color = StarlightWhite
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(exportedDataJson))
                        onDismissExport()
                    }
                ) {
                    Text("Copy JSON")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissExport) { Text("Close") }
            }
        )
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = StarlightWhite
        )
    }
}
