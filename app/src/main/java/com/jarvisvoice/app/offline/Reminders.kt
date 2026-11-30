package com.jarvisvoice.app.offline

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jarvisvoice.app.device.ArabicText
import com.jarvisvoice.app.util.JarvisLog
import java.util.Base64
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Real reminders — defect 26 (Phase 3, part 2).
 *
 * The 4.21.7 router turned "فكرني بعد 10 دقايق" into a plain *timer*
 * (defect 26 evidence: "مفيش تذكير حقيقي — بيتحول لمؤقت مش لتذكير").
 * This file makes it a real reminder: the time and the text are parsed,
 * the reminder is stored in SharedPreferences (so it survives a reboot),
 * and it is scheduled with [AlarmManager] (exact alarm where the system
 * permits it) with a [WorkManager] fallback. When it fires,
 * [ReminderReceiver] posts a notification and speaks the reminder.
 *
 * Split of responsibilities (pure vs Android), so the parsing is
 * unit-testable on the JVM:
 * - [ReminderParser] — pure text parsing (durations, clock times, text,
 *   list/cancel intents). No Android imports.
 * - [ReminderCodec] — pure storage encoding (one line per reminder,
 *   text Base64-encoded so `|`/newlines in the text can never corrupt it).
 * - [ReminderStore] — SharedPreferences persistence (survives reboot).
 * - [ReminderScheduler] — AlarmManager exact alarm + WorkManager fallback,
 *   cancel, and re-registering everything after a reboot (called from
 *   `BootReceiver`).
 * - [ReminderWorker] — the WorkManager fallback path; delivers through
 *   [ReminderDelivery] exactly like the alarm path.
 *
 * Nothing here sends anything to a server: reminders are local only.
 * No API key, token or password is involved anywhere.
 */
data class Reminder(
    val id: String,
    val triggerAtMillis: Long,
    val text: String
)

/** Result of parsing a reminder utterance (time already resolved). */
data class ParsedReminder(
    val triggerAtMillis: Long,
    val text: String
)

/** Result of parsing a cancel-reminders utterance. */
data class CancelRequest(
    /** True for "الغي كل التذكيرات" / "امسح التذكيرات" (cancel everything). */
    val all: Boolean,
    /** Substring to match when cancelling one specific reminder, else null. */
    val textFilter: String?
)

object ReminderParser {

    private const val DEFAULT_TEXT = "تذكير"

    /** Words that may lead the reminder text ("... بعد 10 دقايق اني اشرب دوا"). */
    private val LEAD_CONNECTORS = setOf("ان", "اني", "انك", "انه", "انها", "عشان", "لما", "لو")

    private val PM_WORDS = setOf(
        "الضهر", "الظهر", "العصر", "المغرب", "العشا", "العشيه", "الليل", "بليل", "مساء", "pm"
    )
    private val AM_WORDS = setOf("الصبح", "الفجر", "صباح", "الضحى", "صباحا", "am")

    /**
     * Parses a reminder utterance (already normalised with
     * [CommandRouter.norm] and number-words converted with
     * [CommandRouter.numberWords], exactly as [CommandRouter.match] does).
     * Tries a duration first ("بعد 10 دقايق"), then a clock time
     * ("الساعة 5"). Returns null when no usable time is found.
     */
    fun parse(numbered: String, nowMillis: Long): ParsedReminder? =
        parseDuration(numbered, nowMillis) ?: parseClock(numbered, nowMillis)

