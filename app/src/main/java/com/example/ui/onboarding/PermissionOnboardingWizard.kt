package com.example.ui.onboarding

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BubbleChart
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.domain.models.AssistantState
import com.example.domain.models.HumeraSettings
import com.example.domain.models.PermissionStatus
import com.example.domain.models.PermissionStatusItem
import com.example.domain.models.PermissionSummary
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.HumeraHolographicCore
import com.example.ui.theme.AbyssalNavy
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
import com.example.ui.theme.SolarGold
import com.example.ui.theme.StarlightWhite
import com.example.voice.tts.VoiceGender
import com.example.voice.tts.VoiceRuntimeStatus
import com.example.voice.tts.VoiceSampleTexts

private const val TOTAL_SETUP_STEPS = 6

/**
 * 6-Step Guided Permission & Voice Setup Wizard ("HUMERA SYSTEM SETUP").
 * - Transparently explains why each permission is needed.
 * - Uses Android's standard multi-permission runtime request for Step 1 (with partial-grant handling).
 * - Never forces optional permissions; users can skip optional steps or finish with basic chat only.
 * - Final Step 6 offers one-tap verified **"ENABLE BACKGROUND HUMERA"** activation.
 */
@Composable
fun PermissionOnboardingWizard(
    settings: HumeraSettings,
    permissions: List<PermissionStatusItem>,
    summary: PermissionSummary,
    voiceStatus: VoiceRuntimeStatus,
    onRequestEssentialRuntimePermissions: () -> Unit,
    onPermissionAction: (String) -> Unit,
    onVerifyAllPermissions: () -> Unit,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onPreviewVoice: () -> Unit,
    onStopVoicePreview: () -> Unit,
    onEnableBackgroundHumera: () -> Pair<Boolean, String>,
    onFinishBasicChat: () -> Unit
) {
    var stepIndex by remember { mutableIntStateOf(0) }
    var activationFeedback by remember { mutableStateOf<String?>(null) }

    val byId = remember(permissions) { permissions.associateBy { it.id } }
    val animatedProgress by animateFloatAsState(
        targetValue = (stepIndex + 1).toFloat() / TOTAL_SETUP_STEPS.toFloat(),
        label = "setup_progress"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(ObsidianVoid, AbyssalNavy, ObsidianVoid)
                )
            )
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .testTag("onboarding_wizard_root"),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 620.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "HUMERA SYSTEM SETUP",
                        style = MaterialTheme.typography.titleLarge,
                        color = SolarGold,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Let's prepare your personal AI assistant.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StarlightWhite.copy(alpha = 0.82f)
                    )
                }
                TextButton(
                    onClick = onFinishBasicChat,
                    modifier = Modifier.testTag("onboarding_skip_all_button")
                ) {
                    Text("Skip", color = MutedSlate)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Animated Step Progress Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "STEP ${stepIndex + 1} OF $TOTAL_SETUP_STEPS",
                    style = MaterialTheme.typography.labelMedium,
                    color = NeonCyan
                )
                Text(
                    text = "Setup Readiness: ${summary.overallPercent}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (summary.backgroundReady) HoloMint else SolarGold
                )
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { animatedProgress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(50)),
                color = NeonCyan,
                trackColor = GlassBorderSubtle
            )

            Spacer(Modifier.height(14.dp))

            // Scrollable Step Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AnimatedContent(targetState = stepIndex, label = "wizard_step_content") { step ->
                    when (step) {
                        0 -> StepEssentialPermissions(
                            micItem = byId["microphone"],
                            notifItem = byId["notifications"],
                            onRequestEssential = onRequestEssentialRuntimePermissions,
                            onPermissionAction = onPermissionAction,
                            onRefresh = onVerifyAllPermissions
                        )
                        1 -> StepVoiceStudioQuickSetup(
                            settings = settings,
                            voiceStatus = voiceStatus,
                            onUpdateSettings = onUpdateSettings,
                            onPreviewVoice = onPreviewVoice,
                            onStopVoicePreview = onStopVoicePreview
                        )
                        2 -> StepFloatingOrbPermission(
                            overlayItem = byId["overlay"],
                            onAllowOverlay = { onPermissionAction("overlay") },
                            onRefresh = onVerifyAllPermissions
                        )
                        3 -> StepAccessibilityDisclosure(
                            accessibilityItem = byId["accessibility"],
                            onOpenAccessibility = { onPermissionAction("accessibility") },
                            onRefresh = onVerifyAllPermissions
                        )
                        4 -> StepOptionalCapabilities(
                            items = listOfNotNull(
                                byId["camera"],
                                byId["notification_listener"],
                                byId["battery"],
                                byId["screen_capture"],
                                byId["assistant_role"]
                            ),
                            onPermissionAction = onPermissionAction,
                            onRefresh = onVerifyAllPermissions
                        )
                        else -> StepFinalVerificationAndActivation(
                            permissions = permissions,
                            summary = summary,
                            activationFeedback = activationFeedback,
                            onVerifyAll = onVerifyAllPermissions,
                            onEnableBackgroundHumera = {
                                val (ok, msg) = onEnableBackgroundHumera()
                                activationFeedback = msg
                                if (ok) onFinishBasicChat()
                            },
                            onFinishBasicChat = onFinishBasicChat
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Footer Navigation
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (stepIndex > 0) {
                    OutlinedButton(
                        onClick = { stepIndex-- },
                        modifier = Modifier.testTag("onboarding_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Back")
                    }
                } else {
                    Spacer(Modifier.width(88.dp))
                }

                if (stepIndex < TOTAL_SETUP_STEPS - 1) {
                    Button(
                        onClick = { stepIndex++ },
                        colors = ButtonDefaults.buttonColors(containerColor = NeonCyan, contentColor = ObsidianVoid),
                        modifier = Modifier.testTag("onboarding_next_button")
                    ) {
                        Text(if (stepIndex in 2..4) "Continue / Skip" else "Continue")
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Continue", modifier = Modifier.size(18.dp))
                    }
                } else {
                    TextButton(
                        onClick = onFinishBasicChat,
                        modifier = Modifier.testTag("onboarding_finish_basic_button")
                    ) {
                        Text("Basic Chat Only", color = MutedSlate)
                    }
                }
            }
        }
    }
}

