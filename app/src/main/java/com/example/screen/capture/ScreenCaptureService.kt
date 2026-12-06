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

    internal fun setActive(active: Boolean) {
        _isProjectionActive.value = active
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
                stopProjectionAndSelf()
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
                    stopSelf()
                    return START_NOT_STICKY
                }

                val notification = buildNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }

                try {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    mediaProjection?.stop()
                    val projection = mpm.getMediaProjection(resultCode, resultData)
                    projection?.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() {
                            ScreenCaptureSessionHolder.setActive(false)
                            ScreenCaptureSessionHolder.activeService = null
                            stopSelf()
                        }
                    }, mainHandler)
                    mediaProjection = projection
                    ScreenCaptureSessionHolder.activeService = this
                    ScreenCaptureSessionHolder.setActive(projection != null)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize MediaProjection", e)
                    stopProjectionAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    suspend fun captureSingleFrame(): Bitmap? = suspendCancellableCoroutine { cont ->
        val projection = mediaProjection
        if (projection == null) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }

        val dm = resources.displayMetrics
        val width = (dm.widthPixels / 2).coerceAtLeast(360)
        val height = (dm.heightPixels / 2).coerceAtLeast(640)
        val density = dm.densityDpi

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        var virtualDisplay: VirtualDisplay? = null
        var finished = false

        fun cleanup() {
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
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
                val raw = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                raw.copyPixelsFromBuffer(buffer)
                Bitmap.createBitmap(raw, 0, 0, width, height)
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
        }

        mainHandler.postDelayed({
            if (!finished) {
                finished = true
                cleanup()
                if (cont.isActive) cont.resume(null)
            }
        }, 3000L)

        cont.invokeOnCancellation {
            finished = true
            cleanup()
        }
    }

    private fun stopProjectionAndSelf() {
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        ScreenCaptureSessionHolder.activeService = null
        ScreenCaptureSessionHolder.setActive(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        ScreenCaptureSessionHolder.activeService = null
        ScreenCaptureSessionHolder.setActive(false)
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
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
            .setContentText("Screen inspection is ready on your command. Tap Pause to stop.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Sharing", stopIntent)
            .build()
    }
}