    /**
     * Duration reminders: "فكرني بعد 10 دقايق اشرب دوا"، "بعد نص ساعة"،
     * "بعد ساعة"، "بعد ساعتين"، "بعد ساعة ونص"، "بعد ربع ساعة"،
     * "بعد 2 ساعة"، "بعد 30 ثانية" (clamped to 1 minute — a reminder
     * sooner than a minute from now is not useful).
     */
    fun parseDuration(numbered: String, nowMillis: Long): ParsedReminder? {
        // Phrasal durations first (they contain no digits), then numeric ones.
        val phrasal: List<Pair<Regex, Int>> = listOf(
            Regex("بعد\\s+ساعتين\\s+ونص") to 150,
            Regex("بعد\\s+ساعه\\s+ونص") to 90,
            Regex("بعد\\s+نص\\s+ساعه") to 30,
            Regex("بعد\\s+ربع\\s+ساعه") to 15,
            Regex("بعد\\s+ساعتين") to 120,
            Regex("بعد\\s+ساعه") to 60
        )
        for ((regex, minutes) in phrasal) {
            val match = regex.find(numbered)
            if (match != null) {
                return ParsedReminder(
                    nowMillis + minutes * 60_000L,
                    cleanTail(numbered.substring(match.range.last + 1))
                )
            }
        }
        val minutesMatch = Regex("بعد\\s+(\\d+)\\s*(دقيقه|دقايق)").find(numbered)
        if (minutesMatch != null) {
            val minutes = minutesMatch.groupValues[1].toIntOrNull() ?: return null
            if (minutes <= 0) return null
            return ParsedReminder(
                nowMillis + minutes * 60_000L,
                cleanTail(numbered.substring(minutesMatch.range.last + 1))
            )
        }
        val hoursMatch = Regex("بعد\\s+(\\d+)\\s*(ساعه|ساعات)").find(numbered)
        if (hoursMatch != null) {
            val hours = hoursMatch.groupValues[1].toIntOrNull() ?: return null
            if (hours <= 0) return null
            return ParsedReminder(
                nowMillis + hours * 3_600_000L,
                cleanTail(numbered.substring(hoursMatch.range.last + 1))
            )
        }
        val secondsMatch = Regex("بعد\\s+(\\d+)\\s*(ثانيه|ثواني)").find(numbered)
        if (secondsMatch != null) {
            val seconds = secondsMatch.groupValues[1].toIntOrNull() ?: return null
            if (seconds <= 0) return null
            val minutes = maxOf(1, (seconds + 59) / 60)
            return ParsedReminder(
                nowMillis + minutes * 60_000L,
                cleanTail(numbered.substring(secondsMatch.range.last + 1))
            )
        }
        return null
    }

    /**
     * Clock-time reminders: "فكرني الساعة 5 اشرب دوا"، "الساعة 5 ونص"،
     * "الساعة 5:30"، "الساعة 5 إلا ربع"، "الساعة 5 مساء"، "الساعة 5 الصبح".
     *
     * AM/PM is read from the words right after the time first
     * ("مساء"، "الصبح"...), with a whole-sentence fallback. With no marker
     * the literal hour is used, but if that hour already passed today the
     * same hour in the afternoon/evening is tried first ("الساعة 5" said
     * at 13:00 means 17:00, not 05:00 tomorrow) — and only if that is past
     * too does it roll to tomorrow.
     */
    fun parseClock(numbered: String, nowMillis: Long): ParsedReminder? {
        val match = Regex("الساعه\\s+(\\d{1,2})(?:\\s*[:.]\\s*(\\d{1,2}))?").find(numbered)
            ?: return null
        var hour = match.groupValues[1].toIntOrNull() ?: return null
        var minute = match.groupValues[2].toIntOrNull() ?: 0
        val restTokens = numbered.substring(match.range.last + 1).trim()
            .split(Regex("\\s+")).filter { it.isNotEmpty() }
        var idx = 0
        // Quarter/half suffixes come right after the hour: "5 ونص"، "5 إلا ربع".
        when (restTokens.getOrNull(0)) {
            "ونص" -> { minute = 30; idx = 1 }
            "وربع" -> { minute = 15; idx = 1 }
            "وتلت" -> { minute = 20; idx = 1 }
            "الا" -> when (restTokens.getOrNull(1)) {
                "ربع" -> { hour -= 1; minute = 45; idx = 2 }
                "تلت" -> { hour -= 1; minute = 40; idx = 2 }
                "نص" -> { hour -= 1; minute = 30; idx = 2 }
            }
        }
        // AM/PM: first the words right after the time, then the whole sentence.
        val localMarkers = restTokens.drop(idx).take(2)
        var pm = localMarkers.any { it in PM_WORDS }
        var am = localMarkers.any { it in AM_WORDS }
        if (!pm && !am) {
            pm = PM_WORDS.any { numbered.contains(it) }
            am = AM_WORDS.any { numbered.contains(it) }
        }
        if (pm && am) return null // contradictory — refuse to guess
        if (pm && hour < 12) hour += 12
        if (am && hour == 12) hour = 0
        if (hour == 12 && numbered.contains("الليل")) hour = 0 // "12 الليل" = midnight
        if (hour !in 0..23 || minute !in 0..59) return null
        if (localMarkers.firstOrNull() in PM_WORDS || localMarkers.firstOrNull() in AM_WORDS) idx += 1
        val text = cleanTail(restTokens.drop(idx).joinToString(" "))
        val triggerAt = if (pm || am) {
            computeClockTrigger(hour, minute, nowMillis)
        } else {
            val today = todayAt(hour, minute, nowMillis)
            when {
                today > nowMillis -> today
                // No marker and today's hour is gone: try the afternoon/evening.
                hour <= 12 && today + 12 * 3_600_000L > nowMillis -> today + 12 * 3_600_000L
                else -> today + 24 * 3_600_000L
            }
        }
        return ParsedReminder(triggerAt, text)
    }