@Composable
private fun StepEssentialPermissions(
    micItem: PermissionStatusItem?,
    notifItem: PermissionStatusItem?,
    onRequestEssential: () -> Unit,
    onPermissionAction: (String) -> Unit,
    onRefresh: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HumeraGlassCard(borderColor = NeonCyan.copy(alpha = 0.55f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Mic, contentDescription = null, tint = NeonCyan)
                Spacer(Modifier.width(8.dp))
                Text("1. ESSENTIAL RUNTIME PERMISSIONS", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Humera needs Microphone access to hear voice commands and Notification permission (Android 13+) to keep the visible HUMERA AI ASSISTANT service running reliably.",
                style = MaterialTheme.typography.bodyMedium,
                color = StarlightWhite.copy(alpha = 0.88f)
            )
            Spacer(Modifier.height(12.dp))

            micItem?.let {
                WizardPermissionCard(
                    icon = Icons.Default.Mic,
                    item = it,
                    onAction = { onPermissionAction(it.id) }
                )
            }
            Spacer(Modifier.height(8.dp))
            notifItem?.let {
                WizardPermissionCard(
                    icon = Icons.Default.Notifications,
                    item = it,
                    onAction = { onPermissionAction(it.id) }
                )
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onRequestEssential,
                    colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
                    modifier = Modifier.weight(1f).testTag("onboarding_request_essential_button")
                ) {
                    Text("Allow Essential Permissions")
                }
                OutlinedButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Verify", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun StepVoiceStudioQuickSetup(
    settings: HumeraSettings,
    voiceStatus: VoiceRuntimeStatus,
    onUpdateSettings: ((HumeraSettings) -> HumeraSettings) -> Unit,
    onPreviewVoice: () -> Unit,
    onStopVoicePreview: () -> Unit
) {
    val selectedGender = VoiceGender.fromId(settings.selectedVoiceGender)
    HumeraGlassCard(borderColor = SolarGold.copy(alpha = 0.55f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.GraphicEq, contentDescription = null, tint = SolarGold)
            Spacer(Modifier.width(8.dp))
            Text("2. NATURAL VOICE SETUP", style = MaterialTheme.typography.labelLarge, color = SolarGold)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Humera defaults to a natural Female voice with Hindi, Bengali, and English support. Choose your preferred voice tone and hear a live preview.",
            style = MaterialTheme.typography.bodyMedium,
            color = StarlightWhite.copy(alpha = 0.86f)
        )
        Spacer(Modifier.height(10.dp))

        Text("VOICE GENDER", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(VoiceGender.FEMALE, VoiceGender.MALE).forEach { gender ->
                val isSelected = selectedGender == gender
                WizardChoicePill(
                    label = gender.displayName,
                    selected = isSelected,
                    accent = SolarGold,
                    onClick = { onUpdateSettings { it.copy(selectedVoiceGender = gender.id, selectedVoiceId = "") } },
                    modifier = Modifier.testTag("onboarding_gender_${gender.id.lowercase()}")
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("PRIMARY VOICE LANGUAGE", style = MaterialTheme.typography.labelSmall, color = MutedSlate)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VoiceSampleTexts.supportedLanguages.forEach { (tag, label) ->
                WizardChoicePill(
                    label = label,
                    selected = settings.selectedVoiceLanguage.equals(tag, ignoreCase = true),
                    accent = NeonCyan,
                    onClick = { onUpdateSettings { it.copy(selectedVoiceLanguage = tag) } }
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-Detect Hindi / Bengali / English", style = MaterialTheme.typography.titleSmall, color = StarlightWhite)
                Text(
                    "Automatically switches voice language to match every reply.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MutedSlate
                )
            }
            Switch(
                checked = settings.voiceAutoLanguageDetect,
                onCheckedChange = { c -> onUpdateSettings { it.copy(voiceAutoLanguageDetect = c) } },
                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan)
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = if (voiceStatus.isSpeaking) onStopVoicePreview else onPreviewVoice,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (voiceStatus.isSpeaking) AlertCrimson else NeonCyan,
                    contentColor = if (voiceStatus.isSpeaking) StarlightWhite else ObsidianVoid
                ),
                modifier = Modifier.weight(1f).testTag("onboarding_preview_voice_button")
            ) {
                Icon(
                    imageVector = if (voiceStatus.isSpeaking) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(if (voiceStatus.isSpeaking) "Stop Preview" else "Preview Natural Voice")
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Active Engine: ${voiceStatus.activeVoiceName} (${voiceStatus.activeQualityTier.label}). Configure optional Google Cloud Chirp 3 HD proxy later in Voice Studio.",
            style = MaterialTheme.typography.bodySmall,
            color = MutedSlate
        )
    }
}

@Composable
private fun StepFloatingOrbPermission(
    overlayItem: PermissionStatusItem?,
    onAllowOverlay: () -> Unit,
    onRefresh: () -> Unit
) {
    HumeraGlassCard(borderColor = NeonCyan.copy(alpha = 0.55f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.BubbleChart, contentDescription = null, tint = NeonCyan)
            Spacer(Modifier.width(8.dp))
            Text("3. FLOATING HUMERA ORB", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
        }
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(ObsidianVoid.copy(alpha = 0.85f))
                .border(1.dp, GlassBorderCyan.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                .padding(vertical = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            HumeraHolographicCore(
                state = AssistantState.LISTENING,
                audioLevel = 0.65f,
                size = 92.dp,
                onClick = {}
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = "The Floating Humera Orb stays animated above other apps. Single-tap to open Humera, double-tap to speak a background command instantly, or drag to the bottom target to hide.",
            style = MaterialTheme.typography.bodyMedium,
            color = StarlightWhite.copy(alpha = 0.88f)
        )
        Spacer(Modifier.height(10.dp))
        overlayItem?.let {
            WizardPermissionCard(
                icon = Icons.Default.BubbleChart,
                item = it,
                onAction = onAllowOverlay
            )
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = NeonCyan)
            Spacer(Modifier.width(4.dp))
            Text("Re-check Overlay Status", color = NeonCyan)
        }
    }
}

@Composable
private fun StepAccessibilityDisclosure(
    accessibilityItem: PermissionStatusItem?,
    onOpenAccessibility: () -> Unit,
    onRefresh: () -> Unit
) {
    HumeraGlassCard(borderColor = PlasmaViolet.copy(alpha = 0.6f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.AccessibilityNew, contentDescription = null, tint = PlasmaViolet)
            Spacer(Modifier.width(8.dp))
            Text("4. AUTOMATION ACCESSIBILITY (OPTIONAL)", style = MaterialTheme.typography.labelLarge, color = PlasmaViolet)
        }
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(PlasmaViolet.copy(alpha = 0.14f))
                .border(1.dp, PlasmaViolet.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("PROMINENT ACCESSIBILITY DISCLOSURE", style = MaterialTheme.typography.labelSmall, color = SolarGold)
                Text(
                    text = "Humera's Accessibility Service is optional and ONLY executes taps, scrolling, and navigation when you explicitly ask. It never reads password fields, banking OTPs, or PIN screens, and you can turn it off anytime.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StarlightWhite
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        accessibilityItem?.let {
            WizardPermissionCard(
                icon = Icons.Default.AccessibilityNew,
                item = it,
                onAction = onOpenAccessibility
            )
        }
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp), tint = NeonCyan)
            Spacer(Modifier.width(4.dp))
            Text("Verify Accessibility Connection", color = NeonCyan)
        }
    }
}

@Composable
private fun StepOptionalCapabilities(
    items: List<PermissionStatusItem>,
    onPermissionAction: (String) -> Unit,
    onRefresh: () -> Unit
) {
    HumeraGlassCard(borderColor = ElectricBlue.copy(alpha = 0.55f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = ElectricBlue)
                Spacer(Modifier.width(8.dp))
                Text("5. OPTIONAL ENHANCEMENTS", style = MaterialTheme.typography.labelLarge, color = NeonCyan)
            }
            TextButton(onClick = onRefresh) { Text("Verify", color = NeonCyan) }
        }
        Text(
            text = "All permissions below are optional. Enable only the features you want to use.",
            style = MaterialTheme.typography.bodySmall,
            color = MutedSlate
        )
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { item ->
                val icon = when (item.id) {
                    "camera" -> Icons.Default.CameraAlt
                    "battery" -> Icons.Default.BatteryChargingFull
                    "notification_listener" -> Icons.Default.Notifications
                    "screen_capture" -> Icons.AutoMirrored.Filled.VolumeUp
                    else -> Icons.Default.Shield
                }
                WizardPermissionCard(
                    icon = icon,
                    item = item,
                    onAction = { onPermissionAction(item.id) }
                )
            }
        }
    }
}

