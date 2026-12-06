package com.example

import android.app.Application
import android.content.Context
import com.example.runtime.HumeraAssistantRuntime

/**
 * Application entry point hosting the single shared [HumeraAssistantRuntime] used by both
 * [com.example.ui.HumeraViewModel] (foreground UI) and [com.example.service.HumeraForegroundService]
 * (always-available background assistant, wake-word, floating orb, and background command pipeline).
 */
class HumeraApplication : Application() {

    val runtime: HumeraAssistantRuntime by lazy {
        HumeraAssistantRuntime(this.applicationContext)
    }

    companion object {
        @Volatile
        private var fallbackRuntime: HumeraAssistantRuntime? = null

        fun getRuntime(context: Context): HumeraAssistantRuntime {
            val app = context.applicationContext
            if (app is HumeraApplication) {
                return app.runtime
            }
            return fallbackRuntime ?: synchronized(this) {
                fallbackRuntime ?: HumeraAssistantRuntime(app).also { fallbackRuntime = it }
            }
        }
    }
}
