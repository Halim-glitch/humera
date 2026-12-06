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

class FloatingCoreView(context: Context) : View(context) {

    var assistantState: AssistantState = AssistantState.IDLE
        set(value) {
            field = value
            invalidate()
        }

    var animationSpeedMultiplier: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.4f, 2.0f)
            animator.duration = (3600L / field).toLong().coerceAtLeast(1200L)
        }

    private var phase = 0f
    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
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

        val (primaryColor, accentColor) = when (assistantState) {
            AssistantState.IDLE -> Color.parseColor("#00E5FF") to Color.parseColor("#2979FF")
            AssistantState.CONNECTING -> Color.parseColor("#FFD166") to Color.parseColor("#00E5FF")
            AssistantState.LISTENING -> Color.parseColor("#00F5B8") to Color.parseColor("#00E5FF")
            AssistantState.THINKING -> Color.parseColor("#9D4EDD") to Color.parseColor("#00E5FF")
            AssistantState.EXECUTING -> Color.parseColor("#2979FF") to Color.parseColor("#00F5B8")
            AssistantState.SPEAKING -> Color.parseColor("#00E5FF") to Color.parseColor("#9D4EDD")
            AssistantState.ERROR -> Color.parseColor("#FF3B6B") to Color.parseColor("#FFB703")
            AssistantState.PAUSED -> Color.parseColor("#5D7699") to Color.parseColor("#2979FF")
        }

        val rad = Math.toRadians(phase.toDouble())
        val breathe = 1f + 0.06f * sin(rad * 2.0).toFloat()

        corePaint.shader = RadialGradient(
            cx, cy, radius * breathe,
            intArrayOf(primaryColor, Color.parseColor("#CC0A1633"), Color.TRANSPARENT),
            floatArrayOf(0.15f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius * breathe, corePaint)

        outerRingPaint.color = primaryColor
        outerRingPaint.strokeWidth = radius * 0.09f
        outerRingPaint.alpha = if (assistantState == AssistantState.PAUSED) 110 else 235
        arcBounds.set(cx - radius * 0.82f, cy - radius * 0.82f, cx + radius * 0.82f, cy + radius * 0.82f)
        canvas.drawArc(arcBounds, phase, 220f, false, outerRingPaint)

        outerRingPaint.color = accentColor
        outerRingPaint.strokeWidth = radius * 0.07f
        arcBounds.set(cx - radius * 0.56f, cy - radius * 0.56f, cx + radius * 0.56f, cy + radius * 0.56f)
        canvas.drawArc(arcBounds, -phase * 1.4f, 150f, false, outerRingPaint)

        particlePaint.color = primaryColor
        for (i in 0 until 4) {
            val angle = Math.toRadians((phase + i * 90f).toDouble())
            val px = cx + cos(angle).toFloat() * radius * 0.90f
            val py = cy + sin(angle).toFloat() * radius * 0.90f
            canvas.drawCircle(px, py, radius * 0.06f, particlePaint)
        }

        particlePaint.color = Color.WHITE
        if (assistantState == AssistantState.PAUSED) {
            val barW = radius * 0.12f
            val barH = radius * 0.34f
            canvas.drawRect(cx - barW * 1.5f, cy - barH / 2f, cx - barW * 0.5f, cy + barH / 2f, particlePaint)
            canvas.drawRect(cx + barW * 0.5f, cy - barH / 2f, cx + barW * 1.5f, cy + barH / 2f, particlePaint)
        } else {
            canvas.drawCircle(cx, cy, radius * 0.16f * breathe, particlePaint)
        }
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
    private var pendingSingleTapRunnable: Runnable? = null
    private var edgeSnapping = true

    val isShowing: Boolean
        @Synchronized get() = bubbleView != null

    val currentAssistantState: AssistantState?
        @Synchronized get() = bubbleView?.assistantState

    @Synchronized
    @SuppressLint("ClickableViewAccessibility")
    fun show(
        sizeDp: Float,
        alpha: Float,
        speed: Float,
        edgeSnap: Boolean,
        posX: Int,
        posY: Int,
        state: AssistantState
    ): Boolean {
        if (!overlayPermissionCheck()) return false
        edgeSnapping = edgeSnap

        // Guarantee only ONE overlay window can ever exist
        if (bubbleView != null) {
            updateAppearance(sizeDp, alpha, speed, edgeSnap, state)
            return true
        }

        val density = context.resources.displayMetrics.density
        val sizePx = (sizeDp.coerceIn(48f, 96f) * density).toInt()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = posX
            y = posY
        }

        val view = FloatingCoreView(context).apply {
            this.alpha = alpha.coerceIn(0.4f, 1.0f)
            this.animationSpeedMultiplier = speed
            this.assistantState = state
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var downTime = 0L
        var lastTapTime = 0L
        var moved = false

        view.setOnTouchListener { _, event ->
            val dm = context.resources.displayMetrics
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
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    params.x = (initialX + dx).coerceIn(0, (dm.widthPixels - sizePx).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(48, (dm.heightPixels - sizePx).coerceAtLeast(48))
                    safeUpdateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val elapsed = System.currentTimeMillis() - downTime
                    if (!moved) {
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
                    } else {
                        if (params.y > dm.heightPixels - sizePx * 2) {
                            hide()
                            onSwipeDismiss()
                        } else {
                            if (edgeSnapping) {
                                val mid = dm.widthPixels / 2
                                params.x = if (params.x + sizePx / 2 < mid) 16 else (dm.widthPixels - sizePx - 16).coerceAtLeast(16)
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
        state: AssistantState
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
        view.assistantState = state
        safeUpdateViewLayout(view, params)
    }

    @Synchronized
    fun updateState(state: AssistantState) {
        bubbleView?.assistantState = state
    }

    @Synchronized
    fun hide() {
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
