package com.jarvisvoice.app.voice

import android.content.Context
import com.jarvisvoice.app.device.DeviceActions
import com.jarvisvoice.app.offline.OfflineStt

/**
 * Wake-word listener: runs [OfflineStt] continuously and fires [Listener.onWake]
 * when the transcript contains "جارفيس" (or a common mishearing).
 *
 * Straight Kotlin port of `WakeWord.java` (4.21.7) — behaviour unchanged.
 * The remainder of the utterance after the wake word is passed to the listener,
 * so "يا جارفيس افتح الواتساب" wakes with remainder "افتح الواتساب".
 */
class WakeWord(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onError(message: String)
        fun onWake(remainder: String)
    }

    companion object {
        /** Wake word plus the mishearings the STT commonly produces. */
        private val WAKE_FORMS = arrayOf("يا جارفيس", "يا جارفس", "جارفيس", "جارفس")
    }

    private val ctx: Context = context.applicationContext

    @Volatile
    private var active = false
    private var stt: OfflineStt? = null

    fun start() {
        if (active) return
        active = true
        val offlineStt = OfflineStt()
        offlineStt.init(ctx)
        stt = offlineStt
        offlineStt.start(object : OfflineStt.Listener {
            override fun onPartial(text: String) = Unit

            override fun onText(text: String) {
                check(text)
            }

            override fun onError(message: String) {
                if (active) {
                    stop()
                    listener.onError(message)
                }
            }

            override fun onStatus(message: String) = Unit
        })
    }

    private fun check(text: String?) {
        if (!active || text == null) return
        val normalized = DeviceActions.normalizeArabic(text)
        for (form in WAKE_FORMS) {
            val index = normalized.indexOf(form)
            if (index >= 0) {
                val remainder = normalized.substring(index + form.length).trim()
                stop()
                listener.onWake(remainder)
                return
            }
        }
    }

    fun stop() {
        active = false
        val offlineStt = stt
        stt = null
        offlineStt?.close()
    }
}
