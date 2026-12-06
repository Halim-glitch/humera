package com.example.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.core.database.SensitiveDataGuard
import com.example.domain.models.ActiveNotificationItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class HumeraNotificationListenerService : NotificationListenerService() {

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _notifications = MutableStateFlow<List<ActiveNotificationItem>>(emptyList())
        val notifications: StateFlow<List<ActiveNotificationItem>> = _notifications.asStateFlow()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        refreshNotifications()
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    private fun refreshNotifications() {
        val active = try {
            activeNotifications.orEmpty()
        } catch (_: Exception) {
            emptyArray()
        }

        val pm = packageManager
        val list = active.mapNotNull { sbn ->
            if (sbn.packageName == packageName) return@mapNotNull null
            val extras = sbn.notification?.extras ?: return@mapNotNull null
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (title.isBlank() && text.isBlank()) return@mapNotNull null

            val combined = "$title $text"
            val safeText = if (SensitiveDataGuard.containsSensitiveSecret(combined)) {
                "[Sensitive notification content redacted]"
            } else {
                text
            }
            val appName = try {
                pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
            } catch (_: Exception) {
                sbn.packageName
            }
            ActiveNotificationItem(
                id = sbn.key,
                packageName = sbn.packageName,
                appName = appName,
                title = title.ifBlank { appName },
                text = safeText,
                postTime = sbn.postTime
            )
        }.sortedByDescending { it.postTime }.take(25)

        _notifications.value = list
    }
}
