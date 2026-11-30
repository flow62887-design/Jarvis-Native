package com.jarvisvoice.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.offline.ReminderScheduler
import com.jarvisvoice.app.util.JarvisLog

/**
 * JarvisVoice 5.0 — boot / update receiver (NEW, defect 11).
 *
 * 4.21.7 had no `BOOT_COMPLETED` receiver at all, so after a phone restart
 * always-listening never came back on its own. This receiver restarts
 * [VoiceService] as a foreground service when the user had always-listening
 * enabled ([VoiceService.KEY_ALWAYS_LISTENING]); otherwise it does nothing.
 *
 * Declared in the manifest (exported=false) for `BOOT_COMPLETED` and
 * `MY_PACKAGE_REPLACED` (the app was just updated — same resume logic).
 * Starting a foreground service from these two broadcasts is one of the
 * system's allowed background-start cases, so no `WorkManager` detour is
 * needed; a failure is still logged rather than crashing the receiver.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        // Defect 26 (Phase 3): reminders must survive a reboot — re-register
        // every stored reminder's alarm (or its WorkManager fallback).
        // This is independent of always-listening: a user can have reminders
        // with listening off. Runs before the early return below on purpose.
        try {
            val rescheduled = ReminderScheduler.rescheduleAll(context)
            if (rescheduled > 0) {
                JarvisLog.i(TAG, "re-registered $rescheduled reminder(s) after $action")
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to re-register reminders after $action", e)
        }
        try {
            val alwaysListening = context
                .getSharedPreferences(VoiceService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(VoiceService.KEY_ALWAYS_LISTENING, false)
            if (!alwaysListening) {
                JarvisLog.i(TAG, "ignoring $action: always-listening is off")
                return
            }
            val serviceIntent = Intent(context, VoiceService::class.java)
                .setAction(VoiceService.ACTION_WAKE_ON)
            ContextCompat.startForegroundService(context, serviceIntent)
            JarvisLog.i(TAG, "always-listening was on; restarting VoiceService after $action")
        } catch (e: Exception) {
            // A receiver must never crash the system broadcast dispatch.
            JarvisLog.e(TAG, "failed to restart VoiceService after $action", e)
        }
    }
}
