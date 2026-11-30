package com.jarvisvoice.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [BatteryGuard] — the pure battery-guard decision logic
 * (defect 18). Runs on the JVM, no Android needed.
 *
 * [decide] mirrors a normal phone at noon, 80% battery, not charging,
 * screen on, duty cycle off — each test changes one input at a time.
 */
class BatteryGuardTest {

    /** Minutes since midnight for a 24h time. */
    private fun at(hour: Int, minute: Int = 0): Int = hour * 60 + minute

    /**
     * Decision with defaults: quiet hours off (23–7), low-battery pause on,
     * 80% battery, not charging, screen-on-only off, screen on, duty cycle
     * off in its ON phase, at noon.
     */
    private fun decide(
        quietHoursEnabled: Boolean = false,
        quietStartHour: Int = 23,
        quietEndHour: Int = 7,
        stopOnLowBattery: Boolean = true,
        batteryLevelPercent: Int = 80,
        isCharging: Boolean = false,
        listenScreenOnOnly: Boolean = false,
        screenOn: Boolean = true,
        dutyCycleEnabled: Boolean = false,
        dutyCycleOnPhase: Boolean = true,
        nowMinutes: Int = at(12),
    ): BatteryGuard.ListenDecision = BatteryGuard.shouldListenNow(
        quietHoursEnabled = quietHoursEnabled,
        quietStartHour = quietStartHour,
        quietEndHour = quietEndHour,
        stopOnLowBattery = stopOnLowBattery,
        batteryLevelPercent = batteryLevelPercent,
        isCharging = isCharging,
        listenScreenOnOnly = listenScreenOnOnly,
        screenOn = screenOn,
        dutyCycleEnabled = dutyCycleEnabled,
        dutyCycleOnPhase = dutyCycleOnPhase,
        nowMinutes = nowMinutes,
    )

    // ---- Defaults: nothing pauses listening -------------------------------

    @Test
    fun `defaults listen at noon on a healthy battery`() {
        val decision = decide()
        assertEquals(BatteryGuard.ListenState.LISTENING, decision.state)
        assertNull(decision.reason)
    }

    // ---- Quiet hours (default window 23:00-07:00) -------------------------

    @Test
    fun `quiet hours pause late at night`() {
        val decision = decide(quietHoursEnabled = true, nowMinutes = at(23, 30))
        assertEquals(BatteryGuard.ListenState.PAUSED, decision.state)
        assertEquals(BatteryGuard.PauseReason.QUIET_HOURS, decision.reason)
    }

    @Test
    fun `quiet hours wrap overnight to the early morning`() {
        val decision = decide(quietHoursEnabled = true, nowMinutes = at(2))
        assertEquals(BatteryGuard.ListenState.PAUSED, decision.state)
        assertEquals(BatteryGuard.PauseReason.QUIET_HOURS, decision.reason)
    }

    @Test
    fun `quiet hours still apply just before the end`() {
        assertEquals(
            BatteryGuard.ListenState.PAUSED,
            decide(quietHoursEnabled = true, nowMinutes = at(6, 59)).state,
        )
    }

    @Test
    fun `quiet hours end is exclusive so listening resumes at 07-00`() {
        val decision = decide(quietHoursEnabled = true, nowMinutes = at(7))
        assertEquals(BatteryGuard.ListenState.LISTENING, decision.state)
        assertNull(decision.reason)
    }

    @Test
    fun `quiet hours start is inclusive so listening stops at 23-00`() {
        assertEquals(
            BatteryGuard.ListenState.PAUSED,
            decide(quietHoursEnabled = true, nowMinutes = at(23)).state,
        )
    }

