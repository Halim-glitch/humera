package com.example.screen.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val TAG = "ScreenCaptureService"
private const val CHANNEL_ID = "humera_screen_capture"
private const val NOTIFICATION_ID = 2042

object ScreenCaptureSessionHolder {
    @Volatile
    var activeService: ScreenCaptureService? = null

    private val _isProjectionActive = MutableStateFlow(false)
    val isProjectionActive: StateFlow<Boolean> = _isProjectionActive.asStateFlow()

    private val _lastTerminationReason = MutableStateFlow<String?>(null)
    val lastTerminationReason: StateFlow<String?> = _lastTerminationReason.asStateFlow()

    internal fun setActive(active: Boolean, terminationReason: String? = null) {
        _isProjectionActive.value = active
        if (!active && terminationReason != null) {
            _lastTerminationReason.value = terminationReason
        } else if (active) {
            _lastTerminationReason.value = null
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
        _isProjectionActive.value = false
        _lastTerminationReason.value = null
    }
}

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.humera.SCREEN_CAPTURE_START"
        const val ACTION_STOP = "com.example.humera.SCREEN_CAPTURE_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
    }

    private var mediaProjection: MediaProjection? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProjectionAndSelf("Screen sharing stopped by user.")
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

                if (resultData == null) {
                    stopProjectionAndSelf("Missing MediaProjection user consent token.")
                    return START_NOT_STICKY
                }

                val notification = buildNotification()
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
                    mediaProjection?.stop()
                    val projection = mpm.getMediaProjection(resultCode, resultData)
                    projection?.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() {
                            Log.i(TAG, "MediaProjection session revoked or stopped by system")
                            mediaProjection = null
                            ScreenCaptureSessionHolder.activeService = null
                            ScreenCaptureSessionHolder.setActive(false, "Screen capture permission was revoked or ended.")
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }

                        override fun onCapturedContentResize(width: Int, height: Int) {
                            Log.d(TAG, "Captured display resized to ${width}x${height}")
                        }
                    }, mainHandler)
                    mediaProjection = projection
                    ScreenCaptureSessionHolder.activeService = if (projection != null) this else null
                    ScreenCaptureSessionHolder.setActive(projection != null)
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

    private fun resolveCaptureDimensions(): Triple<Int, Int, Int> {
        val dm = resources.displayMetrics
        val (fullW, fullH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            dm.widthPixels to dm.heightPixels
        }
        val targetW = (fullW / 2).coerceIn(360, 1080)
        val targetH = (fullH / 2).coerceIn(360, 1920)
        return Triple(targetW, targetH, dm.densityDpi)
    }

    suspend fun captureSingleFrame(): Bitmap? = suspendCancellableCoroutine { cont ->
        val projection = mediaProjection
        if (projection == null || !ScreenCaptureSessionHolder.isProjectionActive.value) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }

        val (width, height, density) = resolveCaptureDimensions()
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        var virtualDisplay: VirtualDisplay? = null
        var finished = false
        var timeoutRunnable: Runnable? = null

        fun cleanup() {
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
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

        imageReader.setOnImageAvailableListener({ reader ->
            if (finished) return@setOnImageAvailableListener
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            finished = true
            val bitmap = try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val paddedWidth = width + (rowPadding / pixelStride)
                val raw = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                raw.copyPixelsFromBuffer(buffer)
                if (paddedWidth != width) {
                    val cropped = Bitmap.createBitmap(raw, 0, 0, width, height)
                    raw.recycle()
                    cropped
                } else {
                    raw
                }
            } catch (e: Exception) {
                Log.e(TAG, "Bitmap conversion failed", e)
                null
            } finally {
                image.close()
                cleanup()
            }
            if (cont.isActive) cont.resume(bitmap)
        }, mainHandler)

        try {
            // AUTO_MIRROR strictly respects FLAG_SECURE and never bypasses Android secure windows
            virtualDisplay = projection.createVirtualDisplay(
                "HumeraScreenVision",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                mainHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "VirtualDisplay creation failed", e)
            cleanup()
            if (cont.isActive) cont.resume(null)
            return@suspendCancellableCoroutine
        }

        val timeout = Runnable {
            if (!finished) {
                finished = true
                cleanup()
                if (cont.isActive) cont.resume(null)
            }
        }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 3000L)

        cont.invokeOnCancellation {
            finished = true
            cleanup()
        }
    }

    private fun stopProjectionAndSelf(reason: String) {
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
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
        ScreenCaptureSessionHolder.activeService = null
        ScreenCaptureSessionHolder.setActive(false, "Screen capture service destroyed.")
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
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
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Humera Screen Vision Active")
            .setContentText("On-demand screen analysis ready. Secure windows stay protected.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Sharing", stopIntent)
            .build()
    }
}
