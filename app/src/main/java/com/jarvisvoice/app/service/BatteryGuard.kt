package com.jarvisvoice.app.service

/**
 * Defect 18 — pure battery-guard decision logic (Phase 3).
 *
 * Decides whether the wake-word loop may listen right now, from the
 * battery settings ([BatterySettings.Config]) and the live device state.
 * PURE: no Android imports, so it is unit-testable on the JVM — see
 * `BatteryGuardTest`. [VoiceService] feeds it the live inputs (battery
 * level, charging state, screen state, current time, duty-cycle phase)
 * and only starts/stops the wake-word loop from its decision.
 *
 * Honest limit — NO light keyword spotter: the wake word runs the FULL
 * Moonshine streaming STT model (`voice/WakeWord.kt` → `offline/OfflineStt.kt`),
 * and there is no small spotter model bundled in the APK, so a true
 * low-power always-on spotter is OUT of scope for this fix. What this
 * guard does instead is cut *when* the full model runs: quiet hours,
 * low battery, screen off, and optional duty cycling. That reduces total
 * listening time (and therefore CPU/battery), but listening itself still
 * costs what the full model costs while it is on.
 *
 * Priority when several pause reasons apply at once (the first match is
 * reported, so the notification names the most urgent cause):
 * 1. [PauseReason.LOW_BATTERY] — the phone may die.
 * 2. [PauseReason.QUIET_HOURS] — the user asked not to be listened to.
 * 3. [PauseReason.SCREEN_OFF] — the user is not at the phone.
 * 4. [PauseReason.DUTY_CYCLE_OFF] — the scheduled off-phase of the cycle.
 *
 * The guard NEVER interrupts a user turn in progress: [VoiceService]
 * only applies a PAUSED decision to the wake-word loop. A Live/offline
 * session that is already running is left alone until it ends, and only
 * then does the loop stay paused instead of restarting.
 */
object BatteryGuard {

    /** Duty cycle: how long the loop listens per cycle (when enabled). */
    const val DUTY_CYCLE_ON_MS = 20_000L

    /** Duty cycle: how long the loop rests per cycle (when enabled). */
    const val DUTY_CYCLE_OFF_MS = 10_000L

    /** Full duty-cycle period ([DUTY_CYCLE_ON_MS] + [DUTY_CYCLE_OFF_MS]). */
    const val DUTY_CYCLE_PERIOD_MS = DUTY_CYCLE_ON_MS + DUTY_CYCLE_OFF_MS

    /** Whether the wake-word loop may listen right now. */
    enum class ListenState {
        LISTENING,
        PAUSED,
    }

    /** Why listening is paused (null when [ListenState.LISTENING]). */
    enum class PauseReason {
        QUIET_HOURS,
        LOW_BATTERY,
        SCREEN_OFF,
        DUTY_CYCLE_OFF;

        /** Short Arabic label for the foreground notification / status line. */
        fun labelAr(): String = when (this) {
            QUIET_HOURS -> "ساعات الهدوء"
            LOW_BATTERY -> "البطارية منخفضة"
            SCREEN_OFF -> "الشاشة مطفية"
            DUTY_CYCLE_OFF -> "استراحة دورة توفير البطارية"
        }
    }

    /** The guard's answer: listen, or stay paused and why. */
    data class ListenDecision(
        val state: ListenState,
        val reason: PauseReason? = null,
    )

    /**
     * Decides whether to listen now.
     *
     * @param quietHoursEnabled quiet hours switched on in settings.
     * @param quietStartHour quiet window start, hour 0–23 (default 23).
     * @param quietEndHour quiet window end, hour 0–23 (default 7).
     * @param stopOnLowBattery low-battery pause switched on in settings.
     * @param batteryLevelPercent battery level 0–100; negative means
     *   unknown, which never counts as low (fail-open: an unknown level
     *   must not silence the assistant).
     * @param isCharging true while charging (or full): charging always
     *   overrides a low level, so listening resumes on the charger.
     * @param listenScreenOnOnly "listen only while screen on" setting.
     * @param screenOn current screen state.
     * @param dutyCycleEnabled duty cycling switched on in settings.
     * @param dutyCycleOnPhase true during the ON phase of the cycle
     *   (see [isDutyCycleOnPhase]); ignored when duty cycling is off.
     * @param nowMinutes minutes since midnight, 0–1439.
     */
    fun shouldListenNow(
        quietHoursEnabled: Boolean,
        quietStartHour: Int,
        quietEndHour: Int,
        stopOnLowBattery: Boolean,
        batteryLevelPercent: Int,
        isCharging: Boolean,
        listenScreenOnOnly: Boolean,
        screenOn: Boolean,
        dutyCycleEnabled: Boolean,
        dutyCycleOnPhase: Boolean,
        nowMinutes: Int,
    ): ListenDecision {
        // 1. Low battery (and not charging) beats everything else.
        if (stopOnLowBattery && !isCharging &&
            batteryLevelPercent in 0..BatterySettings.LOW_BATTERY_LEVEL_PERCENT
        ) {
            return ListenDecision(ListenState.PAUSED, PauseReason.LOW_BATTERY)
        }
        // 2. Quiet hours.
        if (quietHoursEnabled &&
            isInQuietHours(nowMinutes, quietStartHour, quietEndHour)
        ) {
            return ListenDecision(ListenState.PAUSED, PauseReason.QUIET_HOURS)
        }
        // 3. Screen off (only when the user asked for screen-on listening).
        if (listenScreenOnOnly && !screenOn) {
            return ListenDecision(ListenState.PAUSED, PauseReason.SCREEN_OFF)
        }
        // 4. Duty-cycle off-phase.
        if (dutyCycleEnabled && !dutyCycleOnPhase) {
            return ListenDecision(ListenState.PAUSED, PauseReason.DUTY_CYCLE_OFF)
        }
        return ListenDecision(ListenState.LISTENING)
    }

    /**
     * True when [nowMinutes] (minutes since midnight, 0–1439) falls inside
     * the quiet window from [startHour] to [endHour] (hours 0–23).
     * The start is inclusive, the end exclusive: 23→7 covers 23:00 up to
     * (but not including) 07:00. A window that wraps midnight (start > end)
     * covers late night AND early morning. start == end means an empty
     * window (no quiet hours) — a user who sets both to the same hour gets
     * no silence rather than 24 hours of it.
     */
    fun isInQuietHours(nowMinutes: Int, startHour: Int, endHour: Int): Boolean {
        val start = startHour.coerceIn(0, 23) * 60
        val end = endHour.coerceIn(0, 23) * 60
        if (start == end) return false
        val now = nowMinutes.coerceIn(0, 1439)
        return if (start < end) {
            now in start until end
        } else {
            now >= start || now < end
        }
    }

    /**
     * True during the ON phase of the duty cycle, [elapsedSinceAnchorMs]
     * after the cycle anchor (the moment the wake loop started). The cycle
     * is [onMs] on / [offMs] off, repeating; defaults are 20s on / 10s off.
     * A non-positive [onMs] means "never on"; a non-positive [offMs] means
     * "always on". Negative elapsed values (clock oddities) wrap safely
     * into the cycle instead of crashing.
     */
    fun isDutyCycleOnPhase(
        elapsedSinceAnchorMs: Long,
        onMs: Long = DUTY_CYCLE_ON_MS,
        offMs: Long = DUTY_CYCLE_OFF_MS,
    ): Boolean {
        if (onMs <= 0L) return false
        if (offMs <= 0L) return true
        val period = onMs + offMs
        val position = ((elapsedSinceAnchorMs % period) + period) % period
        return position < onMs
    }
}
