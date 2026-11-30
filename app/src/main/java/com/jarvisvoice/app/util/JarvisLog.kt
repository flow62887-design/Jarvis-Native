package com.jarvisvoice.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Central logger for the whole Jarvis 5.0 codebase (defect 14).
 *
 * All log lines go to logcat with the tag `Jarvis:<tag>` so the whole app can
 * be filtered with a single `adb logcat -s Jarvis:*`. [e] additionally
 * appends to a bounded on-device error log (`filesDir/jarvis_errors.log`,
 * max [MAX_ERROR_LOG_BYTES]) so a failure leaves a trace even when nobody is
 * watching logcat — the old code showed crashes only as a dialog asking the
 * user to photograph the screen.
 *
 * Call [init] once from [com.jarvisvoice.app.JarvisApp.onCreate]; until then
 * the file sink is silently inactive (logcat always works). File I/O never
 * throws to callers: every failure is swallowed after one logcat line.
 *
 * RULE FOR THE WHOLE CODEBASE: **no empty catch blocks anywhere.** Every
 * catch must log with context, e.g.:
 *
 * ```kotlin
 * try {
 *     doSomethingRisky()
 * } catch (e: Exception) {
 *     JarvisLog.e("LiveSession", "failed to parse server message: $raw", e)
 * }
 * ```
 *
 * Silent `catch (Throwable) {}` blocks were defect 14: corrupted server
 * messages, failed model loads and dropped commands vanished without a trace.
 */
object JarvisLog {

    /** Max size of the on-device error log; older lines are dropped on overflow. */
    const val MAX_ERROR_LOG_BYTES: Long = 64L * 1024L

    /** Bytes kept when the log overflows (the newest half of the file). */
    private const val KEEP_BYTES: Long = MAX_ERROR_LOG_BYTES / 2

    private const val ERROR_LOG_NAME = "jarvis_errors.log"

    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    /**
     * Must be called once at app start (from `JarvisApp.onCreate`) so the
     * error-file sink knows where to write. Safe to call more than once.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun d(tag: String, message: String) {
        Log.d("Jarvis:$tag", message)
    }

    fun i(tag: String, message: String) {
        Log.i("Jarvis:$tag", message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.w("Jarvis:$tag", message, throwable)
        } else {
            Log.w("Jarvis:$tag", message)
        }
    }

    /**
     * Logs to logcat and appends to the bounded on-device error log.
     * Never throws.
     */
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e("Jarvis:$tag", message, throwable)
        } else {
            Log.e("Jarvis:$tag", message)
        }
        appendToErrorLog(tag, message, throwable)
    }

    private fun appendToErrorLog(tag: String, message: String, throwable: Throwable?) {
        val context = appContext ?: return
        synchronized(lock) {
            try {
                val file = File(context.filesDir, ERROR_LOG_NAME)
                val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(Date())
                val line = buildString {
                    append(timestamp)
                    append(" E/Jarvis:").append(tag).append(": ").append(message)
                    if (throwable != null) {
                        append(" | ")
                        append(throwable.javaClass.simpleName)
                        append(": ")
                        append(throwable.message)
                    }
                    append('\n')
                }
                file.appendText(line)
                truncateIfNeeded(file)
            } catch (_: Exception) {
                // The file sink must never crash the caller; logcat already
                // has the entry. One attempt is enough — do not retry.
                Log.w("Jarvis:JarvisLog", "could not append to $ERROR_LOG_NAME")
            }
        }
    }

    /**
     * Keeps the error log bounded: when it exceeds [MAX_ERROR_LOG_BYTES],
     * drops the oldest lines and keeps roughly the newest [KEEP_BYTES],
     * starting at a line boundary so no partial line survives.
     */
    private fun truncateIfNeeded(file: File) {
        try {
            if (!file.exists() || file.length() <= MAX_ERROR_LOG_BYTES) return
            val bytes = file.readBytes()
            val drop = (bytes.size - KEEP_BYTES).toInt().coerceAtLeast(0)
            var start = drop
            while (start < bytes.size && bytes[start] != '\n'.code.toByte()) {
                start++
            }
            if (start < bytes.size) start++ // skip the newline itself
            val kept = if (start < bytes.size) {
                bytes.copyOfRange(start, bytes.size)
            } else {
                ByteArray(0)
            }
            file.writeBytes(kept)
        } catch (_: Exception) {
            Log.w("Jarvis:JarvisLog", "could not truncate $ERROR_LOG_NAME")
        }
    }
}
