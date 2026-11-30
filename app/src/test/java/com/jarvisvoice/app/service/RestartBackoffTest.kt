package com.jarvisvoice.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [RestartBackoff] — the pure backoff math used to retry
 * the wake-word loop after a transient error. Runs on the JVM, no Android
 * needed.
 */
class RestartBackoffTest {

    @Test
    fun `first retry waits one second`() {
        assertEquals(1_000L, RestartBackoff.delayMs(1))
    }

    @Test
    fun `delay doubles per attempt`() {
        assertEquals(2_000L, RestartBackoff.delayMs(2))
        assertEquals(4_000L, RestartBackoff.delayMs(3))
        assertEquals(8_000L, RestartBackoff.delayMs(4))
        assertEquals(16_000L, RestartBackoff.delayMs(5))
    }

    @Test
    fun `delay caps at thirty seconds`() {
        assertEquals(30_000L, RestartBackoff.delayMs(6))
        assertEquals(30_000L, RestartBackoff.delayMs(10))
        assertEquals(30_000L, RestartBackoff.delayMs(100))
    }

    @Test
    fun `attempt below one is treated as the first retry`() {
        assertEquals(1_000L, RestartBackoff.delayMs(0))
        assertEquals(1_000L, RestartBackoff.delayMs(-3))
    }
}
