package com.example.screen.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.accessibility.service.HumeraAccessibilityService
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.ScreenVisionState
import com.example.domain.models.ScreenVisionStatus
import com.example.screen.vision.ScreenContextFusionEngine
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

private const val TAG = "ScreenCaptureService"
private const val CHANNEL_ID = "humera_screen_capture"
private const val NOTIFICATION_ID = 2042
private const val MIN_FRAME_INTERVAL_MS = 700L
private const val LIVE_POLL_INTERVAL_MS = 2500L
private const val MAX_LONG_EDGE_PX = 1080

/**
 * Abstraction over a single persistent display+reader pipeline so production uses Android's
 * [MediaProjection.createVirtualDisplay] + [ImageReader] while JVM/Robolectric tests can verify
 * single persistent VirtualDisplay reuse, resize rebuilds, throttling, and revocation cleanup.
 */
interface PersistentCapturePipeline {
    val width: Int
    val height: Int
    fun acquireNextBitmap(onResult: (Bitmap?) -> Unit)
    fun release()
}

interface ProjectionSessionHandle {
    fun registerCallback(callback: MediaProjection.Callback, handler: Handler)
    fun unregisterCallback(callback: MediaProjection.Callback)
    fun stop()
    fun unwrapMediaProjection(): MediaProjection?
}

class AndroidProjectionSessionHandle(
    private val projection: MediaProjection
) : ProjectionSessionHandle {
    override fun registerCallback(callback: MediaProjection.Callback, handler: Handler) {
        projection.registerCallback(callback, handler)
    }

    override fun unregisterCallback(callback: MediaProjection.Callback) {
        projection.unregisterCallback(callback)
    }

    override fun stop() {
        projection.stop()
    }

    override fun unwrapMediaProjection(): MediaProjection = projection
}

interface CapturePipelineFactory {
    fun create(
        projection: ProjectionSessionHandle,
        width: Int,
        height: Int,
        densityDpi: Int,
        handler: Handler
    ): PersistentCapturePipeline?
}

