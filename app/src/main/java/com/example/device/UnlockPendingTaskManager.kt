package com.example.device

import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger
import com.example.domain.models.PendingUnlockTask
import com.example.domain.models.UnlockResumeState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Manages user-initiated tasks queued to run immediately AFTER Android's native keyguard
 * unlock succeeds (`KeyguardManager.requestDismissKeyguard` / `ACTION_USER_PRESENT`).
 *
 * Security guarantee:
 * - Never reads, stores, or simulates PINs, passwords, patterns, or biometrics.
 * - Automatically expires pending tasks after [defaultExpiryMs] so stale commands never run unexpectedly.
 */
class UnlockPendingTaskManager(
    private val defaultExpiryMs: Long = 60_000L
) {
    private val _pendingTask = MutableStateFlow<PendingUnlockTask?>(null)
    val pendingTask: StateFlow<PendingUnlockTask?> = _pendingTask.asStateFlow()

    private val _resumeState = MutableStateFlow(UnlockResumeState.NONE)
    val resumeState: StateFlow<UnlockResumeState> = _resumeState.asStateFlow()

    @Synchronized
    fun queuePendingTask(
        commandText: String,
        speakReply: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        expiryMs: Long = defaultExpiryMs
    ): PendingUnlockTask {
        val task = PendingUnlockTask(
            id = "unlock_${UUID.randomUUID().toString().take(8)}",
            commandText = commandText.trim(),
            createdAtMs = nowMs,
            expiresAtMs = nowMs + expiryMs.coerceAtLeast(5_000L),
            state = UnlockResumeState.WAITING_FOR_USER_AUTH,
            speakReply = speakReply
        )
        _pendingTask.value = task
        _resumeState.value = UnlockResumeState.WAITING_FOR_USER_AUTH
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.KEYGUARD_UNLOCK_EVENT,
            "Queued pending post-unlock task",
            metadata = mapOf("hasCommand" to commandText.isNotBlank().toString())
        )
        return task
    }

    /**
     * Called when Android reports keyguard dismissal succeeded (`onDismissSucceeded` or `ACTION_USER_PRESENT`).
     * Returns the valid pending task once and marks it resumed, or null if none/expired.
     */
    @Synchronized
    fun consumePendingTaskOnUnlock(nowMs: Long = System.currentTimeMillis()): PendingUnlockTask? {
        val current = _pendingTask.value ?: return null
        if (current.state != UnlockResumeState.WAITING_FOR_USER_AUTH) return null
        if (current.isExpired(nowMs)) {
            _pendingTask.value = current.copy(state = UnlockResumeState.EXPIRED)
            _resumeState.value = UnlockResumeState.EXPIRED
            HumeraDiagnosticsLogger.log(
                DiagnosticEventType.KEYGUARD_UNLOCK_EVENT,
                "Pending post-unlock task expired before unlock completed"
            )
            return null
        }
        val resumed = current.copy(state = UnlockResumeState.RESUMED)
        _pendingTask.value = null
        _resumeState.value = UnlockResumeState.RESUMED
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.KEYGUARD_UNLOCK_EVENT,
            "Android unlock confirmed — resuming pending task"
        )
        return resumed
    }

    @Synchronized
    fun markCancelled(reason: String = "Unlock cancelled by user") {
        val current = _pendingTask.value
        if (current != null) {
            _pendingTask.value = null
        }
        _resumeState.value = UnlockResumeState.CANCELLED
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.KEYGUARD_UNLOCK_EVENT,
            reason
        )
    }

    @Synchronized
    fun clear() {
        _pendingTask.value = null
        _resumeState.value = UnlockResumeState.NONE
    }
}