    /** Today at [hour]:[minute] (may be in the past). Pure, JVM-testable. */
    fun todayAt(hour: Int, minute: Int, nowMillis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMillis
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** Next occurrence of [hour]:[minute]: today if still ahead, else tomorrow. */
    fun computeClockTrigger(hour: Int, minute: Int, nowMillis: Long): Long {
        val today = todayAt(hour, minute, nowMillis)
        return if (today > nowMillis) today else today + 24 * 3_600_000L
    }

    /** "إيه التذكيرات اللي عليا" / "وريني التذكيرات" / "عندي تذكيرات ايه". */
    fun isListIntent(normalized: String): Boolean {
        if (!normalized.contains("تذكير")) return false
        return normalized.contains("ايه") || normalized.contains("عندي") ||
            normalized.contains("وريني") || normalized.contains("قولي") ||
            normalized.contains("اللي علي") || normalized.contains("اعرض") ||
            normalized.contains("ليست") || normalized.contains("شوف")
    }

    /**
     * Cancel intents: "الغي التذكير" (one), "الغي كل التذكيرات" /
     * "امسح التذكيرات" (all), "الغي تذكير الدوا" (matching text).
     * Returns null for anything that is not about reminders
     * ("الغي المنبه" must NOT cancel reminders).
     */
    fun parseCancel(normalized: String): CancelRequest? {
        val tokens = normalized.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val verbFirst = tokens.firstOrNull() in setOf("الغي", "الغاء", "امسح", "كنسل", "احذف")
        val verbInside = tokens.any { it == "الغي" || it == "الغاء" || it == "امسح" || it == "كنسل" }
        if (!verbFirst && !verbInside) return null
        val idx = tokens.indexOfFirst {
            it == "تذكير" || it == "التذكير" || it == "تذكيرات" || it == "التذكيرات"
        }
        if (idx < 0) return null
        val plural = tokens[idx] == "تذكيرات" || tokens[idx] == "التذكيرات"
        val filter = tokens.drop(idx + 1).joinToString(" ").trim()
        val all = normalized.contains(" كل ") || normalized.startsWith("كل ") ||
            (filter.isEmpty() && plural)
        return CancelRequest(all = all, textFilter = filter.ifEmpty { null })
    }

    /** Strips leading connectors ("ان"، "عشان"...) from the reminder text. */
    private fun cleanTail(raw: String): String {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableList()
        while (tokens.isNotEmpty() && tokens.first() in LEAD_CONNECTORS) tokens.removeAt(0)
        val text = tokens.joinToString(" ").trim()
        return text.ifEmpty { DEFAULT_TEXT }
    }
}

/**
 * Pure storage codec for [Reminder] lists. One line per reminder:
 * `<id>\t<triggerAtMillis>\t<Base64url(text)>`. The text is Base64-encoded
 * so tabs, newlines and `|` inside it can never corrupt the format.
 * No org.json here on purpose, so encode/decode is unit-testable on the JVM.
 */
object ReminderCodec {
    fun encode(reminders: List<Reminder>): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return reminders.joinToString("\n") { reminder ->
            val textB64 = encoder.encodeToString(reminder.text.toByteArray(Charsets.UTF_8))
            "${reminder.id}\t${reminder.triggerAtMillis}\t$textB64"
        }
    }

    fun decode(raw: String?): List<Reminder> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoder = Base64.getUrlDecoder()
        val out = mutableListOf<Reminder>()
        for (line in raw.lines()) {
            if (line.isBlank()) continue
            val parts = line.split("\t")
            if (parts.size != 3) continue
            val triggerAt = parts[1].toLongOrNull() ?: continue
            val text = try {
                String(decoder.decode(parts[2]), Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                continue // corrupt line: skip it, never crash the whole list
            }
            out.add(Reminder(parts[0], triggerAt, text))
        }
        return out
    }
}