class AndroidPersistentCapturePipeline(
    projection: MediaProjection,
    override val width: Int,
    override val height: Int,
    densityDpi: Int,
    private val handler: Handler
) : PersistentCapturePipeline {

    private val imageReader: ImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    private var virtualDisplay: VirtualDisplay? = null
    private val pendingCallback = AtomicReference<((Bitmap?) -> Unit)?>(null)
    private var released = false

    init {
        imageReader.setOnImageAvailableListener({ reader ->
            val callback = pendingCallback.getAndSet(null)
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            val bitmap = try {
                if (callback == null || released) {
                    null
                } else {
                    imageToSafeBitmap(image, width, height)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Bitmap conversion failed", e)
                null
            } finally {
                try {
                    image.close()
                } catch (_: Exception) {
                }
            }

            if (callback != null && !released) {
                callback(bitmap)
            } else if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }, handler)

        // AUTO_MIRROR strictly respects FLAG_SECURE and never bypasses Android secure windows
        virtualDisplay = projection.createVirtualDisplay(
            "HumeraPersistentScreenVision",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface,
            null,
            handler
        )
    }

    override fun acquireNextBitmap(onResult: (Bitmap?) -> Unit) {
        if (released || virtualDisplay == null) {
            onResult(null)
            return
        }
        // First try an already-buffered frame from the persistent ImageReader
        val immediateImage = try {
            imageReader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }
        if (immediateImage != null) {
            val bitmap = try {
                imageToSafeBitmap(immediateImage, width, height)
            } catch (e: Exception) {
                Log.e(TAG, "Immediate bitmap conversion failed", e)
                null
            } finally {
                try {
                    immediateImage.close()
                } catch (_: Exception) {
                }
            }
            onResult(bitmap)
            return
        }
        // Otherwise register single waiter on the persistent ImageReader listener
        val previous = pendingCallback.getAndSet(onResult)
        previous?.invoke(null)
    }

    override fun release() {
        if (released) return
        released = true
        pendingCallback.getAndSet(null)?.invoke(null)
        try {
            imageReader.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        fun imageToSafeBitmap(image: Image, width: Int, height: Int): Bitmap? {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer ?: return null
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || width <= 0 || height <= 0) return null
            val rowPadding = (rowStride - pixelStride * width).coerceAtLeast(0)
            val paddedWidth = width + (rowPadding / pixelStride)
            val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            return try {
                raw.copyPixelsFromBuffer(buffer)
                if (paddedWidth != width) {
                    val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
                    raw.recycle()
                    cropped
                } else {
                    raw
                }
            } catch (e: Exception) {
                if (!raw.isRecycled) raw.recycle()
                throw e
            }
        }
    }
}

object DefaultCapturePipelineFactory : CapturePipelineFactory {
    override fun create(
        projection: ProjectionSessionHandle,
        width: Int,
        height: Int,
        densityDpi: Int,
        handler: Handler
    ): PersistentCapturePipeline? {
        val rawProjection = projection.unwrapMediaProjection() ?: return null
        return try {
            AndroidPersistentCapturePipeline(rawProjection, width, height, densityDpi, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create persistent VirtualDisplay pipeline", e)
            null
        }
    }
}

object ScreenCaptureSessionHolder {
    @Volatile
    var activeService: ScreenCaptureService? = null

    @Volatile
    var pipelineFactoryOverride: CapturePipelineFactory? = null

    private val _isProjectionActive = MutableStateFlow(false)
    val isProjectionActive: StateFlow<Boolean> = _isProjectionActive.asStateFlow()

    private val _lastTerminationReason = MutableStateFlow<String?>(null)
    val lastTerminationReason: StateFlow<String?> = _lastTerminationReason.asStateFlow()

    private val _screenVisionStatus = MutableStateFlow(ScreenVisionStatus())
    val screenVisionStatus: StateFlow<ScreenVisionStatus> = _screenVisionStatus.asStateFlow()

    private val _virtualDisplayCreationCount = AtomicInteger(0)
    val virtualDisplayCreationCount: Int
        get() = _virtualDisplayCreationCount.get()

    internal fun recordVirtualDisplayCreated(width: Int, height: Int) {
        _virtualDisplayCreationCount.incrementAndGet()
        _screenVisionStatus.value = _screenVisionStatus.value.copy(
            resolutionLabel = "${width}x${height}"
        )
    }

    internal fun updateStatus(transform: (ScreenVisionStatus) -> ScreenVisionStatus) {
        _screenVisionStatus.value = transform(_screenVisionStatus.value)
    }

    internal fun setActive(
        active: Boolean,
        terminationReason: String? = null,
        singleAppMode: Boolean = false
    ) {
        _isProjectionActive.value = active
        if (!active) {
            if (terminationReason != null) {
                _lastTerminationReason.value = terminationReason
            }
            _screenVisionStatus.value = ScreenVisionStatus(
                state = ScreenVisionState.OFF,
                capturedAppLabel = "Not sharing",
                lastFrameAtMs = _screenVisionStatus.value.lastFrameAtMs,
                captureError = terminationReason,
                isLiveSessionEnabled = false,
                singleAppMode = false,
                resolutionLabel = "",
                framesCapturedCount = _screenVisionStatus.value.framesCapturedCount
            )
        } else {
            _lastTerminationReason.value = null
            val activeApp = HumeraAccessibilityService.latestScreenContext.value?.applicationName
                ?.takeIf { it.isNotBlank() }
                ?: if (singleAppMode) "Selected App" else "Active Display"
            _screenVisionStatus.value = _screenVisionStatus.value.copy(
                state = ScreenVisionState.ACTIVE,
                capturedAppLabel = activeApp,
                captureError = null,
                singleAppMode = singleAppMode
            )
        }
    }

    /** Detects whether a captured frame is uniformly black (e.g., FLAG_SECURE banking/auth window). */
    fun isFrameLikelySecureBlackout(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        val stepX = (bitmap.width / 8).coerceAtLeast(1)
        val stepY = (bitmap.height / 8).coerceAtLeast(1)
        var nonDarkPixels = 0
        var x = stepX / 2
        while (x < bitmap.width) {
            var y = stepY / 2
            while (y < bitmap.height) {
                val pixel = bitmap.getPixel(x, y)
                val lum = Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)
                if (lum > 18) {
                    nonDarkPixels++
                    if (nonDarkPixels >= 3) return false
                }
                y += stepY
            }
            x += stepX
        }
        return true
    }

    fun resetForTest() {
        activeService = null
        pipelineFactoryOverride = null
        _isProjectionActive.value = false
        _lastTerminationReason.value = null
        _screenVisionStatus.value = ScreenVisionStatus()
        _virtualDisplayCreationCount.set(0)
    }
}

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.humera.SCREEN_CAPTURE_START"
        const val ACTION_STOP = "com.example.humera.SCREEN_CAPTURE_STOP"
        const val ACTION_PAUSE = "com.example.humera.SCREEN_CAPTURE_PAUSE"
        const val ACTION_RESUME = "com.example.humera.SCREEN_CAPTURE_RESUME"
        const val ACTION_SET_LIVE_MODE = "com.example.humera.SCREEN_CAPTURE_SET_LIVE_MODE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_LIVE_ENABLED = "live_enabled"
        const val EXTRA_SINGLE_APP_MODE = "single_app_mode"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var mediaProjection: ProjectionSessionHandle? = null
    internal var projectionCallback: MediaProjection.Callback? = null
    private var persistentPipeline: PersistentCapturePipeline? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var isPaused: Boolean = false

    @Volatile
    private var pausedByScreenOff: Boolean = false

    @Volatile
    private var liveModeEnabled: Boolean = false

    @Volatile
    private var adaptiveIntervalMs: Long = LIVE_POLL_INTERVAL_MS

    @Volatile
    private var lastFramePerceptualHash: Long = 0L

    @Volatile
    private var lastFrameCapturedAtMs: Long = 0L

    @Volatile
    private var cachedRecentBitmap: Bitmap? = null

    private var livePollingJob: Job? = null
    private var screenStateReceiverRegistered: Boolean = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (mediaProjection != null && !isPaused) {
                        pausedByScreenOff = true
                        isPaused = true
                        stopLivePolling()
                        ScreenCaptureSessionHolder.updateStatus {
                            it.copy(
                                state = ScreenVisionState.PAUSED,
                                captureError = "Screen turned off — capture paused automatically."
                            )
                        }
                        refreshNotification()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (pausedByScreenOff && mediaProjection != null && persistentPipeline != null) {
                        pausedByScreenOff = false
                        isPaused = false
                        ScreenCaptureSessionHolder.updateStatus {
                            it.copy(state = ScreenVisionState.ACTIVE, captureError = null)
                        }
                        if (liveModeEnabled) {
                            startLivePolling()
                        }
                        refreshNotification()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerScreenStateReceiver()
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, filter)
            }
            screenStateReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterScreenStateReceiver() {
        if (!screenStateReceiverRegistered) return
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
        screenStateReceiverRegistered = false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProjectionAndSelf("Screen sharing stopped by user.")
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (mediaProjection != null) {
                    isPaused = true
                    stopLivePolling()
                    ScreenCaptureSessionHolder.updateStatus {
                        it.copy(state = ScreenVisionState.PAUSED, isLiveSessionEnabled = false)
                    }
                    refreshNotification()
                }
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                if (mediaProjection != null && persistentPipeline != null) {
                    isPaused = false
                    ScreenCaptureSessionHolder.updateStatus {
                        it.copy(state = ScreenVisionState.ACTIVE, captureError = null)
                    }
                    if (liveModeEnabled) {
                        startLivePolling()
                    }
                    refreshNotification()
                }
                return START_NOT_STICKY
            }
            ACTION_SET_LIVE_MODE -> {
                val enableLive = intent.getBooleanExtra(EXTRA_LIVE_ENABLED, false)
                setLiveVisionMode(enableLive)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val singleAppMode = intent.getBooleanExtra(EXTRA_SINGLE_APP_MODE, false)

                if (resultData == null) {
                    stopProjectionAndSelf("Missing MediaProjection user consent token.")
                    return START_NOT_STICKY
                }

                val notification = buildNotification(paused = false, live = false)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Unable to enter mediaProjection foreground state", e)
                    stopProjectionAndSelf("Foreground media projection start failed.")
                    return START_NOT_STICKY
                }

                try {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    releasePersistentPipeline()
                    mediaProjection?.stop()
                    val projection = mpm.getMediaProjection(resultCode, resultData)
                    if (projection == null) {
                        stopProjectionAndSelf("MediaProjection consent was not granted.")
                        return START_NOT_STICKY
                    }
                    attachProjection(projection, singleAppMode)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize MediaProjection", e)
                    stopProjectionAndSelf("MediaProjection initialization failed.")
                }
            }
            else -> {
                stopProjectionAndSelf("Screen capture session requires fresh user consent.")
            }
        }
        return START_NOT_STICKY
    }

    internal fun attachProjection(projection: MediaProjection, singleAppMode: Boolean = false): Boolean {
        return attachProjectionHandle(AndroidProjectionSessionHandle(projection), singleAppMode)
    }

    /**
     * Attaches a granted [ProjectionSessionHandle] and builds ONE persistent [VirtualDisplay] +
     * [ImageReader] that stays alive for the whole session (rebuilt only on rotation/resize).
     */
    internal fun attachProjectionHandle(projection: ProjectionSessionHandle, singleAppMode: Boolean = false): Boolean {
        releasePersistentPipeline()
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection session revoked or stopped by system")
                HumeraDiagnosticsLogger.log(
                    DiagnosticEventType.SCREEN_PROJECTION_REVOKED,
                    "MediaProjection revoked or stopped by system"
                )
                stopProjectionAndSelf("Screen capture permission was revoked or ended.")
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                Log.d(TAG, "Captured display resized to ${width}x${height}")
                handleSurfaceResize(width, height)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                if (!isVisible && !isPaused) {
                    ScreenCaptureSessionHolder.updateStatus {
                        it.copy(
                            state = ScreenVisionState.PAUSED,
                            captureError = "Captured window is currently hidden."
                        )
                    }
                } else if (isVisible && !isPaused && mediaProjection != null) {
                    ScreenCaptureSessionHolder.updateStatus {
                        it.copy(state = ScreenVisionState.ACTIVE, captureError = null)
                    }
                }
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, mainHandler)
        mediaProjection = projection
        isPaused = false
        liveModeEnabled = false

        val (width, height, density) = resolveCaptureDimensions()
        val created = createOrRebuildPersistentPipeline(projection, width, height, density)
        if (!created) {
            stopProjectionAndSelf("Unable to create persistent VirtualDisplay for Screen Vision.")
            return false
        }

        ScreenCaptureSessionHolder.activeService = this
        ScreenCaptureSessionHolder.setActive(active = true, singleAppMode = singleAppMode)
        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.SCREEN_PROJECTION_STARTED,
            message = "Persistent Screen Vision projection active",
            metadata = mapOf("resolution" to "${width}x${height}", "singleApp" to singleAppMode.toString())
        )
        return true
    }

    internal fun handleSurfaceResize(rawWidth: Int, rawHeight: Int) {
        val projection = mediaProjection ?: return
        if (rawWidth <= 0 || rawHeight <= 0) return
        val (targetW, targetH) = clampCaptureSize(rawWidth, rawHeight)
        val current = persistentPipeline
        if (current != null && current.width == targetW && current.height == targetH) {
            return
        }
        val density = resources.displayMetrics.densityDpi
        createOrRebuildPersistentPipeline(projection, targetW, targetH, density)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val projection = mediaProjection ?: return
        val (width, height, density) = resolveCaptureDimensions()
        val current = persistentPipeline
        if (current == null || current.width != width || current.height != height) {
            createOrRebuildPersistentPipeline(projection, width, height, density)
        }
    }

    private fun createOrRebuildPersistentPipeline(
        projection: ProjectionSessionHandle,
        width: Int,
        height: Int,
        density: Int
    ): Boolean {
        releasePersistentPipeline()
        val factory = ScreenCaptureSessionHolder.pipelineFactoryOverride ?: DefaultCapturePipelineFactory
        val pipeline = factory.create(projection, width, height, density, mainHandler) ?: return false
        persistentPipeline = pipeline
        ScreenCaptureSessionHolder.recordVirtualDisplayCreated(width, height)
        return true
    }

    private fun releasePersistentPipeline() {
        try {
            persistentPipeline?.release()
        } catch (_: Exception) {
        }
        persistentPipeline = null
        clearCachedBitmap()
    }

    private fun clearCachedBitmap() {
        val prev = cachedRecentBitmap
        cachedRecentBitmap = null
        if (prev != null && !prev.isRecycled) {
            try {
                prev.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveCaptureDimensions(): Triple<Int, Int, Int> {
        val dm = resources.displayMetrics
        val (fullW, fullH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            dm.widthPixels to dm.heightPixels
        }
        val (targetW, targetH) = clampCaptureSize(fullW.coerceAtLeast(360), fullH.coerceAtLeast(360))
        return Triple(targetW, targetH, dm.densityDpi.coerceAtLeast(160))
    }

    private fun clampCaptureSize(rawWidth: Int, rawHeight: Int): Pair<Int, Int> {
        val scaledW = (rawWidth / 2).coerceAtLeast(360)
        val scaledH = (rawHeight / 2).coerceAtLeast(360)
        val maxEdge = maxOf(scaledW, scaledH)
        return if (maxEdge <= MAX_LONG_EDGE_PX) {
            scaledW to scaledH
        } else {
            val ratio = MAX_LONG_EDGE_PX.toFloat() / maxEdge.toFloat()
            (scaledW * ratio).toInt().coerceAtLeast(360) to (scaledH * ratio).toInt().coerceAtLeast(360)
        }
    }

    fun setAdaptiveIntervalMs(intervalMs: Long) {
        val clamped = intervalMs.coerceIn(MIN_FRAME_INTERVAL_MS, 5000L)
        adaptiveIntervalMs = clamped
        ScreenCaptureSessionHolder.updateStatus { it.copy(adaptiveIntervalMs = clamped) }
    }

    fun setLiveVisionMode(enabled: Boolean) {
        liveModeEnabled = enabled && mediaProjection != null && !isPaused
        ScreenCaptureSessionHolder.updateStatus {
            it.copy(
                isLiveSessionEnabled = liveModeEnabled,
                adaptiveIntervalMs = adaptiveIntervalMs
            )
        }
        if (liveModeEnabled) {
            startLivePolling()
        } else {
            stopLivePolling()
        }
        refreshNotification()
    }

    private fun startLivePolling() {
        stopLivePolling()
        livePollingJob = serviceScope.launch {
            while (isActive && liveModeEnabled && !isPaused && mediaProjection != null) {
                val frame = captureSingleFrame(forceFresh = true)
                if (frame != null && !frame.isRecycled) {
                    val frameHash = ScreenContextFusionEngine.computeFramePerceptualHash(frame)
                    if (lastFramePerceptualHash != 0L &&
                        ScreenContextFusionEngine.isFrameSimilar(lastFramePerceptualHash, frameHash)
                    ) {
                        ScreenCaptureSessionHolder.updateStatus {
                            it.copy(skippedIdenticalFramesCount = it.skippedIdenticalFramesCount + 1)
                        }
                    } else {
                        lastFramePerceptualHash = frameHash
                    }
                    // Keep only latest snapshot cached cleanly; previous is recycled inside captureSingleFrame
                    frame.recycle()
                }
                delay(adaptiveIntervalMs.coerceIn(MIN_FRAME_INTERVAL_MS, 5000L))
            }
        }
    }

    private fun stopLivePolling() {
        livePollingJob?.cancel()
        livePollingJob = null
    }

    /**
     * Captures a frame from the SINGLE persistent [VirtualDisplay] + [ImageReader] without
     * recreating either resource. Applies throttling and respects pause/revocation states.
     */
    suspend fun captureSingleFrame(forceFresh: Boolean = false): Bitmap? {
        val pipeline = persistentPipeline
        if (mediaProjection == null || pipeline == null || !ScreenCaptureSessionHolder.isProjectionActive.value || isPaused) {
            return null
        }

        val now = System.currentTimeMillis()
        if (!forceFresh && (now - lastFrameCapturedAtMs) < MIN_FRAME_INTERVAL_MS) {
            val cached = cachedRecentBitmap
            if (cached != null && !cached.isRecycled) {
                return cached.copy(Bitmap.Config.ARGB_8888, false)
            }
        }

        val captured = suspendCancellableCoroutine<Bitmap?> { cont: CancellableContinuation<Bitmap?> ->
            var finished = false
            val timeoutRunnable = Runnable {
                if (!finished) {
                    finished = true
                    if (cont.isActive) cont.resume(null)
                }
            }
            mainHandler.postDelayed(timeoutRunnable, 2500L)

            cont.invokeOnCancellation {
                finished = true
                mainHandler.removeCallbacks(timeoutRunnable)
            }

            pipeline.acquireNextBitmap { bitmap ->
                if (!finished) {
                    finished = true
                    mainHandler.removeCallbacks(timeoutRunnable)
                    if (cont.isActive) cont.resume(bitmap)
                } else if (bitmap != null && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }

        if (captured == null) {
            ScreenCaptureSessionHolder.updateStatus {
                it.copy(captureError = "No new visual frame available from display surface.")
            }
            return null
        }

        val captureTs = System.currentTimeMillis()
        lastFrameCapturedAtMs = captureTs
        val activeAppLabel = HumeraAccessibilityService.latestScreenContext.value?.applicationName
            ?.takeIf { it.isNotBlank() }
            ?: ScreenCaptureSessionHolder.screenVisionStatus.value.capturedAppLabel

        val isSecureBlackout = ScreenCaptureSessionHolder.isFrameLikelySecureBlackout(captured)
        if (!isSecureBlackout) {
            // Keep a throttled copy safely managed in cache
            clearCachedBitmap()
            cachedRecentBitmap = try {
                captured.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Exception) {
                null
            }
        }

        ScreenCaptureSessionHolder.updateStatus { status ->
            status.copy(
                capturedAppLabel = activeAppLabel,
                lastFrameAtMs = captureTs,
                captureError = if (isSecureBlackout) {
                    "Protected window (FLAG_SECURE) blocked visual capture."
                } else {
                    null
                },
                framesCapturedCount = status.framesCapturedCount + 1
            )
        }

        HumeraDiagnosticsLogger.log(
            type = DiagnosticEventType.SCREEN_FRAME_CAPTURED,
            message = if (isSecureBlackout) "Captured protected FLAG_SECURE blackout frame" else "Captured screen vision frame",
            metadata = mapOf(
                "size" to "${captured.width}x${captured.height}",
                "secureBlackout" to isSecureBlackout.toString(),
                "virtualDisplaysCreated" to ScreenCaptureSessionHolder.virtualDisplayCreationCount.toString()
            )
        )
        return captured
    }

    private fun stopProjectionAndSelf(reason: String) {
        stopLivePolling()
        isPaused = false
        liveModeEnabled = false
        releasePersistentPipeline()
        val projection = mediaProjection
        val callback = projectionCallback
        mediaProjection = null
        projectionCallback = null
        try {
            if (projection != null && callback != null) {
                projection.unregisterCallback(callback)
            }
            projection?.stop()
        } catch (_: Exception) {
        }
        ScreenCaptureSessionHolder.activeService = null
        ScreenCaptureSessionHolder.setActive(false, reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopProjectionAndSelf("Screen capture stopped when app task closed.")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        stopLivePolling()
        releasePersistentPipeline()
        ScreenCaptureSessionHolder.activeService = null
        ScreenCaptureSessionHolder.setActive(false, "Screen capture service destroyed.")
        try {
            val projection = mediaProjection
            val callback = projectionCallback
            if (projection != null && callback != null) {
                projection.unregisterCallback(callback)
            }
            projection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        projectionCallback = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(paused = isPaused, live = liveModeEnabled))
    }

    private fun buildNotification(paused: Boolean, live: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Humera Screen Vision",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseResumeIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, ScreenCaptureService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = when {
            paused -> "Humera Screen Vision Paused"
            live -> "Humera Live Screen Vision Active"
            else -> "Humera Screen Vision Ready"
        }
        val body = when {
            paused -> "Screen sharing is paused. Tap Resume or Stop Sharing."
            live -> "Low-frequency live screen vision active. Secure windows stay protected."
            else -> "On-demand persistent screen capture ready. Secure windows stay protected."
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "Resume" else "Pause",
                pauseResumeIntent
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Sharing", stopIntent)
            .build()
    }
}
