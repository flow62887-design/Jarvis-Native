package com.jarvisvoice.app.service

import android.content.SharedPreferences

/**
 * Defect 18 — battery settings contract (Phase 3).
 *
 * The single source of truth for the battery-guard preference keys and
 * defaults. [VoiceService] reads them here, and the Phase 3 settings UI
 * must read/write these EXACT keys in the `"jarvis"` prefs file — never
 * hard-code the strings anywhere else.
 *
 * Keys (all in prefs file `"jarvis"`, see [VoiceService.PREFS_NAME]):
 * - `"quietHoursEnabled"` (Boolean, default `false`): pause wake-word
 *   listening during the quiet-hours window.
 * - `"quietStart"` (Int hour 0–23, default `23`): quiet window start.
 * - `"quietEnd"` (Int hour 0–23, default `7`): quiet window end. The
 *   window wraps overnight when start > end (23→7 means 23:00–07:00).
 * - `"stopOnLowBattery"` (Boolean, default `true`): pause always-listening
 *   when the battery is low (level ≤ [LOW_BATTERY_LEVEL_PERCENT] and not
 *   charging); resume when charging or the level recovers.
 * - `"listenScreenOnOnly"` (Boolean, default `false`): pause wake-word
 *   listening while the screen is off.
 * - `"dutyCycleEnabled"` (Boolean, default `false`): listen in cycles
 *   ([BatteryGuard.DUTY_CYCLE_ON_MS] on / [BatteryGuard.DUTY_CYCLE_OFF_MS]
 *   off) to cut CPU. Off by default: it trades responsiveness for battery.
 *
 * No secrets here — these are plain user preferences.
 */
object BatterySettings {

    const val KEY_QUIET_HOURS_ENABLED = "quietHoursEnabled"
    const val KEY_QUIET_START = "quietStart"
    const val KEY_QUIET_END = "quietEnd"
    const val KEY_STOP_ON_LOW_BATTERY = "stopOnLowBattery"
    const val KEY_LISTEN_SCREEN_ON_ONLY = "listenScreenOnOnly"
    const val KEY_DUTY_CYCLE_ENABLED = "dutyCycleEnabled"

    const val DEFAULT_QUIET_HOURS_ENABLED = false
    const val DEFAULT_QUIET_START = 23
    const val DEFAULT_QUIET_END = 7
    const val DEFAULT_STOP_ON_LOW_BATTERY = true
    const val DEFAULT_LISTEN_SCREEN_ON_ONLY = false
    const val DEFAULT_DUTY_CYCLE_ENABLED = false

    /**
     * Low-battery threshold, in percent. Listening pauses when the level is
     * at or below this and the phone is not charging. Matches the level at
     * which Android itself sends `ACTION_BATTERY_LOW` on most devices.
     */
    const val LOW_BATTERY_LEVEL_PERCENT = 15

    /** Snapshot of the battery settings, as read from SharedPreferences. */
    data class Config(
        val quietHoursEnabled: Boolean = DEFAULT_QUIET_HOURS_ENABLED,
        val quietStart: Int = DEFAULT_QUIET_START,
        val quietEnd: Int = DEFAULT_QUIET_END,
        val stopOnLowBattery: Boolean = DEFAULT_STOP_ON_LOW_BATTERY,
        val listenScreenOnOnly: Boolean = DEFAULT_LISTEN_SCREEN_ON_ONLY,
        val dutyCycleEnabled: Boolean = DEFAULT_DUTY_CYCLE_ENABLED,
    )

    /** The defaults as a [Config] (what a fresh install behaves like). */
    fun defaults(): Config = Config()

    /**
     * Reads the battery settings from [prefs]. Hour values are clamped to
     * 0–23 so a corrupt or out-of-range stored value can never break the
     * quiet-hours math in [BatteryGuard].
     */
    fun load(prefs: SharedPreferences): Config = Config(
        quietHoursEnabled = prefs.getBoolean(
            KEY_QUIET_HOURS_ENABLED, DEFAULT_QUIET_HOURS_ENABLED,
        ),
        quietStart = prefs.getInt(KEY_QUIET_START, DEFAULT_QUIET_START)
            .coerceIn(0, 23),
        quietEnd = prefs.getInt(KEY_QUIET_END, DEFAULT_QUIET_END)
            .coerceIn(0, 23),
        stopOnLowBattery = prefs.getBoolean(
            KEY_STOP_ON_LOW_BATTERY, DEFAULT_STOP_ON_LOW_BATTERY,
        ),
        listenScreenOnOnly = prefs.getBoolean(
            KEY_LISTEN_SCREEN_ON_ONLY, DEFAULT_LISTEN_SCREEN_ON_ONLY,
        ),
        dutyCycleEnabled = prefs.getBoolean(
            KEY_DUTY_CYCLE_ENABLED, DEFAULT_DUTY_CYCLE_ENABLED,
        ),
    )
}