/** SharedPreferences persistence for reminders (survives reboot). */
object ReminderStore {
    private const val PREFS_NAME = "jarvis_reminders"
    private const val KEY_REMINDERS = "reminders_v1"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun listAll(context: Context): List<Reminder> =
        ReminderCodec.decode(prefs(context).getString(KEY_REMINDERS, null))

    fun findById(context: Context, id: String): Reminder? =
        listAll(context).firstOrNull { it.id == id }

    fun save(context: Context, reminder: Reminder) {
        val all = listAll(context).filter { it.id != reminder.id } + reminder
        prefs(context).edit().putString(KEY_REMINDERS, ReminderCodec.encode(all)).apply()
    }

    fun remove(context: Context, id: String): Boolean {
        val all = listAll(context)
        if (all.none { it.id == id }) return false
        prefs(context).edit()
            .putString(KEY_REMINDERS, ReminderCodec.encode(all.filter { it.id != id })).apply()
        return true
    }

    fun removeAll(context: Context) {
        prefs(context).edit().remove(KEY_REMINDERS).apply()
    }

    /**
     * Removes every reminder whose (normalised) text contains
     * [normalizedFilter]; returns the removed reminders.
     */
    fun removeMatching(context: Context, normalizedFilter: String): List<Reminder> {
        val all = listAll(context)
        val (removed, kept) = all.partition { ArabicText.norm(it.text).contains(normalizedFilter) }
        if (removed.isNotEmpty()) {
            prefs(context).edit().putString(KEY_REMINDERS, ReminderCodec.encode(kept)).apply()
        }
        return removed
    }
}

sealed interface ScheduleOutcome {
    /** An exact alarm was set with AlarmManager. */
    data object ExactAlarm : ScheduleOutcome

    /** Exact alarms are not permitted (Android 12+ user setting): WorkManager will deliver. */
    data object WorkManagerFallback : ScheduleOutcome

    data class Failed(val reason: String) : ScheduleOutcome
}

/**
 * Schedules a reminder. Prefers an exact alarm
 * (`setExactAndAllowWhileIdle`, fires even in Doze) when the system allows
 * exact alarms; otherwise falls back to a WorkManager one-time work request
 * with the same delay. The manifest already declares
 * `SCHEDULE_EXACT_ALARM` (Android 12+: the user can revoke it in Settings,
 * which is exactly when the fallback matters).
 *
 * The reminder is stored BEFORE scheduling, so a reboot re-register can
 * find it; on a scheduling failure it is removed again.
 */
object ReminderScheduler {
    private const val TAG = "ReminderScheduler"