    @Test
    fun `just before quiet hours start listening continues`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(quietHoursEnabled = true, nowMinutes = at(22, 59)).state,
        )
    }

    @Test
    fun `quiet hours disabled means night listening continues`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(quietHoursEnabled = false, nowMinutes = at(2)).state,
        )
    }

    @Test
    fun `daytime window does not wrap`() {
        assertEquals(
            BatteryGuard.ListenState.PAUSED,
            decide(
                quietHoursEnabled = true, quietStartHour = 13, quietEndHour = 15,
                nowMinutes = at(14),
            ).state,
        )
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(
                quietHoursEnabled = true, quietStartHour = 13, quietEndHour = 15,
                nowMinutes = at(16),
            ).state,
        )
    }

    @Test
    fun `start equal to end means no quiet window at all`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(
                quietHoursEnabled = true, quietStartHour = 23, quietEndHour = 23,
                nowMinutes = at(23, 30),
            ).state,
        )
    }

    @Test
    fun `isInQuietHours handles wrap and non-wrap windows directly`() {
        assertTrue(BatteryGuard.isInQuietHours(at(0, 30), 23, 7))
        assertTrue(BatteryGuard.isInQuietHours(at(23, 30), 23, 7))
        assertFalse(BatteryGuard.isInQuietHours(at(12), 23, 7))
        assertFalse(BatteryGuard.isInQuietHours(at(7), 23, 7))
        assertTrue(BatteryGuard.isInQuietHours(at(14), 13, 15))
        assertFalse(BatteryGuard.isInQuietHours(at(15), 13, 15))
        assertFalse(BatteryGuard.isInQuietHours(at(10), 10, 10))
    }

    // ---- Low battery ------------------------------------------------------

    @Test
    fun `battery at the 15 percent threshold pauses`() {
        val decision = decide(batteryLevelPercent = 15)
        assertEquals(BatteryGuard.ListenState.PAUSED, decision.state)
        assertEquals(BatteryGuard.PauseReason.LOW_BATTERY, decision.reason)
    }

    @Test
    fun `battery one percent above the threshold keeps listening`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(batteryLevelPercent = 16).state,
        )
    }

    @Test
    fun `empty battery pauses`() {
        assertEquals(
            BatteryGuard.ListenState.PAUSED,
            decide(batteryLevelPercent = 0).state,
        )
    }

    @Test
    fun `charging resumes listening even on a low battery`() {
        val decision = decide(batteryLevelPercent = 5, isCharging = true)
        assertEquals(BatteryGuard.ListenState.LISTENING, decision.state)
        assertNull(decision.reason)
    }

    @Test
    fun `unknown battery level never counts as low`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(batteryLevelPercent = -1).state,
        )
    }

    @Test
    fun `low-battery pause switched off keeps listening at 5 percent`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(stopOnLowBattery = false, batteryLevelPercent = 5).state,
        )
    }

    // ---- Screen on only ---------------------------------------------------

    @Test
    fun `screen-off pauses when listen-screen-on-only is enabled`() {
        val decision = decide(listenScreenOnOnly = true, screenOn = false)
        assertEquals(BatteryGuard.ListenState.PAUSED, decision.state)
        assertEquals(BatteryGuard.PauseReason.SCREEN_OFF, decision.reason)
    }

    @Test
    fun `screen-on resumes when listen-screen-on-only is enabled`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(listenScreenOnOnly = true, screenOn = true).state,
        )
    }

    @Test
    fun `screen-off is ignored when listen-screen-on-only is disabled`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(listenScreenOnOnly = false, screenOn = false).state,
        )
    }

    // ---- Duty cycling -----------------------------------------------------

    @Test
    fun `duty-cycle off-phase pauses`() {
        val decision = decide(dutyCycleEnabled = true, dutyCycleOnPhase = false)
        assertEquals(BatteryGuard.ListenState.PAUSED, decision.state)
        assertEquals(BatteryGuard.PauseReason.DUTY_CYCLE_OFF, decision.reason)
    }

    @Test
    fun `duty-cycle on-phase listens`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(dutyCycleEnabled = true, dutyCycleOnPhase = true).state,
        )
    }

    @Test
    fun `duty-cycle disabled ignores the phase`() {
        assertEquals(
            BatteryGuard.ListenState.LISTENING,
            decide(dutyCycleEnabled = false, dutyCycleOnPhase = false).state,
        )
    }

    @Test
    fun `duty-cycle phase follows the 20s on 10s off cycle`() {
        assertTrue(BatteryGuard.isDutyCycleOnPhase(0L))
        assertTrue(BatteryGuard.isDutyCycleOnPhase(19_999L))
        assertFalse(BatteryGuard.isDutyCycleOnPhase(20_000L))
        assertFalse(BatteryGuard.isDutyCycleOnPhase(29_999L))
        assertTrue(BatteryGuard.isDutyCycleOnPhase(30_000L))
        assertTrue(BatteryGuard.isDutyCycleOnPhase(45_000L))
        assertFalse(BatteryGuard.isDutyCycleOnPhase(50_000L))
    }

    @Test
    fun `duty-cycle phase wraps a negative elapsed value safely`() {
        assertFalse(BatteryGuard.isDutyCycleOnPhase(-1L))
    }

    // ---- Priority: which reason is reported -------------------------------

    @Test
    fun `low battery is reported before quiet hours`() {
        val decision = decide(
            quietHoursEnabled = true, nowMinutes = at(2),
            batteryLevelPercent = 10,
        )
        assertEquals(BatteryGuard.PauseReason.LOW_BATTERY, decision.reason)
    }

    @Test
    fun `quiet hours are reported before screen-off`() {
        val decision = decide(
            quietHoursEnabled = true, nowMinutes = at(2),
            listenScreenOnOnly = true, screenOn = false,
        )
        assertEquals(BatteryGuard.PauseReason.QUIET_HOURS, decision.reason)
    }

    @Test
    fun `screen-off is reported before duty-cycle off-phase`() {
        val decision = decide(
            listenScreenOnOnly = true, screenOn = false,
            dutyCycleEnabled = true, dutyCycleOnPhase = false,
        )
        assertEquals(BatteryGuard.PauseReason.SCREEN_OFF, decision.reason)
    }
}
