package com.jarvisvoice.app.voice

/**
 * Speech gate: decides which mic frames reach the recognizer, so background
 * noise alone does not feed the STT.
 *
 * Straight Kotlin port of `SpeechGate.java` (4.21.7) — behaviour unchanged.
 * [lastRms] stays public: Phase 3's Orb reads it to draw the live mic waveform.
 *
 * - `level` 0 = always open (no gating); 1/2/3 = increasingly strict RMS
 *   thresholds (0.008 / 0.02 / 0.045). Once speech crosses the threshold the
 *   gate stays open for [HANGOVER_MS] afterwards.
 * - Push-to-talk mode: when [pttMode] is on, frames pass only while [pttHeld]
 *   (or for [PTT_TAIL_MS] after release).
 */
class SpeechGate {

    companion object {
        const val HANGOVER_MS = 700L
        const val PTT_TAIL_MS = 800L

        @JvmField
        @Volatile
        var pttMode: Boolean = false

        @JvmField
        @Volatile
        var pttHeld: Boolean = false

        @JvmField
        @Volatile
        var pttReleasedAt: Long = 0L

        @JvmField
        @Volatile
        var level: Int = 0

        /** RMS of the most recent mic frame — read by the Phase 3 Orb waveform. */
        @JvmField
        @Volatile
        var lastRms: Float = 0.0f

        fun thresholdFor(level: Int): Float = when (level) {
            1 -> 0.008f
            2 -> 0.02f
            3 -> 0.045f
            else -> 0.0f
        }

        fun rms(samples: ShortArray, count: Int): Float {
            if (count <= 0) return 0.0f
            var sum = 0.0
            for (i in 0 until count) {
                val v = samples[i] / 32768.0
                sum += v * v
            }
            return kotlin.math.sqrt(sum / count).toFloat()
        }

        fun pttDown() {
            pttHeld = true
        }

        fun pttUp(now: Long) {
            pttHeld = false
            pttReleasedAt = now
        }
    }

    private var openUntil: Long = 0

    fun pass(samples: ShortArray, count: Int, now: Long): Boolean {
        val frameRms = rms(samples, count)
        lastRms = frameRms
        if (pttMode && !pttHeld && now >= pttReleasedAt + PTT_TAIL_MS) return false
        val threshold = thresholdFor(level)
        if (threshold <= 0.0f) return true
        if (frameRms >= threshold) openUntil = now + HANGOVER_MS
        return now < openUntil
    }
}
