package com.example.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.domain.models.AssistantState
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun HumeraHolographicCore(
    state: AssistantState,
    audioLevel: Float = 0f,
    executionProgress: Float = 0f,
    animationSpeed: Float = 1f,
    idleAnimationEnabled: Boolean = true,
    size: Dp = 216.dp,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val speedScale = animationSpeed.coerceIn(0.4f, 2.0f)
    val transition = rememberInfiniteTransition(label = "humera_core")

    val orbitAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = (if (state == AssistantState.THINKING) 2600 else 5800).div(speedScale).toInt().coerceAtLeast(900),
                easing = LinearEasing
            )
        ),
        label = "orbit_angle"
    )

    val pulsePhase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = (if (state == AssistantState.SPEAKING || state == AssistantState.LISTENING) 950 else 2400).div(speedScale).toInt().coerceAtLeast(500),
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_phase"
    )

    val (primaryGlow, secondaryGlow, tertiaryGlow) = when (state) {
        AssistantState.IDLE -> Triple(NeonCyan, ElectricBlue, SolarGold)
        AssistantState.WAKE_DETECTED -> Triple(SolarGold, HoloMint, NeonCyan)
        AssistantState.CONNECTING -> Triple(SolarGold, NeonCyan, ElectricBlue)
        AssistantState.LISTENING -> Triple(HoloMint, NeonCyan, ElectricBlue)
        AssistantState.THINKING -> Triple(PlasmaViolet, NeonCyan, SolarGold)
        AssistantState.SCREEN_VISION -> Triple(NeonCyan, SolarGold, HoloMint)
        AssistantState.EXECUTING -> Triple(ElectricBlue, HoloMint, NeonCyan)
        AssistantState.SPEAKING -> Triple(NeonCyan, PlasmaViolet, HoloMint)
        AssistantState.ERROR -> Triple(AlertCrimson, AmberWarning, AlertCrimson)
        AssistantState.PAUSED -> Triple(MutedSlate, ElectricBlue.copy(alpha = 0.45f), MutedSlate)
    }

    val effectivePulse = if (state == AssistantState.IDLE && !idleAnimationEnabled) 0.5f else pulsePhase
    val reactiveBoost = when (state) {
        AssistantState.WAKE_DETECTED -> 0.14f + effectivePulse * 0.16f
        AssistantState.LISTENING -> 0.08f + audioLevel.coerceIn(0f, 1f) * 0.22f
        AssistantState.SPEAKING -> 0.06f + effectivePulse * 0.14f
        AssistantState.SCREEN_VISION -> 0.08f + effectivePulse * 0.14f
        AssistantState.CONNECTING -> 0.05f + effectivePulse * 0.12f
        AssistantState.ERROR -> 0.05f + effectivePulse * 0.12f
        else -> effectivePulse * 0.06f
    }

    val stateLabel = when (state) {
        AssistantState.IDLE -> "TAP TO TALK"
        AssistantState.WAKE_DETECTED -> "WAKE DETECTED"
        AssistantState.CONNECTING -> "CONNECTING"
        AssistantState.LISTENING -> "LISTENING"
        AssistantState.THINKING -> "THINKING"
        AssistantState.SCREEN_VISION -> "SCREEN VISION"
        AssistantState.EXECUTING -> "EXECUTING"
        AssistantState.SPEAKING -> "SPEAKING"
        AssistantState.ERROR -> "ERROR"
        AssistantState.PAUSED -> "PAUSED"
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .semantics { contentDescription = "Humera AI Core, status $stateLabel" }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(bounded = false, color = primaryGlow),
                onClick = onClick
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val maxR = minOf(cx, cy) * 0.94f

            // Outer ambient holographic aura
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryGlow.copy(alpha = if (state == AssistantState.PAUSED) 0.14f else 0.36f),
                        secondaryGlow.copy(alpha = 0.14f),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = maxR * (0.92f + reactiveBoost * 0.35f)
                ),
                radius = maxR
            )

            // Sound-reactive circular waveform ticks when LISTENING or SPEAKING
            if (state == AssistantState.LISTENING || state == AssistantState.SPEAKING) {
                val barCount = 36
                val baseR = maxR * 0.72f
                for (i in 0 until barCount) {
                    val angleRad = (i * (360f / barCount) + orbitAngle * 0.25f) * (PI / 180.0)
                    val wave = sin(angleRad * 4.0 + pulsePhase * PI * 2.0).toFloat()
                    val amp = (0.35f + audioLevel * 0.65f + if (state == AssistantState.SPEAKING) 0.3f else 0f)
                    val barLen = maxR * (0.04f + 0.13f * kotlin.math.abs(wave) * amp)
                    val start = Offset(
                        cx + cos(angleRad).toFloat() * baseR,
                        cy + sin(angleRad).toFloat() * baseR
                    )
                    val end = Offset(
                        cx + cos(angleRad).toFloat() * (baseR + barLen),
                        cy + sin(angleRad).toFloat() * (baseR + barLen)
                    )
                    drawLine(
                        color = if (i % 3 == 0) tertiaryGlow else primaryGlow,
                        start = start,
                        end = end,
                        strokeWidth = 3.2f,
                        cap = StrokeCap.Round
                    )
                }
            }

            // Outer segmented neon ring
            val outerRingR = maxR * 0.78f
            val outerTopLeft = Offset(cx - outerRingR, cy - outerRingR)
            val outerSize = Size(outerRingR * 2f, outerRingR * 2f)
            drawArc(
                color = primaryGlow.copy(alpha = 0.85f),
                startAngle = orbitAngle,
                sweepAngle = 140f,
                useCenter = false,
                topLeft = outerTopLeft,
                size = outerSize,
                style = Stroke(width = 4.5f, cap = StrokeCap.Round)
            )
            drawArc(
                color = secondaryGlow.copy(alpha = 0.75f),
                startAngle = orbitAngle + 175f,
                sweepAngle = 125f,
                useCenter = false,
                topLeft = outerTopLeft,
                size = outerSize,
                style = Stroke(width = 3.5f, cap = StrokeCap.Round)
            )

            // Progress ring when EXECUTING
            if (state == AssistantState.EXECUTING) {
                val progR = maxR * 0.86f
                drawArc(
                    color = HoloMint,
                    startAngle = -90f,
                    sweepAngle = (executionProgress.coerceIn(0.08f, 1f) * 360f),
                    useCenter = false,
                    topLeft = Offset(cx - progR, cy - progR),
                    size = Size(progR * 2f, progR * 2f),
                    style = Stroke(width = 6f, cap = StrokeCap.Round)
                )
            }

            // Counter-rotating inner orbital ring
            val midRingR = maxR * 0.59f
            drawArc(
                color = tertiaryGlow.copy(alpha = 0.78f),
                startAngle = -orbitAngle * 1.4f,
                sweepAngle = 195f,
                useCenter = false,
                topLeft = Offset(cx - midRingR, cy - midRingR),
                size = Size(midRingR * 2f, midRingR * 2f),
                style = Stroke(width = 3.2f, cap = StrokeCap.Round)
            )

            // Orbiting holographic energy particles
            val particleCount = 6
            for (i in 0 until particleCount) {
                val deg = orbitAngle * (if (i % 2 == 0) 1f else -1.25f) + i * (360f / particleCount)
                val rad = deg * (PI / 180.0)
                val orbitR = if (i % 2 == 0) maxR * 0.88f else maxR * 0.67f
                val px = cx + cos(rad).toFloat() * orbitR
                val py = cy + sin(rad).toFloat() * orbitR
                drawCircle(
                    color = if (i % 3 == 0) tertiaryGlow else primaryGlow,
                    radius = if (i % 2 == 0) 4.5f else 3.2f,
                    center = Offset(px, py)
                )
            }

            // Inner holographic energy core sphere
            val innerR = maxR * (0.43f + reactiveBoost * 0.25f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryGlow.copy(alpha = 0.42f),
                        AbyssalNavy.copy(alpha = 0.94f),
                        ObsidianVoid
                    ),
                    center = Offset(cx, cy),
                    radius = innerR
                ),
                radius = innerR
            )
            drawCircle(
                color = primaryGlow.copy(alpha = 0.9f),
                radius = innerR,
                style = Stroke(width = 2.4f)
            )

            // Subtle inner energy wave ring
            val waveR = innerR * (0.62f + effectivePulse * 0.28f)
            drawCircle(
                color = secondaryGlow.copy(alpha = (1f - effectivePulse) * 0.55f),
                radius = waveR,
                style = Stroke(width = 1.8f)
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (state == AssistantState.PAUSED) "II" else "H",
                style = MaterialTheme.typography.displayLarge,
                color = StarlightWhite
            )
            Text(
                text = stateLabel,
                style = MaterialTheme.typography.labelSmall,
                color = primaryGlow
            )
        }
    }
}

