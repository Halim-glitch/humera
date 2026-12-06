package com.example.device

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import com.example.core.diagnostics.DiagnosticEventType
import com.example.core.diagnostics.HumeraDiagnosticsLogger

/**
 * Optional, explicitly user-enabled Device Admin receiver strictly scoped to `force-lock`.
 * Used ONLY as a fallback when Accessibility global lock is unavailable or disabled.
 * Never activated silently and never requests wipe, password, or enterprise policies.
 */
class HumeraDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.DEVICE_LOCK_RESULT,
            "Optional Humera Device Admin lock fallback enabled by user"
        )
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        HumeraDiagnosticsLogger.log(
            DiagnosticEventType.DEVICE_LOCK_RESULT,
            "Optional Humera Device Admin lock fallback disabled by user"
        )
    }
}
