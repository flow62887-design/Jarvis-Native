package com.jarvisvoice.app

import android.app.Application
import com.jarvisvoice.app.util.JarvisLog

/**
 * JarvisVoice 5.0 — Application.
 *
 * Skeleton (Phase 1). Dependency wiring, the Room memory database and the
 * WorkManager proactive engine are added in Phases 2-3.
 */
class JarvisApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // Enables the JarvisLog error-file sink (defect 14).
        JarvisLog.init(this)
    }
}