@Composable
private fun StepFinalVerificationAndActivation(
    permissions: List<PermissionStatusItem>,
    summary: PermissionSummary,
    activationFeedback: String?,
    onVerifyAll: () -> Unit,
    onEnableBackgroundHumera: () -> Unit,
    onFinishBasicChat: () -> Unit
) {
    HumeraGlassCard(borderColor = HoloMint.copy(alpha = 0.65f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("6. FINAL VERIFICATION", style = MaterialTheme.typography.labelLarge, color = HoloMint)
            TextButton(onClick = onVerifyAll) {
                Text("Re-Verify", color = NeonCyan)
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Essential: ${summary.requiredGranted}/${summary.requiredTotal} granted • Optional: ${summary.optionalGranted}/${summary.optionalTotal} enabled",
            style = MaterialTheme.typography.bodyMedium,
            color = StarlightWhite
        )
        Spacer(Modifier.height(10.dp))

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            permissions.forEach { perm ->
                val granted = perm.status == PermissionStatus.GRANTED
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ObsidianVoid.copy(alpha = 0.72f))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                            contentDescription = null,
                            tint = if (granted) HoloMint else if (perm.isEssential) AmberWarning else MutedSlate,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(perm.title, style = MaterialTheme.typography.bodySmall, color = StarlightWhite)
                    }
                    Text(
                        text = perm.status.name.replace('_', ' '),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (granted) HoloMint else if (perm.isEssential) AlertCrimson else MutedSlate
                    )
                }
            }
        }

        if (!activationFeedback.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = activationFeedback,
                style = MaterialTheme.typography.bodySmall,
                color = SolarGold
            )
        }

        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onEnableBackgroundHumera,
            colors = ButtonDefaults.buttonColors(containerColor = HoloMint, contentColor = ObsidianVoid),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("enable_background_humera_wizard_button")
        ) {
            Text(
                text = "ENABLE BACKGROUND HUMERA",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onFinishBasicChat,
            modifier = Modifier.fillMaxWidth().testTag("finish_basic_chat_wizard_button")
        ) {
            Text("Continue with Basic Chat Only")
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Android Transparency: Background Humera stays active with a visible ongoing notification and stops if you press Stop or Force Stop the app in Android Settings.",
            style = MaterialTheme.typography.labelSmall,
            color = MutedSlate
        )
    }
}

