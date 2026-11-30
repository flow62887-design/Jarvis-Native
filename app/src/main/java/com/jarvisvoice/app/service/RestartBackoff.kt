package com.jarvisvoice.app.service

/**
 * Pure backoff math for retrying the wake-word loop after a transient
 * error (mic/STT hiccup). Extracted into a pure function so it can be
 * unit-tested without Android: see `RestartBackoffTest`.
 *
 * Delay doubles per attempt (1s, 2s, 4s, 8s, 16s) and caps at 30s so a
 * broken mic does not spin the service in a tight restart loop, while a
 * passing glitch recovers within a second or two.
 */
object RestartBackoff {

    /** Delay before the first retry. */
    const val BASE_DELAY_MS = 1_000L

    /** Hard cap: retries never wait longer than this between attempts. */
    const val MAX_DELAY_MS = 30_000L

    /**
     * Delay in milliseconds before retry number [attempt] (1-based; values
     * below 1 are treated as the first retry).
     */
    fun delayMs(attempt: Int): Long {
        val clamped = attempt.coerceAtLeast(1)
        // 2^(attempt-1), capped so the shift never overflows the cap math:
        // attempt 6 already exceeds MAX_DELAY_MS (32s), so clamp at 5.
        val shift = minOf(clamped - 1, 5)
        return minOf(BASE_DELAY_MS shl shift, MAX_DELAY_MS)
    }
}