    fun schedule(context: Context, reminder: Reminder): ScheduleOutcome {
        val appContext = context.applicationContext
        ReminderStore.save(appContext, reminder)
        var triggerAt = reminder.triggerAtMillis
        val now = System.currentTimeMillis()
        if (triggerAt <= now) {
            // Should not happen (the parser only produces future times),
            // but never schedule in the past: nudge to one minute from now.
            triggerAt = now + 60_000L
            ReminderStore.save(appContext, reminder.copy(triggerAtMillis = triggerAt))
        }
        val delayMs = triggerAt - System.currentTimeMillis()
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (alarmManager != null) {
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    alarmManager.canScheduleExactAlarms()
                } catch (e: SecurityException) {
                    JarvisLog.w(TAG, "canScheduleExactAlarms threw; using WorkManager fallback", e)
                    false
                }
            } else {
                true
            }
            if (canExact) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAt,
                        ReminderDelivery.buildPendingIntent(appContext, reminder.copy(triggerAtMillis = triggerAt))
                    )
                    return ScheduleOutcome.ExactAlarm
                } catch (e: SecurityException) {
                    JarvisLog.w(TAG, "exact alarm denied, falling back to WorkManager", e)
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "setExactAndAllowWhileIdle failed, falling back to WorkManager", e)
                }
            }
        }
        return try {
            val request = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        ReminderDelivery.EXTRA_REMINDER_ID to reminder.id,
                        ReminderDelivery.EXTRA_REMINDER_TEXT to reminder.text
                    )
                )
                .addTag(workTag(reminder.id))
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                workName(reminder.id), ExistingWorkPolicy.REPLACE, request
            )
            ScheduleOutcome.WorkManagerFallback
        } catch (e: Exception) {
            JarvisLog.e(TAG, "WorkManager fallback failed for reminder ${reminder.id}", e)
            ReminderStore.remove(appContext, reminder.id)
            ScheduleOutcome.Failed("النظام رفض جدولة التذكير (${e.javaClass.simpleName})")
        }
    }

    /** Cancels the alarm / WorkManager work for [id] AND removes it from storage. */
    fun cancel(context: Context, id: String) {
        cancelScheduled(context, id)
        ReminderStore.remove(context.applicationContext, id)
    }

    /** Cancels only the scheduled alarm/work for [id] (storage untouched). */
    fun cancelScheduled(context: Context, id: String) {
        val appContext = context.applicationContext
        try {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val stored = ReminderStore.findById(appContext, id)
            if (alarmManager != null && stored != null) {
                alarmManager.cancel(ReminderDelivery.buildPendingIntent(appContext, stored))
            }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not cancel alarm for reminder $id", e)
        }
        try {
            WorkManager.getInstance(appContext).cancelUniqueWork(workName(id))
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not cancel WorkManager work for reminder $id", e)
        }
    }

    /** Cancels every reminder (alarm + work + storage). */
    fun cancelAll(context: Context) {
        val appContext = context.applicationContext
        for (reminder in ReminderStore.listAll(appContext)) cancelScheduled(appContext, reminder.id)
        ReminderStore.removeAll(appContext)
    }

    /**
     * Re-registers every stored reminder after a reboot / app update
     * (called from `BootReceiver`). Expired reminders are dropped.
     * Returns how many were re-scheduled.
     */
    fun rescheduleAll(context: Context): Int {
        val appContext = context.applicationContext
        var count = 0
        val now = System.currentTimeMillis()
        for (reminder in ReminderStore.listAll(appContext)) {
            try {
                if (reminder.triggerAtMillis <= now) {
                    ReminderStore.remove(appContext, reminder.id)
                    continue
                }
                if (schedule(appContext, reminder) !is ScheduleOutcome.Failed) count++
            } catch (e: Exception) {
                JarvisLog.e(TAG, "failed to re-register reminder ${reminder.id}", e)
            }
        }
        return count
    }

    /**
     * Arabic spoken form of a trigger time, e.g. "الساعة 5:30 مساءً" or
     * "الساعة 9:00 صباحاً بكرة" (or "يوم 1/12" when further away).
     */
    fun formatTimeAr(triggerAtMillis: Long, nowMillis: Long): String {
        val trigger = Calendar.getInstance().apply { timeInMillis = triggerAtMillis }
        val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val hour = trigger.get(Calendar.HOUR_OF_DAY)
        val minute = trigger.get(Calendar.MINUTE)
        val period = if (hour >= 12) "مساءً" else "صباحاً"
        val hour12 = hour % 12
        val time = "الساعة ${if (hour12 != 0) hour12 else 12}:" +
            "${if (minute < 10) "0" else ""}$minute $period"
        val startOf = { cal: Calendar ->
            Calendar.getInstance().apply {
                set(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH), 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
        val dayDiff = (startOf(trigger) - startOf(now)) / 86_400_000L
        return when {
            dayDiff <= 0 -> time
            dayDiff == 1L -> "$time بكرة"
            else -> "$time يوم ${trigger.get(Calendar.DAY_OF_MONTH)}/${trigger.get(Calendar.MONTH) + 1}"
        }
    }

    private fun workName(id: String) = "jarvis_reminder_$id"
    private fun workTag(id: String) = "jarvis_reminder_$id"
}

/**
 * WorkManager fallback for reminders (exact alarm not permitted).
 * Delivers through [ReminderDelivery] exactly like the alarm path, so
 * there is a single delivery implementation.
 */
class ReminderWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
    override fun doWork(): Result {
        val id = inputData.getString(ReminderDelivery.EXTRA_REMINDER_ID)
            ?: return Result.failure()
        val text = inputData.getString(ReminderDelivery.EXTRA_REMINDER_TEXT) ?: "تذكير"
        return try {
            ReminderDelivery.deliver(applicationContext, id, text)
            Result.success()
        } catch (e: Exception) {
            JarvisLog.e("ReminderWorker", "failed to deliver reminder $id", e)
            Result.failure()
        }
    }
}
