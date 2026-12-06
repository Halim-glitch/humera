package com.example.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.domain.models.PermissionStatus
import com.example.domain.models.PermissionStatusItem
import com.example.domain.models.PermissionSummary
import com.example.ui.components.HumeraGlassCard
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.HoloMint
import com.example.ui.theme.MutedSlate
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.PlasmaViolet
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun PermissionCenterSection(
    permissions: List<PermissionStatusItem>,
    summary: PermissionSummary,
    onPermissionAction: (String) -> Unit,
    onVerifyAllPermissions: () -> Unit,
    onLaunchSetupWizard: () -> Unit
) {
    val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    HumeraGlassCard(borderColor = NeonCyan.copy(alpha = 0.45f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Security, contentDescription = null, tint = NeonCyan)
                Spacer(Modifier.width(8.dp))
                Text("PERMISSIONS CENTER", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            Text(
                text = "${summary.overallPercent}% Ready",
                style = MaterialTheme.typography.labelMedium,
                color = if (summary.backgroundReady) HoloMint else SolarGold
            )
        }

        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { summary.overallPercent / 100f },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(50)),
            color = if (summary.backgroundReady) HoloMint else NeonCyan,
            trackColor = ObsidianVoid
        )

        Spacer(Modifier.height(8.dp))
        Text(
            text = "Essential: ${summary.requiredGranted}/${summary.requiredTotal} granted • Optional: ${summary.optionalGranted}/${summary.optionalTotal} enabled • Background Ready: ${if (summary.backgroundReady) "YES" else "NEEDS ESSENTIAL PERMISSIONS"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onLaunchSetupWizard,
                colors = ButtonDefaults.buttonColors(containerColor = SolarGold, contentColor = ObsidianVoid),
                modifier = Modifier.weight(1f).testTag("launch_setup_wizard_button")
            ) {
                Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Guided Setup Wizard")
            }
            OutlinedButton(
                onClick = onVerifyAllPermissions,
                modifier = Modifier.testTag("verify_all_permissions_button")
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Verify all permissions", modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Verify All")
            }
        }

        Spacer(Modifier.height(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            permissions.forEach { perm ->
                val (statusColor, statusLabel) = when (perm.status) {
                    PermissionStatus.GRANTED -> HoloMint to "GRANTED"
                    PermissionStatus.NOT_GRANTED -> AlertCrimson to "NOT GRANTED"
                    PermissionStatus.NEEDS_SETUP -> AmberWarning to "NEEDS SETUP"
                    PermissionStatus.RESTRICTED -> PlasmaViolet to "RESTRICTED"
                    PermissionStatus.TEMPORARILY_UNAVAILABLE -> AmberWarning to "UNAVAILABLE"
                    PermissionStatus.REVOKED -> AlertCrimson to "REVOKED"
                    PermissionStatus.REQUIRES_USER_ACTION -> SolarGold to "ACTION NEEDED"
                }

                val icon = when (perm.id) {
                    "microphone" -> Icons.Default.Mic
                    "notifications", "notification_listener" -> Icons.Default.Notifications
                    "overlay" -> Icons.Default.BubbleChart
                    "accessibility" -> Icons.Default.AccessibilityNew
                    "camera" -> Icons.Default.CameraAlt
                    "screen_capture" -> Icons.Default.ScreenShare
                    "battery" -> Icons.Default.BatteryChargingFull
                    else -> Icons.Default.Security
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(ObsidianVoid.copy(alpha = 0.78f))
                        .border(
                            1.dp,
                            if (perm.status == PermissionStatus.GRANTED) HoloMint.copy(alpha = 0.35f) else GlassBorderSubtle,
                            RoundedCornerShape(14.dp)
                        )
                        .padding(12.dp)
                        .testTag("perm_card_${perm.id}")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(icon, contentDescription = null, tint = statusColor, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(perm.title, style = MaterialTheme.typography.titleSmall, color = StarlightWhite)
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(statusLabel, style = MaterialTheme.typography.labelSmall, color = statusColor)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (perm.isEssential) SolarGold.copy(alpha = 0.16f) else GlassBorderSubtle.copy(alpha = 0.4f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (perm.isEssential) "ESSENTIAL" else perm.category.label.uppercase(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (perm.isEssential) SolarGold else MutedSlate
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { onPermissionAction(perm.id) },
                            modifier = Modifier.testTag("perm_action_${perm.id}")
                        ) {
                            Text(perm.actionLabel, style = MaterialTheme.typography.labelSmall)
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = perm.whyNeeded.ifBlank { perm.description },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (perm.status != PermissionStatus.GRANTED && perm.recoveryHint.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "How to enable: ${perm.recoveryHint}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AmberWarning
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Last verified: ${timeFormat.format(Date(perm.lastVerifiedAtMs))}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MutedSlate
                    )
                }
            }
        }
    }
}
