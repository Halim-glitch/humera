package com.example.floating.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import com.example.domain.models.AssistantState
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val TAG = "FloatingBubble"

/**
 * Continuously animated holographic Floating Humera Orb overlay with:
 * - Gold highlight arcs + neon cyan, electric blue & violet orbital energy rings
 * - Sound-reactive waveform bars in LISTENING & SPEAKING states
 * - Progress arc in EXECUTING state
 * - Red warning glow & alert pulse in ERROR state
 * - Automatic low-power mode throttling when screen is off or Power Save Mode is enabled
 */
class FloatingCoreView(context: Context) : View(context) {

    var assistantState: AssistantState = AssistantState.IDLE
        set(value) {
            field = value
            updateAnimatorSpeedForState()
            invalidate()
        }

    var animationSpeedMultiplier: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.4f, 2.0f)
            updateAnimatorSpeedForState()
        }

    var idleAnimationEnabled: Boolean = true
        set(value) {
            field = value
            updateAnimatorSpeedForState()
            invalidate()
        }

    var lowPowerMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                updateAnimatorSpeedForState()
                invalidate()
            }
        }

    var audioLevel: Float = 0.25f
        set(value) {
            field = value.coerceIn(0f, 1f)
            if (assistantState == AssistantState.LISTENING || assistantState == AssistantState.SPEAKING) {
                invalidate()
            }
        }

    var executionProgress: Float = 0.45f
        set(value) {
            field = value.coerceIn(0f, 1f)
            if (assistantState == AssistantState.EXECUTING) {
                invalidate()
            }
        }

    private var phase = 0f
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val goldAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor("#FFD166")
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val arcBounds = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 3600L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    private fun updateAnimatorSpeedForState() {
        val shouldPause = lowPowerMode ||
            (assistantState == AssistantState.IDLE && !idleAnimationEnabled) ||
            assistantState == AssistantState.PAUSED
        if (shouldPause) {
            if (animator.isRunning) animator.pause()
            return
        }
        val stateSpeedFactor = when (assistantState) {
            AssistantState.WAKE_DETECTED -> 2.1f
            AssistantState.SCREEN_VISION -> 1.65f
            AssistantState.LISTENING, AssistantState.SPEAKING -> 1.55f
            AssistantState.THINKING, AssistantState.EXECUTING -> 1.8f
            AssistantState.ERROR -> 1.35f
            else -> 1.0f
        }
        val targetDuration = (3600L / (animationSpeedMultiplier * stateSpeedFactor)).toLong().coerceIn(900L, 6500L)
        if (animator.duration != targetDuration) {
            animator.duration = targetDuration
        }
        if (isAttachedToWindow) {
            if (!animator.isStarted) animator.start()
            else if (animator.isPaused) animator.resume()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimatorSpeedForState()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(cx, cy) * 0.84f
        if (radius <= 4f) return

        val (primaryColor, accentColor, goldAlpha) = when (assistantState) {
            AssistantState.IDLE -> Triple(Color.parseColor("#00E5FF"), Color.parseColor("#2979FF"), 215)
            AssistantState.WAKE_DETECTED -> Triple(Color.parseColor("#FFD166"), Color.parseColor("#00F5B8"), 255)
            AssistantState.CONNECTING -> Triple(Color.parseColor("#FFD166"), Color.parseColor("#00E5FF"), 255)
            AssistantState.LISTENING -> Triple(Color.parseColor("#00F5B8"), Color.parseColor("#00E5FF"), 235)
            AssistantState.THINKING -> Triple(Color.parseColor("#9D4EDD"), Color.parseColor("#00E5FF"), 225)
            AssistantState.SCREEN_VISION -> Triple(Color.parseColor("#00E5FF"), Color.parseColor("#FFD166"), 255)
            AssistantState.EXECUTING -> Triple(Color.parseColor("#2979FF"), Color.parseColor("#00F5B8"), 230)
            AssistantState.SPEAKING -> Triple(Color.parseColor("#00E5FF"), Color.parseColor("#9D4EDD"), 240)
            AssistantState.ERROR -> Triple(Color.parseColor("#FF3B6B"), Color.parseColor("#FFB703"), 180)
            AssistantState.PAUSED -> Triple(Color.parseColor("#5D7699"), Color.parseColor("#2979FF"), 90)
        }

        val rad = Math.toRadians(phase.toDouble())
        val breathe = if (lowPowerMode) 1f else 1f + 0.06f * sin(rad * 2.0).toFloat()

        // Deep holographic core glow
        corePaint.shader = RadialGradient(
            cx, cy, radius * breathe,
            intArrayOf(primaryColor, Color.parseColor("#D908142E"), Color.TRANSPARENT),
            floatArrayOf(0.16f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * breathe, corePaint)

        // Outer neon orbital arc
        outerRingPaint.color = primaryColor
        outerRingPaint.strokeWidth = radius * 0.09f
        outerRingPaint.alpha = if (assistantState == AssistantState.PAUSED) 115 else 240
        arcBounds.set(cx - radius * 0.84f, cy - radius * 0.84f, cx + radius * 0.84f, cy + radius * 0.84f)
        canvas.drawArc(arcBounds, phase, 210f, false, outerRingPaint)

        // Gold highlight signature arc
        goldAccentPaint.alpha = goldAlpha
        goldAccentPaint.strokeWidth = radius * 0.055f
        arcBounds.set(cx - radius * 0.72f, cy - radius * 0.72f, cx + radius * 0.72f, cy + radius * 0.72f)
        canvas.drawArc(arcBounds, phase + 235f, 95f, false, goldAccentPaint)

        // Counter-rotating inner accent ring
        outerRingPaint.color = accentColor
        outerRingPaint.strokeWidth = radius * 0.07f
        arcBounds.set(cx - radius * 0.56f, cy - radius * 0.56f, cx + radius * 0.56f, cy + radius * 0.56f)
        canvas.drawArc(arcBounds, -phase * 1.4f, 155f, false, outerRingPaint)

        // Execution progress ring when actively running tasks
        if (assistantState == AssistantState.EXECUTING) {
            goldAccentPaint.alpha = 255
            goldAccentPaint.strokeWidth = radius * 0.08f
            arcBounds.set(cx - radius * 0.92f, cy - radius * 0.92f, cx + radius * 0.92f, cy + radius * 0.92f)
            val sweep = (executionProgress.coerceIn(0.12f, 1f)) * 360f
            canvas.drawArc(arcBounds, -90f, sweep, false, goldAccentPaint)
        }

        // Orbiting energy particles (gold + primary)
        for (i in 0 until 4) {
            val angle = Math.toRadians((phase + i * 90f).toDouble())
            val px = cx + cos(angle).toFloat() * radius * 0.91f
            val py = cy + sin(angle).toFloat() * radius * 0.91f
            particlePaint.color = if (i % 2 == 0) primaryColor else Color.parseColor("#FFD166")
            canvas.drawCircle(px, py, radius * 0.055f, particlePaint)
        }

        // Center state glyph: sound-reactive waveform / pause bars / warning / luminous core
        when (assistantState) {
            AssistantState.PAUSED -> {
                particlePaint.color = Color.WHITE
                val barW = radius * 0.12f
                val barH = radius * 0.34f
                canvas.drawRect(cx - barW * 1.5f, cy - barH / 2f, cx - barW * 0.5f, cy + barH / 2f, particlePaint)
                canvas.drawRect(cx + barW * 0.5f, cy - barH / 2f, cx + barW * 1.5f, cy + barH / 2f, particlePaint)
            }
            AssistantState.LISTENING, AssistantState.SPEAKING -> {
                wavePaint.strokeWidth = radius * 0.09f
                val reactive = (0.3f + audioLevel * 0.7f).coerceIn(0.25f, 1f)
                val offsets = floatArrayOf(-0.28f, -0.14f, 0f, 0.14f, 0.28f)
                offsets.forEachIndexed { idx, xOff ->
                    val wave = abs(sin(rad * 3.0 + idx * 0.85)).toFloat()
                    val halfH = radius * (0.10f + 0.24f * reactive * (0.4f + 0.6f * wave))
                    val x = cx + radius * xOff
                    canvas.drawLine(x, cy - halfH, x, cy + halfH, wavePaint)
                }
            }
            AssistantState.ERROR -> {
                particlePaint.color = Color.WHITE
                val w = radius * 0.09f
                canvas.drawRoundRect(cx - w, cy - radius * 0.26f, cx + w, cy + radius * 0.06f, w, w, particlePaint)
                canvas.drawCircle(cx, cy + radius * 0.22f, w * 1.05f, particlePaint)
            }
            else -> {
                particlePaint.color = Color.WHITE
                canvas.drawCircle(cx, cy, radius * 0.16f * breathe, particlePaint)
            }
        }
    }
}

private class DismissTargetView(context: Context) : View(context) {
    var highlighted: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rect.set(4f, 4f, width - 4f, height - 4f)
        bgPaint.color = if (highlighted) Color.parseColor("#E6FF3B6B") else Color.parseColor("#CC0A1633")
        borderPaint.color = if (highlighted) Color.parseColor("#FFD166") else Color.parseColor("#FF3B6B")
        val r = height / 2f
        canvas.drawRoundRect(rect, r, r, bgPaint)
        canvas.drawRoundRect(rect, r, r, borderPaint)
        textPaint.textSize = (height * 0.36f).coerceIn(22f, 42f)
        val textY = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(if (highlighted) "Release to Hide Orb" else "Drag Here to Hide", width / 2f, textY, textPaint)
    }
}