@Composable
private fun WizardPermissionCard(
    icon: ImageVector,
    item: PermissionStatusItem,
    onAction: () -> Unit
) {
    val isGranted = item.status == PermissionStatus.GRANTED
    val statusColor = when (item.status) {
        PermissionStatus.GRANTED -> HoloMint
        PermissionStatus.NOT_GRANTED, PermissionStatus.REVOKED -> AlertCrimson
        PermissionStatus.NEEDS_SETUP, PermissionStatus.REQUIRES_USER_ACTION -> AmberWarning
        PermissionStatus.RESTRICTED, PermissionStatus.TEMPORARILY_UNAVAILABLE -> PlasmaViolet
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ObsidianVoid.copy(alpha = 0.75f))
            .border(1.dp, if (isGranted) HoloMint.copy(alpha = 0.45f) else GlassBorderSubtle, RoundedCornerShape(14.dp))
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(statusColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = statusColor, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleSmall, color = StarlightWhite)
                Text(
                    text = item.status.name.replace('_', ' '),
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor
                )
            }
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier.testTag("wizard_perm_action_${item.id}")
            ) {
                Text(item.actionLabel, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (item.whyNeeded.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(item.whyNeeded, style = MaterialTheme.typography.bodySmall, color = MutedSlate)
        }
    }
}

@Composable
private fun WizardChoicePill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) accent.copy(alpha = 0.22f) else ObsidianVoid.copy(alpha = 0.85f))
            .border(1.dp, if (selected) accent else GlassBorderSubtle, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) accent else StarlightWhite
        )
    }
}
