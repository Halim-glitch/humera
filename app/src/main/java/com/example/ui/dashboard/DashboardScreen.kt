package com.example.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ai.provider.AiProviderType
import com.example.core.database.ConversationMessageEntity
import com.example.domain.models.AssistantState
import com.example.domain.models.DeviceTelemetry
import com.example.domain.models.HumeraSettings
import com.example.domain.models.MicOwner
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.ScreenVisionStatus
import com.example.domain.models.TaskExecutionState
import com.example.domain.models.VoiceLifecycleState
import com.example.voice.tts.TtsProviderType
import com.example.voice.tts.VoiceRuntimeStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.ui.components.HumeraGlassCard
import com.example.ui.components.HumeraHolographicCore
import com.example.ui.components.StatusPillBadge
import com.example.ui.components.VoiceWaveformVisualizer
import com.example.ui.theme.AbyssalNavy
import com.example.ui.theme.AlertCrimson
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.DeepGlassSurface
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
import com.example.ui.theme.WarmGoldBorder

@Composable
fun DashboardScreen(
    assistantState: AssistantState,
    audioLevel: Float,
    partialTranscript: String,
    streamingResponse: String,
    statusBanner: String,
    errorBanner: String?,
    telemetry: DeviceTelemetry,
    settings: HumeraSettings,
    hasMicPermission: Boolean,
    isScreenProjectionActive: Boolean,
    isWakeStandbyActive: Boolean = false,
    healthyKeyCount: Int = 0,
    activeModelLabel: String = "",
    voiceLifecycleState: VoiceLifecycleState = VoiceLifecycleState.IDLE,
    micOwner: MicOwner = MicOwner.NONE,
    activeAudioRoute: String = "Built-in Mic",
    screenVisionStatus: ScreenVisionStatus = ScreenVisionStatus(),
    voiceRuntimeStatus: VoiceRuntimeStatus = VoiceRuntimeStatus(),
    isServicePaused: Boolean = false,
    recentMessages: List<ConversationMessageEntity>,
    taskState: TaskExecutionState,
    onTapCore: () -> Unit,
    onSubmitText: (String) -> Unit,
    onStopAll: () -> Unit,
    onDismissError: () -> Unit,
    onScreenVisionClick: () -> Unit,
    onPauseScreenVision: () -> Unit = {},
    onResumeScreenVision: () -> Unit = {},
    onStopScreenVision: () -> Unit = {},
    onToggleLiveScreenVision: (Boolean) -> Unit = {},
    onPauseOrResumeBackground: () -> Unit = {},
    onCameraVisionClick: () -> Unit,
    onOpenTasks: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenConversations: () -> Unit
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    val scrollState = rememberScrollState()
    val activeProvider = AiProviderType.fromId(settings.selectedProvider)
    val effectiveModelBadge = activeModelLabel.ifBlank { settings.selectedModel }

    val quickCommands = remember {
        listOf(
            "Check battery & storage",
            "Set volume to 50%",
            "Open Wi-Fi settings",
            "Chrome kholo aur weather search karo",
            "What can you automate?"
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(ObsidianVoid, AbyssalNavy, ObsidianVoid)
                )
            )
            .imePadding()
    ) {
        // TOP HUD HEADER
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(NeonCyan)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "HUMERA AI",
                        style = MaterialTheme.typography.headlineMedium,
                        color = StarlightWhite
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusPillBadge(
                        label = when {
                            settings.localOnlyMode -> "LOCAL ONLY"
                            telemetry.isOnline -> "ONLINE • ${telemetry.networkStatus.uppercase()}"
                            else -> "OFFLINE"
                        },
                        dotColor = when {
                            settings.localOnlyMode -> SolarGold
                            telemetry.isOnline -> HoloMint
                            else -> AlertCrimson
                        }
                    )
                    StatusPillBadge(
                        label = "${activeProvider.displayName.uppercase()} • $effectiveModelBadge",
                        dotColor = if (healthyKeyCount > 0) SolarGold else AmberWarning
                    )
                    StatusPillBadge(
                        label = when {
                            isWakeStandbyActive -> "WAKE MIC ACTIVE"
                            hasMicPermission && settings.microphoneAllowed -> "MIC READY"
                            else -> "MIC OFF"
                        },
                        dotColor = when {
                            isWakeStandbyActive -> HoloMint
                            hasMicPermission && settings.microphoneAllowed -> NeonCyan
                            else -> MutedSlate
                        }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(DeepGlassSurface)
                        .border(1.dp, GlassBorderSubtle, CircleShape)
                        .testTag("header_profile_button")
                ) {
                    Icon(Icons.Default.Person, contentDescription = "Profile and Memory", tint = NeonCyan)
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(DeepGlassSurface)
                        .border(1.dp, GlassBorderSubtle, CircleShape)
                        .testTag("header_settings_button")
                ) {
                    Icon(Icons.Default.Settings, contentDescription = "Settings", tint = StarlightWhite)
                }
            }
        }

        // SCROLLABLE CENTER CORE + LIVE CONVERSATION & EXECUTION FEED
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollState)
                .padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!errorBanner.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AlertCrimson.copy(alpha = 0.16f))
                        .border(1.dp, AlertCrimson.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = errorBanner,
                        style = MaterialTheme.typography.bodyMedium,
                        color = StarlightWhite,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismissError, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss error", tint = AlertCrimson)
                    }
                }
            }

            if (healthyKeyCount == 0 && !settings.localOnlyMode && telemetry.isOnline) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(SolarGold.copy(alpha = 0.12f))
                        .border(1.dp, WarmGoldBorder, RoundedCornerShape(14.dp))
                        .clickable { onOpenSettings() }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .testTag("dashboard_add_key_banner"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Key, contentDescription = null, tint = SolarGold, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Add a ${activeProvider.displayName} API key in Settings for cloud AI, or use Offline commands right now.",
                        style = MaterialTheme.typography.bodySmall,
                        color = StarlightWhite,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // LARGE ANIMATED HOLOGRAPHIC CORE
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(top = 6.dp)
            ) {
                HumeraHolographicCore(
                    state = assistantState,
                    audioLevel = audioLevel,
                    executionProgress = taskState.progress,
                    animationSpeed = settings.animationSpeed,
                    idleAnimationEnabled = settings.idleAnimationEnabled,
                    size = 204.dp,
                    onClick = onTapCore,
                    modifier = Modifier.testTag("humera_core_button")
                )
            }

            // LIVE WAVEFORM & STATUS READOUT
            VoiceWaveformVisualizer(
                audioLevel = audioLevel,
                isActive = assistantState == AssistantState.LISTENING || assistantState == AssistantState.SPEAKING,
                accentColor = if (assistantState == AssistantState.LISTENING) HoloMint else NeonCyan
            )

            Text(
                text = if (assistantState == AssistantState.LISTENING && partialTranscript.isNotBlank()) {
                    "\"$partialTranscript\""
                } else {
                    statusBanner
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            // QUICK MULTILINGUAL / MULTI-ACTION CHIPS
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickCommands.forEach { chip ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(DeepGlassSurface)
                            .border(1.dp, GlassBorderSubtle, RoundedCornerShape(50))
                            .clickable { onSubmitText(chip) }
                            .padding(horizontal = 14.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = chip,
                            style = MaterialTheme.typography.labelMedium,
                            color = NeonCyan
                        )
                    }
                }
            }

            // QUICK RUNTIME STATUS PANEL (Truthful Mic, Wake, Screen Vision, AI & Voice State)
            val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
            HumeraGlassCard(
                borderColor = when {
                    screenVisionStatus.state == ScreenVisionState.ACTIVE -> NeonCyan.copy(alpha = 0.65f)
                    isWakeStandbyActive -> HoloMint.copy(alpha = 0.55f)
                    else -> GlassBorderSubtle
                },
                modifier = Modifier.testTag("quick_status_panel")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("LIVE SYSTEM STATUS", style = MaterialTheme.typography.labelMedium, color = NeonCyan)
                    Text(
                        text = voiceLifecycleState.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (micOwner != MicOwner.NONE) HoloMint else MutedSlate
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusPillBadge(
                        label = "MIC: ${micOwner.label.uppercase()} ($activeAudioRoute)",
                        dotColor = if (micOwner != MicOwner.NONE) HoloMint else MutedSlate
                    )
                    StatusPillBadge(
                        label = "WAKE: ${if (isWakeStandbyActive) "ACTIVE" else "OFF"}",
                        dotColor = if (isWakeStandbyActive) HoloMint else MutedSlate
                    )
                    StatusPillBadge(
                        label = "VISION: ${screenVisionStatus.state.label}",
                        dotColor = when (screenVisionStatus.state) {
                            ScreenVisionState.ACTIVE -> NeonCyan
                            ScreenVisionState.PAUSED -> AmberWarning
                            ScreenVisionState.OFF -> MutedSlate
                        }
                    )
                    StatusPillBadge(
                        label = "VOICE: ${if (voiceRuntimeStatus.activeProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) "CHIRP 3 HD" else "LOCAL"}",
                        dotColor = if (voiceRuntimeStatus.activeProvider == TtsProviderType.PREMIUM_NEURAL_VOICE) SolarGold else ElectricBlue
                    )
                }

                if (screenVisionStatus.state != ScreenVisionState.OFF || !screenVisionStatus.captureError.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    val lastFrameText = screenVisionStatus.lastFrameAtMs?.let { timeFmt.format(Date(it)) } ?: "On-demand"
                    Text(
                        text = "Screen Vision: ${screenVisionStatus.state.label} • App: ${screenVisionStatus.capturedAppLabel} • Last frame: $lastFrameText (${screenVisionStatus.framesCapturedCount})",
                        style = MaterialTheme.typography.labelSmall,
                        color = StarlightWhite
                    )
                    if (!screenVisionStatus.captureError.isNullOrBlank()) {
                        Text(
                            text = screenVisionStatus.captureError,
                            style = MaterialTheme.typography.labelSmall,
                            color = AmberWarning
                        )
                    }
                    if (screenVisionStatus.state != ScreenVisionState.OFF) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Low-frequency Live Vision",
                                style = MaterialTheme.typography.labelSmall,
                                color = MutedSlate
                            )
                            Switch(
                                checked = screenVisionStatus.isLiveSessionEnabled,
                                onCheckedChange = onToggleLiveScreenVision,
                                colors = SwitchDefaults.colors(checkedThumbColor = ObsidianVoid, checkedTrackColor = NeonCyan),
                                modifier = Modifier.testTag("toggle_live_screen_vision")
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (screenVisionStatus.state == ScreenVisionState.PAUSED) onResumeScreenVision()
                                    else onPauseScreenVision()
                                },
                                modifier = Modifier.weight(1f).testTag("screen_vision_pause_resume_button")
                            ) {
                                Icon(
                                    imageVector = if (screenVisionStatus.state == ScreenVisionState.PAUSED) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (screenVisionStatus.state == ScreenVisionState.PAUSED) "Resume" else "Pause",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                            OutlinedButton(
                                onClick = onStopScreenVision,
                                modifier = Modifier.weight(1f).testTag("screen_vision_stop_button")
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null, tint = AlertCrimson, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Stop Sharing", style = MaterialTheme.typography.labelSmall, color = AlertCrimson)
                            }
                        }
                    }
                } else {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPauseOrResumeBackground,
                            modifier = Modifier.weight(1f).testTag("quick_panel_pause_resume_bg")
                        ) {
                            Icon(
                                imageVector = if (isServicePaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(if (isServicePaused) "Resume BG" else "Pause BG", style = MaterialTheme.typography.labelSmall)
                        }
                        OutlinedButton(
                            onClick = onStopAll,
                            modifier = Modifier.weight(1f).testTag("quick_panel_stop_all")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, tint = AlertCrimson, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Stop All", style = MaterialTheme.typography.labelSmall, color = AlertCrimson)
                        }
                    }
                }
            }

            // ACTIVE MULTI-COMMAND TASK PROGRESS CARD
            if (taskState.totalCount > 0) {
                HumeraGlassCard(
                    borderColor = if (taskState.isRunning) HoloMint.copy(alpha = 0.7f) else GlassBorderCyan,
                    modifier = Modifier.clickable { onOpenTasks() }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${taskState.totalCount} TASKS DETECTED",
                            style = MaterialTheme.typography.labelLarge,
                            color = HoloMint
                        )
                        Text(
                            text = "${taskState.completedCount}/${taskState.totalCount} DONE",
                            style = MaterialTheme.typography.labelMedium,
                            color = NeonCyan
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { taskState.progress.coerceIn(0f, 1f) },
                        color = HoloMint,
                        trackColor = ObsidianVoid,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(50))
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = taskState.currentAction?.let { "Active: ${it.label}" } ?: taskState.summaryMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = StarlightWhite,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // LIVE STREAMING RESPONSE OR RECENT CONVERSATION PREVIEW
            if (streamingResponse.isNotBlank()) {
                HumeraGlassCard(borderColor = PlasmaViolet.copy(alpha = 0.75f)) {
                    Text(
                        text = "HUMERA • STREAMING",
                        style = MaterialTheme.typography.labelSmall,
                        color = PlasmaViolet
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = streamingResponse,
                        style = MaterialTheme.typography.bodyLarge,
                        color = StarlightWhite
                    )
                }
            } else if (recentMessages.isNotEmpty()) {
                HumeraGlassCard(
                    modifier = Modifier.clickable { onOpenConversations() }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "RECENT DIALOGUE",
                            style = MaterialTheme.typography.labelLarge,
                            color = NeonCyan
                        )
                        Text(
                            text = "VIEW ALL",
                            style = MaterialTheme.typography.labelSmall,
                            color = ElectricBlue
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    recentMessages.takeLast(3).forEach { msg ->
                        val isUser = msg.role == "user"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isUser) ElectricBlue.copy(alpha = 0.25f)
                                        else ObsidianVoid.copy(alpha = 0.75f)
                                    )
                                    .border(
                                        1.dp,
                                        if (isUser) ElectricBlue.copy(alpha = 0.55f) else GlassBorderSubtle,
                                        RoundedCornerShape(14.dp)
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = msg.content,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = StarlightWhite,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        // BOTTOM COMMAND DOCK (Shortcuts + Keyboard Input + Mic + Stop)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(DeepGlassSurface.copy(alpha = 0.94f))
                .border(1.dp, GlassBorderSubtle)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                DockShortcutChip(
                    icon = Icons.AutoMirrored.Filled.ScreenShare,
                    label = if (isScreenProjectionActive) "Inspect Screen" else "Screen Vision",
                    accent = if (isScreenProjectionActive) HoloMint else NeonCyan,
                    onClick = onScreenVisionClick,
                    tag = "shortcut_screen_vision"
                )
                DockShortcutChip(
                    icon = Icons.Default.CameraAlt,
                    label = "Camera AI",
                    accent = ElectricBlue,
                    onClick = onCameraVisionClick,
                    tag = "shortcut_camera_ai"
                )
                DockShortcutChip(
                    icon = Icons.Default.AccountTree,
                    label = "Tasks",
                    accent = PlasmaViolet,
                    onClick = onOpenTasks,
                    tag = "shortcut_task_manager"
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("Ask Humera or chain commands...", maxLines = 1) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonCyan,
                        unfocusedBorderColor = GlassBorderSubtle,
                        focusedTextColor = StarlightWhite,
                        unfocusedTextColor = StarlightWhite
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("dashboard_command_input")
                )

                if (inputText.isNotBlank()) {
                    IconButton(
                        onClick = {
                            val cmd = inputText
                            inputText = ""
                            onSubmitText(cmd)
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(NeonCyan)
                            .testTag("dashboard_send_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send command", tint = ObsidianVoid)
                    }
                } else {
                    IconButton(
                        onClick = onTapCore,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (assistantState == AssistantState.LISTENING) HoloMint else NeonCyan
                            )
                            .testTag("dashboard_mic_button")
                    ) {
                        Icon(
                            imageVector = if (assistantState == AssistantState.LISTENING) Icons.Default.MicOff else Icons.Default.Mic,
                            contentDescription = "Microphone voice command",
                            tint = ObsidianVoid
                        )
                    }
                }

                IconButton(
                    onClick = onStopAll,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(AlertCrimson.copy(alpha = 0.2f))
                        .border(1.dp, AlertCrimson.copy(alpha = 0.65f), CircleShape)
                        .testTag("dashboard_stop_button")
                ) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop speech or tasks", tint = AlertCrimson)
                }
            }
        }
    }
}

@Composable
private fun DockShortcutChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    accent: Color,
    onClick: () -> Unit,
    tag: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(ObsidianVoid.copy(alpha = 0.72f))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag(tag)
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = StarlightWhite
        )
    }
}