class FloatingBubbleController(
    private val context: Context,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit,
    private val onLongPress: () -> Unit,
    private val onSwipeDismiss: () -> Unit,
    private val onPositionChanged: (Int, Int) -> Unit,
    private val overlayPermissionCheck: () -> Boolean = { Settings.canDrawOverlays(context) }
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var bubbleView: FloatingCoreView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var dismissTargetView: DismissTargetView? = null
    private var pendingSingleTapRunnable: Runnable? = null
    private var edgeSnapping = true
    private var lowPowerMode = false

    val isShowing: Boolean
        @Synchronized get() = bubbleView != null

    val currentAssistantState: AssistantState?
        @Synchronized get() = bubbleView?.assistantState

    val isLowPowerMode: Boolean
        @Synchronized get() = lowPowerMode

    @Synchronized
    @SuppressLint("ClickableViewAccessibility")
    fun show(
        sizeDp: Float,
        alpha: Float,
        speed: Float,
        edgeSnap: Boolean,
        posX: Int,
        posY: Int,
        state: AssistantState,
        idleAnimationEnabled: Boolean = true
    ): Boolean {
        if (!overlayPermissionCheck()) return false
        edgeSnapping = edgeSnap

        // Guarantee only ONE overlay window can ever exist
        if (bubbleView != null) {
            updateAppearance(sizeDp, alpha, speed, edgeSnap, state, idleAnimationEnabled)
            return true
        }

        val dm = context.resources.displayMetrics
        val density = dm.density
        val sizePx = (sizeDp.coerceIn(48f, 96f) * density).toInt()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val maxX = (dm.widthPixels - sizePx).coerceAtLeast(0)
        val maxY = (dm.heightPixels - sizePx).coerceAtLeast(48)

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = posX.coerceIn(0, maxX)
            y = posY.coerceIn(48, maxY)
        }

        val view = FloatingCoreView(context).apply {
            this.alpha = alpha.coerceIn(0.4f, 1.0f)
            this.animationSpeedMultiplier = speed
            this.idleAnimationEnabled = idleAnimationEnabled
            this.lowPowerMode = this@FloatingBubbleController.lowPowerMode
            this.assistantState = state
            this.contentDescription = "Humera Floating Assistant Orb"
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var downTime = 0L
        var lastTapTime = 0L
        var moved = false

        view.setOnTouchListener { _, event ->
            val metrics = context.resources.displayMetrics
            val currentSizePx = params.width
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    downTime = System.currentTimeMillis()
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        if (!moved) {
                            moved = true
                            showDismissTargetOverlay(overlayType)
                        }
                    }
                    params.x = (initialX + dx).coerceIn(0, (metrics.widthPixels - currentSizePx).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(48, (metrics.heightPixels - currentSizePx).coerceAtLeast(48))
                    safeUpdateViewLayout(view, params)
                    val inDismissZone = params.y > metrics.heightPixels - currentSizePx * 2.2f
                    dismissTargetView?.highlighted = inDismissZone
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    hideDismissTargetOverlay()
                    if (!moved && event.action == MotionEvent.ACTION_UP) {
                        if (elapsed >= 550L) {
                            cancelPendingSingleTap(view)
                            onLongPress()
                        } else {
                            val now = System.currentTimeMillis()
                            if (now - lastTapTime < 320L) {
                                lastTapTime = 0L
                                cancelPendingSingleTap(view)
                                onDoubleTap()
                            } else {
                                lastTapTime = now
                                cancelPendingSingleTap(view)
                                val runnable = Runnable {
                                    if (bubbleView === view && lastTapTime == now) {
                                        onSingleTap()
                                    }
                                }
                                pendingSingleTapRunnable = runnable
                                view.postDelayed(runnable, 330L)
                            }
                        }
                    } else if (moved) {
                        if (params.y > metrics.heightPixels - currentSizePx * 2.2f) {
                            hide()
                            onSwipeDismiss()
                        } else {
                            if (edgeSnapping) {
                                val mid = metrics.widthPixels / 2
                                params.x = if (params.x + currentSizePx / 2 < mid) {
                                    16
                                } else {
                                    (metrics.widthPixels - currentSizePx - 16).coerceAtLeast(16)
                                }
                                safeUpdateViewLayout(view, params)
                            }
                            onPositionChanged(params.x, params.y)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        return try {
            windowManager.addView(view, params)
            bubbleView = view
            layoutParams = params
            true
        } catch (e: Exception) {
            Log.e(TAG, "Unable to attach floating bubble", e)
            bubbleView = null
            layoutParams = null
            false
        }
    }

    @Synchronized
    fun updateAppearance(
        sizeDp: Float,
        alpha: Float,
        speed: Float,
        edgeSnap: Boolean,
        state: AssistantState,
        idleAnimationEnabled: Boolean = true
    ) {
        edgeSnapping = edgeSnap
        val view = bubbleView ?: return
        val params = layoutParams ?: return
        val density = context.resources.displayMetrics.density
        val sizePx = (sizeDp.coerceIn(48f, 96f) * density).toInt()
        params.width = sizePx
        params.height = sizePx
        view.alpha = alpha.coerceIn(0.4f, 1.0f)
        view.animationSpeedMultiplier = speed
        view.idleAnimationEnabled = idleAnimationEnabled
        view.lowPowerMode = lowPowerMode
        view.assistantState = state
        safeUpdateViewLayout(view, params)
    }

    @Synchronized
    fun updateState(state: AssistantState) {
        bubbleView?.assistantState = state
    }

    @Synchronized
    fun updateAudioLevel(level: Float) {
        bubbleView?.audioLevel = level
    }

    @Synchronized
    fun updateExecutionProgress(progress: Float) {
        bubbleView?.executionProgress = progress
    }

    @Synchronized
    fun setLowPowerMode(enabled: Boolean) {
        lowPowerMode = enabled
        bubbleView?.lowPowerMode = enabled
    }

    @Synchronized
    fun hide() {
        hideDismissTargetOverlay()
        val view = bubbleView ?: return
        cancelPendingSingleTap(view)
        view.setOnTouchListener(null)
        try {
            windowManager.removeViewImmediate(view)
        } catch (_: Exception) {
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
        layoutParams = null
    }

    private fun showDismissTargetOverlay(overlayType: Int) {
        if (dismissTargetView != null) return
        val density = context.resources.displayMetrics.density
        val targetView = DismissTargetView(context)
        val targetParams = WindowManager.LayoutParams(
            (210f * density).toInt(),
            (46f * density).toInt(),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (56f * density).toInt()
        }
        try {
            windowManager.addView(targetView, targetParams)
            dismissTargetView = targetView
        } catch (e: Exception) {
            Log.w(TAG, "Unable to show dismiss target overlay", e)
        }
    }

    private fun hideDismissTargetOverlay() {
        val target = dismissTargetView ?: return
        dismissTargetView = null
        try {
            windowManager.removeViewImmediate(target)
        } catch (_: Exception) {
            try {
                windowManager.removeView(target)
            } catch (_: Exception) {
            }
        }
    }

    private fun cancelPendingSingleTap(view: View) {
        pendingSingleTapRunnable?.let { view.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    private fun safeUpdateViewLayout(view: View, params: WindowManager.LayoutParams) {
        try {
            if (bubbleView === view) {
                windowManager.updateViewLayout(view, params)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Overlay layout update skipped", e)
        }
    }
}
