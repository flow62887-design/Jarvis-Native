package com.jarvisvoice.app.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.jarvisvoice.app.MainActivity
import com.jarvisvoice.app.R
import com.jarvisvoice.app.util.JarvisLog
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Delivers a fired reminder — defect 26 (Phase 3, part 2).
 *
 * Triggered either by the exact alarm set in [ReminderScheduler] (explicit
 * [PendingIntent] to this receiver) or by [ReminderWorker] (WorkManager
 * fallback). Both paths call [ReminderDelivery.deliver], so there is a
 * single delivery implementation:
 * 1. the reminder is removed from storage (it has fired — it must not
 *    fire again after the next reboot);
 * 2. a high-priority notification is posted with the reminder text
 *    (this is the reliable channel — it works even if TTS has no Arabic
 *    voice installed or the phone is locked);
 * 3. the reminder is spoken once with a short-lived TextToSpeech instance
 *    ("تذكير: ..."), best-effort: any TTS failure is logged and the
 *    notification still stands.
 *
 * Manifest note (for the coordinator — the manifest is NOT one of this
 * task's files): this receiver must be declared, exported=false, with NO
 * intent-filter (it only ever receives explicit intents from our own
 * PendingIntent):
 * ```
 * <receiver android:name=".offline.ReminderReceiver" android:exported="false" />
 * ```
 * Without that entry the exact-alarm path cannot fire on a real device.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ReminderDelivery.ACTION_REMINDER_FIRED) return
        val id = intent.getStringExtra(ReminderDelivery.EXTRA_REMINDER_ID) ?: return
        val text = intent.getStringExtra(ReminderDelivery.EXTRA_REMINDER_TEXT) ?: "تذكير"
        // TTS init is asynchronous: keep the receiver alive until delivery ends.
        val pending = goAsync()
        Thread({
            try {
                ReminderDelivery.deliver(context.applicationContext, id, text)
            } catch (e: Exception) {
                JarvisLog.e("ReminderReceiver", "failed to deliver reminder $id", e)
            } finally {
                pending.finish()
            }
        }, "reminder-deliver").start()
    }
}

object ReminderDelivery {
    private const val TAG = "ReminderDelivery"

    const val ACTION_REMINDER_FIRED = "com.jarvisvoice.app.REMINDER_FIRED"
    const val EXTRA_REMINDER_ID = "reminder_id"
    const val EXTRA_REMINDER_TEXT = "reminder_text"
    const val CHANNEL_ID = "jarvis_reminders"

    /** One request code per reminder id, so alarms never overwrite each other. */
    fun requestCodeFor(id: String): Int = id.hashCode() and 0x7fffffff

    /** The explicit PendingIntent the AlarmManager fires for [reminder]. */
    fun buildPendingIntent(context: Context, reminder: Reminder): PendingIntent {
        val intent = Intent(context.applicationContext, ReminderReceiver::class.java)
            .setAction(ACTION_REMINDER_FIRED)
            .putExtra(EXTRA_REMINDER_ID, reminder.id)
            .putExtra(EXTRA_REMINDER_TEXT, reminder.text)
        return PendingIntent.getBroadcast(
            context.applicationContext,
            requestCodeFor(reminder.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Full delivery: remove from storage, post the notification, then speak.
     * Never throws — a delivery failure must not crash the receiver/worker.
     */
    fun deliver(context: Context, reminderId: String, text: String) {
        val appContext = context.applicationContext
        try {
            ReminderStore.remove(appContext, reminderId)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not remove fired reminder $reminderId from storage", e)
        }
        notify(appContext, text)
        speak(appContext, text)
    }

    /** High-priority notification; tapping it opens the app. */
    fun notify(context: Context, text: String) {
        try {
            val appContext = context.applicationContext
            val notificationManager =
                appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                notificationManager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "تذكيرات جارفيس",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply { description = "تنبيهات التذكيرات" }
                )
            }
            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingOpen = PendingIntent.getActivity(
                appContext, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("تذكير من جارفيس")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pendingOpen)
                .setAutoCancel(true)
                .build()
            notificationManager.notify(
                (System.currentTimeMillis() % 2_000_000_000).toInt(),
                notification
            )
        } catch (e: Exception) {
            // NotificationManager.notify() without POST_NOTIFICATIONS on API 33+
            // drops the notification instead of throwing, but stay defensive.
            JarvisLog.e(TAG, "could not post reminder notification", e)
        }
    }

    /**
     * Speaks the reminder once ("تذكير: ...") with a throwaway TTS engine.
     * Best-effort: waits at most 15 seconds for the utterance, then shuts
     * the engine down. Any failure is logged; the notification (above)
     * is the reliable channel.
     */
    private fun speak(context: Context, text: String) {
        var tts: TextToSpeech? = null
        try {
            val done = CountDownLatch(1)
            val listener = object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    done.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    done.countDown()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    JarvisLog.w(TAG, "reminder TTS error for $utteranceId: code $errorCode")
                    done.countDown()
                }
            }
            tts = TextToSpeech(context.applicationContext) { status ->
                try {
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.language = Locale("ar")
                        tts?.setOnUtteranceProgressListener(listener)
                        tts?.speak(
                            "تذكير: $text",
                            TextToSpeech.QUEUE_FLUSH, null, "jarvis-reminder"
                        )
                    } else {
                        JarvisLog.w(TAG, "reminder TTS init failed with status $status")
                        done.countDown()
                    }
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "reminder TTS speak failed", e)
                    done.countDown()
                }
            }
            done.await(15, TimeUnit.SECONDS)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "reminder speak failed", e)
        } finally {
            try {
                tts?.stop()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error stopping reminder TTS", e)
            }
            try {
                tts?.shutdown()
            } catch (e: Exception) {
                JarvisLog.w(TAG, "error shutting down reminder TTS", e)
            }
        }
    }
}