@Composable
fun HumeraGlassCard(
    modifier: Modifier = Modifier,
    borderColor: Color = GlassBorderCyan,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        DeepGlassSurface.copy(alpha = 0.88f),
                        AbyssalNavy.copy(alpha = 0.92f)
                    )
                )
            )
            .border(1.dp, borderColor, RoundedCornerShape(20.dp))
            .padding(16.dp),
        content = content
    )
}

@Composable
fun StatusPillBadge(
    label: String,
    dotColor: Color,
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(DeepGlassSurface.copy(alpha = 0.9f))
            .border(1.dp, GlassBorderSubtle, RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = StarlightWhite
        )
    }
}

@Composable
fun VoiceWaveformVisualizer(
    audioLevel: Float,
    isActive: Boolean,
    accentColor: Color = NeonCyan,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "waveform")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(animation = tween(1100, easing = LinearEasing)),
        label = "wave_phase"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val barCount = 24
        for (i in 0 until barCount) {
            val envelope = sin((i.toFloat() / (barCount - 1)) * PI).toFloat()
            val dynamic = if (isActive) {
                val osc = (sin(phase + i * 0.55f) + 1f) * 0.5f
                (0.22f + (0.35f + audioLevel * 0.65f) * osc) * envelope
            } else {
                0.12f * envelope + 0.06f
            }
            val barH = (4f + dynamic * 22f).dp
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(barH)
                    .clip(RoundedCornerShape(50))
                    .background(if (isActive) accentColor else MutedSlate.copy(alpha = 0.5f))
            )
        }
    }
}
