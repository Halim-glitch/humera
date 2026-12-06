package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.data.local.HumeraPreferencesRepository
import com.example.domain.models.AssistantState
import com.example.floating.overlay.FloatingBubbleController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "humera_assistant_core"
private const val NOTIFICATION_ID = 2041

object HumeraServiceBus {
    private val _isForegroundRunning = MutableStateFlow(false)
    val isForegroundRunning: StateFlow<Boolean> = _isForegroundRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _currentState = MutableStateFlow(AssistantState.IDLE)
    val currentState: StateFlow<AssistantState> = _currentState.asStateFlow()

    internal fun setRunning(running: Boolean) {
        _isForegroundRunning.value = running
    }

    internal fun setPaused(paused: Boolean) {
        _isPaused.value = paused
        _currentState.value = if (paused) AssistantState.PAUSED else AssistantState.IDLE
    }

    fun publishState(state: AssistantState) {
        _currentState.value = state
    }
}

class HumeraForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.example.humera.SERVICE_START"
        const val ACTION_TOGGLE_PAUSE = "com.example.humera.SERVICE_TOGGLE_PAUSE"
        const val ACTION_STOP = "com.example.humera.SERVICE_STOP"
        const val EXTRA_LAUNCH_VOICE = "launch_voice"
        const val EXTRA_OPEN_SETTINGS = "open_settings"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefsRepo: HumeraPreferencesRepository
    private var bubbleController: FloatingBubbleController? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefsRepo = HumeraPreferencesRepository(applicationContext)
        bubbleController = FloatingBubbleController(
            context = this,
            onSingleTap = { openMainActivity(launchVoice = false, openSettings = false) },
            onDoubleTap = { openMainActivity(launchVoice = true, openSettings = false) },
            onLongPress = { openMainActivity(launchVoice = false, openSettings = true) },
            onSwipeDismiss = {
                serviceScope.launch {
                    prefsRepo.updateSettings { it.copy(floatingBubbleEnabled = false) }
                }
            },
            onPositionChanged = { x, y ->
                serviceScope.launch { prefsRepo.saveBubblePosition(x, y) }
            }
        )

        serviceScope.launch {
            prefsRepo.settingsFlow.collectLatest { settings ->
                if (settings.floatingBubbleEnabled) {
                    bubbleController?.show(
                        sizeDp = settings.bubbleSizeDp,
                        alpha = settings.bubbleAlpha,
                        speed = settings.animationSpeed,
                        edgeSnap = settings.edgeSnappingEnabled,
                        posX = settings.bubblePosX,
                        posY = settings.bubblePosY,
                        state = HumeraServiceBus.currentState.value
                    )
                } else {
                    bubbleController?.hide()
                }
            }
        }

        serviceScope.launch {
            HumeraServiceBus.currentState.collectLatest { state ->
                bubbleController?.updateState(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                bubbleController?.hide()
                HumeraServiceBus.setRunning(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                val nextPaused = !HumeraServiceBus.isPaused.value
                HumeraServiceBus.setPaused(nextPaused)
                updateNotification()
                return START_STICKY
            }
            else -> {
                HumeraServiceBus.setRunning(true)
                val notification = buildNotification(HumeraServiceBus.isPaused.value)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        return START_STICKY
    }

    private fun openMainActivity(launchVoice: Boolean, openSettings: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_LAUNCH_VOICE, launchVoice)
            putExtra(EXTRA_OPEN_SETTINGS, openSettings)
        }
        startActivity(intent)
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(HumeraServiceBus.isPaused.value))
    }

    private fun buildNotification(isPaused: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Humera Assistant Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val openPending = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pausePending = PendingIntent.getService(
            this,
            11,
            Intent(this, HumeraForegroundService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPending = PendingIntent.getService(
            this,
            12,
            Intent(this, HumeraForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (isPaused) "Humera Paused" else "Humera AI Active")
            .setContentText(
                if (isPaused) "Tap Resume to re-enable floating assistant controls."
                else "Floating assistant & rapid voice actions ready."
            )
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_view, "Open", openPending)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (isPaused) "Resume" else "Pause",
                pausePending
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .build()
    }

    override fun onDestroy() {
        bubbleController?.hide()
        HumeraServiceBus.setRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }
}
