package com.jarvisvoice.app.device

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.jarvisvoice.app.R
import com.jarvisvoice.app.offline.MessageSender
import com.jarvisvoice.app.offline.Reminder
import com.jarvisvoice.app.offline.ReminderScheduler
import com.jarvisvoice.app.offline.ReminderStore
import com.jarvisvoice.app.offline.ScheduleOutcome
import com.jarvisvoice.app.service.JarvisAccessibilityService
import com.jarvisvoice.app.util.JarvisLog
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.UUID

private const val TAG = "DeviceActions"

/**
 * Pure weekday mapping (no Android imports, JVM-testable).
 *
 * Defect 2 fix: the 4.21.7 code indexed its Arabic day array with
 * `(Calendar.DAY_OF_WEEK + 5) % 7`, so every day was shown as the previous
 * day (Sunday came out as "السبت", Monday as "الأحد", ...). The correct
 * index is `(dayOfWeek - 1) % 7` against an array starting with "الأحد",
 * because `Calendar.SUNDAY == 1` ... `Calendar.SATURDAY == 7`.
 */
object Weekday {
    private val NAMES = arrayOf(
        "الأحد", "الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت"
    )

    fun name(dayOfWeek: Int): String {
        val index = ((dayOfWeek - 1) % 7 + 7) % 7
        return NAMES[index]
    }
}

/** Pure routing decision for [DeviceActions.callContact] (no Android imports, JVM-testable). */
enum class CallAction {
    /** CALL_PHONE is granted and a contact was found: dial directly with ACTION_CALL. */
    DIRECT_CALL,

    /** No CALL_PHONE permission yet and the user has not declined it: the UI must ask. */
    PERMISSION_NEEDED,

    /** The user explicitly declined CALL_PHONE: open the dialer and say so honestly. */
    DIALER_FALLBACK,

    /** No contact matched the name. */
    NOT_FOUND
}

object CallRouter {
    fun decide(hasPermission: Boolean, permissionDeclined: Boolean, contactFound: Boolean): CallAction =
        when {
            !contactFound -> CallAction.NOT_FOUND
            hasPermission -> CallAction.DIRECT_CALL
            permissionDeclined -> CallAction.DIALER_FALLBACK
            else -> CallAction.PERMISSION_NEEDED
        }
}

/** Result of [DeviceActions.torch]. */
sealed interface TorchResult {
    data object On : TorchResult
    data object Off : TorchResult

    /** CAMERA permission is missing; the UI must request it before retrying. */
    data object PermissionNeeded : TorchResult

    data class Failed(val reason: String) : TorchResult
}

/** Result of [DeviceActions.callContact]. */
sealed interface CallResult {
    data class Calling(val number: String) : CallResult

    /** CALL_PHONE is not granted and was never declined: the UI must request it. */
    data object PermissionNeeded : CallResult

    /** The user declined CALL_PHONE, so only the dialer was opened (never claimed as a call). */
    data class DialerOpened(val number: String) : CallResult

    data class NotFound(val name: String) : CallResult
    data class Failed(val reason: String) : CallResult
}

/** Result of [DeviceActions.setAlarm] / [DeviceActions.setTimer]. */
sealed interface AlarmResult {
    /** The clock app accepted the intent. */
    data object Scheduled : AlarmResult

    /** No clock app handled the intent (or the input was invalid): nothing was scheduled. */
    data object NotAvailable : AlarmResult
}

private enum class LaunchOutcome { STARTED, NOTIFIED, FAILED }

/**
 * Device actions ported from 4.21.7 `DeviceActions.java`, with the Group 1–2
 * defect fixes applied (see JARVIS-GAPS.md defects 1, 2, 3, 4, 20).
 *
 * Behaviour notes:
 * - The old `AppState.foreground` check is gone ([AppState] was a single
 *   boolean and is deleted in 5.0). [launchIntent] now simply tries
 *   `startActivity` and falls back to a tap-notification when the system
 *   refuses a background launch, which preserves the old outcomes.
 * - Accessibility actions (`read_screen`, `tap_on`, `type_text`,
 *   `global_action`, `scroll`) delegate to
 *   `com.jarvisvoice.app.service.JarvisAccessibilityService`, ported by the
 *   service module.
 * - `execute` accepts an optional `"permission_declined"` boolean arg for
 *   `call_contact`: true when the user explicitly declined CALL_PHONE, so
 *   the dialer fallback is only used then — and the reply says so honestly.
 */
class DeviceActions(private val context: Context) {

    fun execute(tool: String, args: JSONObject = JSONObject()): String {
        return try {
            when (tool) {
                "open_app" -> openApp(args)
                "set_alarm" -> alarmReply(
                    setAlarm(args.optInt("hour", -1), args.optInt("minute", 0), args.optString("label", "جارفيس")),
                    args.optInt("hour", -1), args.optInt("minute", 0)
                )
                "set_timer" -> timerReply(
                    setTimer(args.optInt("minutes", 0), args.optString("label", "جارفيس")),
                    args.optInt("minutes", 0)
                )
                "call_contact" -> callReply(
                    callContact(args.optString("name", ""), args.optBoolean("permission_declined", false)),
                    args.optString("name", "")
                )
                // Defect 26 (Phase 3): real reminders, real search, message sending.
                "set_reminder" -> setReminder(args)
                "list_reminders" -> listReminders()
                "cancel_reminders" -> cancelReminders(args)
                "web_search" -> webSearch(args)
                "send_message" -> sendMessage(args)
                "find_app" -> findApp(args.optString("query", ""))
                "list_apps" -> listAllApps()
                "read_screen" -> JarvisAccessibilityService.readScreen(context)
                "tap_on" -> JarvisAccessibilityService.tapOn(context, args.optString("target", ""))
                "type_text" -> JarvisAccessibilityService.typeText(context, args.optString("text", ""))
                "global_action" -> JarvisAccessibilityService.globalAction(context, args.optString("action", ""))
                "scroll" -> JarvisAccessibilityService.scroll(context, args.optString("direction", "down"))
                "open_settings" -> openSettings(args.optString("panel", "main"))
                "torch" -> torchReply(torch(args.optBoolean("on", true)))
                "media" -> media(args.optString("action", "play"))
                "screenshot" -> JarvisAccessibilityService.globalAction(context, "screenshot")
                "nav" -> JarvisAccessibilityService.globalAction(context, args.optString("which", "back"))
                "scroll2" -> JarvisAccessibilityService.scroll(context, args.optString("direction", "down"))
                "volume2" -> volume2(args.optString("direction", "mute"))
                "device_info" -> deviceInfo(args.optString("what", "time"))
                "volume" -> volume(args.optString("direction", "up"))
                "reply" -> args.optString("text", "تمام")
                else -> "أداة غير معروفة: $tool"
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "execute($tool) failed", e)
            "فشل التنفيذ: ${e.message}"
        }
    }

    // ---------------------------------------------------------------- torch (defect 1)

    /** Defect 1: `CameraManager.setTorchMode` throws `SecurityException` without CAMERA. */
    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    fun torch(on: Boolean): TorchResult {
        if (!hasCameraPermission()) {
            JarvisLog.w(TAG, "torch: CAMERA permission missing, cannot turn torch ${if (on) "on" else "off"}")
            return TorchResult.PermissionNeeded
        }
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return TorchResult.Failed("مقدرتش أشغّل الكشاف (مفيش خدمة كاميرا)")
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull()
                ?: return TorchResult.Failed("مقدرتش أشغّل الكشاف (مفيش كاميرا في الجهاز)")
            cameraManager.setTorchMode(cameraId, on)
            if (on) TorchResult.On else TorchResult.Off
        } catch (e: SecurityException) {
            // Never silently swallowed: the permission was revoked between the check and the call.
            JarvisLog.e(TAG, "torch: SecurityException from setTorchMode", e)
            TorchResult.Failed("مقدرتش أشغّل الكشاف — الإذن مرفوض")
        } catch (e: Exception) {
            JarvisLog.e(TAG, "torch failed", e)
            TorchResult.Failed("مقدرتش أشغّل الكشاف (${e.javaClass.simpleName})")
        }
    }

    private fun torchReply(result: TorchResult): String = when (result) {
        TorchResult.On -> "ولّعت الكشاف"
        TorchResult.Off -> "طفّيت الكشاف"
        TorchResult.PermissionNeeded -> "محتاج إذن الكاميرا عشان أشغّل الكشاف — اديني الإذن الأول"
        is TorchResult.Failed -> result.reason
    }

    // ------------------------------------------------------------- call (defect 3)

    /** Result of looking a contact up by name (shared by calling and messaging). */
    sealed interface ContactLookup {
        data class Found(val displayName: String, val number: String) : ContactLookup
        data object NotFound : ContactLookup

        /** Several numbers match the name: refuse to guess which one. */
        data object Ambiguous : ContactLookup

        /** READ_CONTACTS is not granted. */
        data object PermissionNeeded : ContactLookup
        data class Failed(val reason: String) : ContactLookup
    }

    /**
     * Single filtered contacts lookup, shared by [callContact] and the
     * Phase 3 message sender ([sendMessage]): one `DISPLAY_NAME LIKE ?`
     * query (no full-table scan), then Arabic-normalised matching in
     * memory — the same rule the Phase 2 call path was verified with.
     */
    fun lookupContact(name: String): ContactLookup {
        val query = normalizeArabic(name)
        if (query.isEmpty()) return ContactLookup.Failed("قول اسم جهة الاتصال")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            JarvisLog.w(TAG, "lookupContact: READ_CONTACTS not granted")
            return ContactLookup.PermissionNeeded
        }
        val matches: List<Pair<String, String>> = try {
            val pattern = "%${escapeLikePattern(name)}%"
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? ESCAPE '\\'",
                arrayOf(pattern),
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val found = mutableListOf<Pair<String, String>>()
                while (cursor.moveToNext()) {
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val number = if (numberIdx >= 0) cursor.getString(numberIdx) else null
                    if (displayName.isNullOrBlank() || number.isNullOrBlank()) continue
                    val normalized = normalizeArabic(displayName)
                    if (normalized.contains(query) || query.contains(normalized)) {
                        found.add(displayName to number)
                    }
                }
                found
            } ?: emptyList()
        } catch (e: Exception) {
            JarvisLog.e(TAG, "lookupContact: contacts query failed", e)
            return ContactLookup.Failed("مقدرتش أقرا جهات الاتصال (${e.javaClass.simpleName})")
        }
        if (matches.isEmpty()) return ContactLookup.NotFound
        if (matches.size > 1) {
            JarvisLog.w(TAG, "lookupContact: ${matches.size} matches for '$name', refusing to guess")
            return ContactLookup.Ambiguous
        }
        val (displayName, number) = matches.single()
        return ContactLookup.Found(displayName, number)
    }

    /**
     * Defect 3: 4.21.7 always used ACTION_DIAL in both permission branches
     * (the "بيتصل بـ X" branch was dead code) and scanned the whole contacts
     * table twice with no filter.
     *
     * Now: a SINGLE filtered query ([lookupContact]: `DISPLAY_NAME LIKE ?`,
     * one query, no full-table scan), then Arabic-normalised matching in
     * memory. With CALL_PHONE granted the contact is really dialled via
     * ACTION_CALL. Without it, [CallResult.PermissionNeeded] is returned so
     * the UI can request the permission; ACTION_DIAL is used only when the
     * user explicitly declined it ([permissionDeclined] == true), and the
     * spoken reply says so honestly (see [callReply]).
     */
    fun callContact(name: String, permissionDeclined: Boolean = false): CallResult {
        val found = lookupContact(name)
        if (found is ContactLookup.Failed) return CallResult.Failed(found.reason)
        if (found == ContactLookup.PermissionNeeded) {
            return CallResult.Failed("محتاج إذن جهات الاتصال — افتح التطبيق واديني الإذن")
        }
        if (found == ContactLookup.NotFound) return CallResult.NotFound(name)
        if (found == ContactLookup.Ambiguous) {
            return CallResult.Failed("لقيت أكتر من رقم، افتح جهات الاتصال واختار الرقم بنفسك")
        }
        val (displayName, number) = (found as ContactLookup.Found).let { it.displayName to it.number }
        val hasCallPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        return when (CallRouter.decide(hasCallPermission, permissionDeclined, true)) {
            CallAction.DIRECT_CALL -> {
                val intent = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null))
                when (launchOutcome(intent, "الاتصال بـ $displayName")) {
                    LaunchOutcome.STARTED -> CallResult.Calling(number)
                    LaunchOutcome.NOTIFIED ->
                        CallResult.Failed("النظام مانع فتح شاشة الاتصال في الخلفية — حطيت إشعار، دوس عليه يكمل الاتصال بـ $displayName")
                    LaunchOutcome.FAILED ->
                        CallResult.Failed("مش قادر أتصل بـ $displayName — النظام رفض")
                }
            }
            CallAction.PERMISSION_NEEDED -> CallResult.PermissionNeeded
            CallAction.DIALER_FALLBACK -> {
                val intent = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
                when (launchOutcome(intent, "الاتصال بـ $displayName")) {
                    LaunchOutcome.STARTED -> CallResult.DialerOpened(number)
                    LaunchOutcome.NOTIFIED ->
                        CallResult.Failed("النظام مانع فتح شاشة الاتصال في الخلفية — حطيت إشعار، دوس عليه يكمل الاتصال بـ $displayName")
                    LaunchOutcome.FAILED ->
                        CallResult.Failed("مش قادر أتصل بـ $displayName — النظام رفض")
                }
            }
            CallAction.NOT_FOUND -> CallResult.NotFound(name) // unreachable: lookupContact already returned NotFound above
        }
    }

    private fun callReply(result: CallResult, name: String): String = when (result) {
        is CallResult.Calling -> "بيتصل بـ $name"
        CallResult.PermissionNeeded -> "محتاج إذن الاتصال عشان أتصل مباشرة — اديني إذن المكالمات الأول"
        is CallResult.DialerOpened ->
            "أنت رفضت إذن الاتصال المباشر، ففتحت لوحة الاتصال برقم ${result.number} — دوس اتصال بنفسك"
        is CallResult.NotFound -> "مش لاقي جهة اتصال اسمها «$name»"
        is CallResult.Failed -> result.reason
    }

    /** Escape LIKE wildcards in the raw (unnormalised) name used for the filtered query. */
    private fun escapeLikePattern(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    // ------------------------------------------------- settings panel (defect 4)

    /**
     * Defect 4: 4.21.7 only opened the wifi/bluetooth settings *pages*, and
     * the brightness panel (`panel="display"`) fell through to the main
     * settings page — nothing was ever actually toggled, and the reply
     * implied otherwise.
     *
     * Android 10+ forbids apps from toggling wifi directly
     * (`WifiManager.setWifiEnabled` is a no-op for non-system apps), so
     * opening the real Settings Panel is the correct behaviour: the user
     * flips the switch there with one tap. Bluetooth has no Settings
     * Panel, so it opens the bluetooth settings page instead.
     * Brightness opens the display settings page. Replies are honest: they
     * say the panel was opened, never that the setting was changed.
     */
    fun openSettings(panel: String): String {
        val (intent, label, reply) = when (panel) {
            "wifi" -> Triple(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_WIFI)
                else Intent(Settings.ACTION_WIFI_SETTINGS),
                "لوحة الواي فاي",
                "فتحت لوحة الواي فاي — شغّلها أو اطفيها من هناك"
            )
            "bluetooth" -> Triple(
                // No Settings Panel exists for bluetooth (Panel only has
                // WIFI / NFC / VOLUME / INTERNET_CONNECTIVITY), so open the
                // bluetooth settings page directly.
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "لوحة البلوتوث",
                "فتحت لوحة البلوتوث — شغّلها أو اطفيها من هناك"
            )
            "display" -> Triple(
                Intent(Settings.ACTION_DISPLAY_SETTINGS),
                "إعدادات الشاشة",
                "فتحت إعدادات الشاشة — ظبّط السطوع من هناك"
            )
            else -> Triple(Intent(Settings.ACTION_SETTINGS), "الإعدادات", "فتحت الإعدادات")
        }
        return when (launchOutcome(intent, label)) {
            LaunchOutcome.STARTED -> reply
            LaunchOutcome.NOTIFIED -> "النظام مانع الفتح المباشر في الخلفية — حطيت إشعار، دوس عليه يفتح $label"
            LaunchOutcome.FAILED -> "مش قادر أفتح «$label» — النظام رفض التشغيل"
        }
    }

    // ------------------------------------------------------- alarm/timer (defect 20)

    /**
     * Defect 20: 4.21.7 called `startActivity` and returned "ظبطت المنبه"
     * whenever no exception was thrown — with no check that a clock app
     * exists or handled the intent.
     *
     * Now the intent is verified with `resolveActivity` first, and
     * [AlarmResult.Scheduled] is only returned when the launch actually
     * started. Note: `EXTRA_SKIP_UI` is only a hint — the clock app may
     * ignore it and show its own UI anyway.
     */
    fun setAlarm(hour: Int, minute: Int, label: String): AlarmResult {
        if (hour !in 0..23 || minute !in 0..59) {
            JarvisLog.w(TAG, "setAlarm: invalid time $hour:$minute")
            return AlarmResult.NotAvailable
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchAlarm(intent, "المنبه")
    }

    fun setTimer(minutes: Int, label: String): AlarmResult {
        if (minutes <= 0) {
            JarvisLog.w(TAG, "setTimer: invalid length $minutes")
            return AlarmResult.NotAvailable
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            // EXTRA_LENGTH is seconds (int). 4.21.7 passed the string "5m", which clock apps ignore.
            putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchAlarm(intent, "المؤقت")
    }

    private fun launchAlarm(intent: Intent, label: String): AlarmResult {
        val resolved = try {
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "launchAlarm: resolveActivity failed for $label", e)
            null
        }
        if (resolved == null) {
            JarvisLog.w(TAG, "launchAlarm: no clock app resolves $label intent")
            return AlarmResult.NotAvailable
        }
        return when (launchOutcome(intent, label)) {
            LaunchOutcome.STARTED -> AlarmResult.Scheduled
            else -> {
                JarvisLog.w(TAG, "launchAlarm: $label intent did not start")
                AlarmResult.NotAvailable
            }
        }
    }

    private fun alarmReply(result: AlarmResult, hour: Int, minute: Int): String = when (result) {
        AlarmResult.Scheduled -> "ظبطت المنبه على $hour:${if (minute < 10) "0" else ""}$minute"
        AlarmResult.NotAvailable -> "مفيش تطبيق ساعة يقدر يظبط المنبه"
    }

    private fun timerReply(result: AlarmResult, minutes: Int): String = when (result) {
        AlarmResult.Scheduled -> "ظبطت مؤقت $minutes دقيقة"
        AlarmResult.NotAvailable -> "مفيش تطبيق ساعة يقدر يظبط المؤقت"
    }

    // ------------------------------------------- reminders (defect 26, Phase 3)

    /**
     * Real reminder (not a timer): schedules it with [ReminderScheduler]
     * — exact alarm where permitted, WorkManager fallback otherwise — and
     * says honestly which path was used, so the user knows a fallback
     * reminder may arrive a few minutes late on a dozing phone.
     */
    fun setReminder(args: JSONObject): String {
        val triggerAt = args.optLong("trigger_at", 0L)
        val text = args.optString("text", "تذكير").trim().ifEmpty { "تذكير" }
        if (triggerAt <= System.currentTimeMillis()) {
            return "مش عارف أظبط التذكير — الوقت اللي قلته فات، قول وقت تاني"
        }
        val reminder = Reminder(UUID.randomUUID().toString(), triggerAt, text)
        val whenAr = ReminderScheduler.formatTimeAr(triggerAt, System.currentTimeMillis())
        val what = if (text == "تذكير") "" else " — «$text»"
        return when (val outcome = ReminderScheduler.schedule(context, reminder)) {
            ScheduleOutcome.ExactAlarm -> "تمام، هفكرك $whenAr$what"
            ScheduleOutcome.WorkManagerFallback ->
                "تمام، هفكرك $whenAr$what — ملحوظة: المنبه الدقيق مش مسموح " +
                    "على جهازك، فهفكرك عن طريق النظام وممكن يتأخر شوية"
            is ScheduleOutcome.Failed -> "مقدرتش أظبط التذكير: ${outcome.reason}"
        }
    }

    fun listReminders(): String {
        val all = ReminderStore.listAll(context).sortedBy { it.triggerAtMillis }
        if (all.isEmpty()) return "مفيش تذكيرات عليك"
        val now = System.currentTimeMillis()
        val sb = StringBuilder("التذكيرات اللي عليك:")
        for (reminder in all.take(10)) {
            sb.append("\n• ")
                .append(ReminderScheduler.formatTimeAr(reminder.triggerAtMillis, now))
                .append(" — ").append(reminder.text)
        }
        if (all.size > 10) sb.append("\nو ${all.size - 10} كمان")
        return sb.toString()
    }

    /**
     * Cancels reminders: all of them (`all=true`), the ones matching a
     * text filter, or — with neither — the single reminder when there is
     * exactly one (when there are several, it lists them and asks which).
     * Cancelling is the user's own explicit command, so no confirmation
     * is asked here (defect 25: the command IS the confirmation).
     */
    fun cancelReminders(args: JSONObject): String {
        if (args.optBoolean("all", false)) {
            val count = ReminderStore.listAll(context).size
            ReminderScheduler.cancelAll(context)
            return if (count == 0) "مفيش تذكيرات أصلاً عشان ألغيها"
            else "لغيت كل التذكيرات ($count)"
        }
        val filter = args.optString("text", "").trim()
        if (filter.isNotEmpty()) {
            val removed = ReminderStore.removeMatching(context, normalizeArabic(filter))
            for (reminder in removed) ReminderScheduler.cancelScheduled(context, reminder.id)
            return when {
                removed.isEmpty() -> "مفيش تذكير فيه «$filter»"
                removed.size == 1 -> "لغيت التذكير «${removed.single().text}»"
                else -> "لغيت ${removed.size} تذكيرات فيها «$filter»"
            }
        }
        val existing = ReminderStore.listAll(context)
        return when {
            existing.isEmpty() -> "مفيش تذكيرات أصلاً عشان ألغيها"
            existing.size == 1 -> {
                val only = existing.single()
                ReminderScheduler.cancel(context, only.id)
                "لغيت التذكير «${only.text}»"
            }
            else -> "عندك ${existing.size} تذكيرات — قولي أنهي واحد، " +
                "مثلاً: الغي تذكير الدوا\n${listReminders()}"
        }
    }

    // ---------------------------------------------- web search (defect 26, Phase 3)

    /**
     * Real search: launches the system's web-search intent
     * ([Intent.ACTION_WEB_SEARCH]) with the query — or a YouTube search
     * page for `youtube=true`. Falls back to a Google search URL when no
     * app handles the search intent. Never types into an open text field.
     */
    fun webSearch(args: JSONObject): String {
        val query = args.optString("query", "").trim()
        if (query.isEmpty()) return "قول عايز تدور على إيه"
        val youtube = args.optBoolean("youtube", false)
        val label = if (youtube) "بحث يوتيوب عن «$query»" else "بحث عن «$query»"
        val encoded = URLEncoder.encode(query, Charsets.UTF_8)
        val intent = if (youtube) {
            Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse("https://www.youtube.com/results?search_query=$encoded")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        } else {
            val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                putExtra(SearchManager.QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = try {
                context.packageManager.resolveActivity(searchIntent, PackageManager.MATCH_DEFAULT_ONLY)
            } catch (e: Exception) {
                JarvisLog.w(TAG, "webSearch: resolveActivity failed, using Google URL", e)
                null
            }
            if (resolved != null) {
                searchIntent
            } else {
                Intent(
                    Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://www.google.com/search?q=$encoded")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            }
        }
        return when (launchOutcome(intent, label)) {
            LaunchOutcome.STARTED ->
                if (youtube) "دورت في يوتيوب على «$query»" else "دورت على «$query»"
            LaunchOutcome.NOTIFIED ->
                "النظام مانع الفتح المباشر في الخلفية — حطيت إشعار، دوس عليه يفتح $label"
            LaunchOutcome.FAILED -> "مش قادر أفتح البحث عن «$query» — النظام رفض"
        }
    }

    // ------------------------------------------- send message (defect 26, Phase 3)

    /**
     * Sends a message — INTENTS ONLY, and only after the router's
     * confirmation (sending is sensitive, defect 25). Resolves the contact
     * by name, then opens the SMS app (`ACTION_SENDTO smsto:`) or WhatsApp
     * (`wa.me` link) with the text pre-filled. The reply NEVER claims the
     * message was sent: the user reviews it and taps send themselves.
     */
    fun sendMessage(args: JSONObject): String {
        val name = args.optString("name", "").trim()
        val text = args.optString("text", "").trim()
        val whatsapp = args.optString("channel", "sms") == "whatsapp"
        if (name.isEmpty() || text.isEmpty()) return "قول لمين والرسالة إيه"
        return when (val found = lookupContact(name)) {
            is ContactLookup.Found -> {
                val intent = if (whatsapp) {
                    MessageSender.buildWhatsAppIntent(
                        found.number, text, MessageSender.isWhatsAppInstalled(context)
                    )
                } else {
                    MessageSender.buildSmsIntent(found.number, text)
                }
                val appName = if (whatsapp) "الواتساب" else "الرسايل"
                when (launchOutcome(intent, "رسالة لـ${found.displayName}")) {
                    LaunchOutcome.STARTED ->
                        "فتحت $appName لـ${found.displayName} والرسالة جاهزة — " +
                            "راجعها ودوس إرسال بنفسك"
                    LaunchOutcome.NOTIFIED ->
                        "النظام مانع الفتح المباشر في الخلفية — حطيت إشعار، " +
                            "دوس عليه يفتح الرسالة لـ${found.displayName}"
                    LaunchOutcome.FAILED ->
                        "مش قادر أفتح $appName لـ${found.displayName} — النظام رفض"
                }
            }
            ContactLookup.NotFound -> "مش لاقي جهة اتصال اسمها «$name»"
            ContactLookup.Ambiguous -> "لقيت أكتر من رقم ل«$name» — حدد أنهي واحد بالظبط"
            ContactLookup.PermissionNeeded -> "محتاج إذن جهات الاتصال — افتح التطبيق واديني الإذن"
            is ContactLookup.Failed -> found.reason
        }
    }

    // ------------------------------------------------------------ volume / media

    fun volume(direction: String): String {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "مش قادر أتحكم في الصوت"
            val down = "down".equals(direction, ignoreCase = true)
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (down) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
            if (down) "وطّيت الصوت" else "علّيت الصوت"
        } catch (e: Exception) {
            JarvisLog.e(TAG, "volume failed", e)
            "فشل التحكم في الصوت: ${e.message}"
        }
    }

    fun volume2(direction: String): String {
        if (!"mute".equals(direction, ignoreCase = true)) return volume(direction)
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "مش قادر أتحكم في الصوت"
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_TOGGLE_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
            "كتمت/رجّعت الصوت"
        } catch (e: Exception) {
            JarvisLog.e(TAG, "volume2 mute failed", e)
            "فشل الكتم: ${e.message}"
        }
    }

    fun media(action: String): String {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "مفيش مشغّل ميديا استجاب"
            val keyCode = when (action) {
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> KeyEvent.KEYCODE_MEDIA_PLAY
            }
            val now = SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            when (action) {
                "pause" -> "وقّفت التشغيل"
                "next" -> "اللي بعده"
                "previous" -> "رجّعت للي قبله"
                else -> "شغّلت"
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "media($action) failed", e)
            "مفيش مشغّل ميديا استجاب"
        }
    }

    // ------------------------------------------------------------ device info

    fun deviceInfo(what: String): String {
        val calendar = Calendar.getInstance()
        return when (what) {
            "date" -> "النهارده ${Weekday.name(calendar.get(Calendar.DAY_OF_WEEK))} " +
                "${calendar.get(Calendar.DAY_OF_MONTH)}/${calendar.get(Calendar.MONTH) + 1}"
            "battery" -> {
                val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (battery != null) {
                    val level = battery.getIntExtra("level", -1)
                    val scale = battery.getIntExtra("scale", 100)
                    if (level < 0 || scale <= 0) "مش قادر اقرا البطاريه"
                    else "البطاريه ${(level * 100) / scale} في الميه"
                } else {
                    "مش قادر اقرا البطاريه"
                }
            }
            else -> {
                val hour = calendar.get(Calendar.HOUR_OF_DAY)
                val minute = calendar.get(Calendar.MINUTE)
                val period = if (hour >= 12) "مساءً" else "صباحاً"
                val hour12 = hour % 12
                "الساعه ${if (hour12 != 0) hour12 else 12}" +
                    (if (minute > 0) " و$minute دقيقه" else "") + " $period"
            }
        }
    }

    // ------------------------------------------------------------ apps

    fun installedAppsSummary(): String {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = packageManager.queryIntentActivities(intent, 0)
        val sb = StringBuilder()
        for (info in activities) {
            val label = info.loadLabel(packageManager).toString()
                .replace('\n', ' ').replace('|', ' ').replace(';', ' ').trim()
            if (label.isNotEmpty()) {
                sb.append(label).append('|').append(info.activityInfo.packageName).append(';')
            }
        }
        return sb.toString()
    }

    fun findApp(query: String): String {
        val normalized = normalizeArabic(query)
        if (normalized.isEmpty()) return "اكتب اسم أو جزء من اسم التطبيق"
        val packageManager = context.packageManager
        val installed = packageManager.getInstalledApplications(0)
        val sb = StringBuilder()
        var count = 0
        for (app in installed) {
            val label = packageManager.getApplicationLabel(app).toString()
            val normalizedLabel = normalizeArabic(label)
            val normalizedPkg = normalizeArabic(app.packageName)
            if (normalizedLabel.contains(normalized) || normalizedPkg.contains(normalized)) {
                val launchable = packageManager.getLaunchIntentForPackage(app.packageName) != null
                sb.append(label).append(" - ").append(app.packageName)
                    .append(if (launchable) " (قابل للفتح)" else " (مش قابل للفتح مباشرة)").append("\n")
                count++
                if (count >= 8) break
            }
        }
        return if (count == 0) "مفيش أي تطبيق على الجهاز يطابق «$query»" else sb.toString().trim()
    }

    fun listAllApps(): String {
        val packageManager = context.packageManager
        val installed = packageManager.getInstalledApplications(0)
        val sb = StringBuilder()
        var count = 0
        for (app in installed) {
            sb.append(packageManager.getApplicationLabel(app).toString().replace('\n', ' ').trim())
                .append(" - ").append(app.packageName).append("\n")
            count++
            if (count >= 300) {
                sb.append("... (أكتر من 300 تطبيق، استخدم find_app للبحث)")
                break
            }
        }
        return sb.toString().trim()
    }

    fun openApp(args: JSONObject): String {
        val packageManager = context.packageManager
        var name = args.optString("package_name", "").trim()
        val appName = args.optString("app_name", "").trim()
        if (name.isNotEmpty()) {
            val launchIntent = packageManager.getLaunchIntentForPackage(name)
            if (launchIntent != null) {
                val appInfo = safeAppInfo(packageManager, name)
                if (appInfo != null) {
                    name = packageManager.getApplicationLabel(appInfo).toString()
                }
                return launch(launchIntent, name)
            }
            if (appName.isNotEmpty()) name = appName
        } else {
            name = appName
        }
        val normalized = normalizeArabic(name)
        if (normalized.isEmpty()) return "قول اسم التطبيق اللي عايز تفتحه"
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = packageManager.queryIntentActivities(intent, 0)
        val matches = StringBuilder()
        var count = 0
        var pkg: String? = null
        var label: String? = null
        for (info in activities) {
            val appLabel = info.loadLabel(packageManager).toString()
            val normalizedLabel = normalizeArabic(appLabel)
            val score = when {
                normalizedLabel == normalized -> 4
                normalizedLabel.startsWith(normalized) -> 3
                normalizedLabel.contains(normalized) || normalized.contains(normalizedLabel) -> 2
                else -> 0
            }
            if (score >= 2) {
                count++
                pkg = info.activityInfo.packageName
                matches.append(appLabel).append("، ")
                label = appLabel
            }
        }
        if (count == 0) return "مش لاقي تطبيق اسمه «$name» عندك — قول لبوب إنه مش متسطب"
        if (count > 1) {
            return "فيه كذا تطبيق يطابق «$name»: ${matches.substring(0, matches.length - 2)} — اسأل بوب يقصد أنهي بالظبط"
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(pkg!!)
            ?: return "مش قادر أفتح «$label»"
        return launch(launchIntent, label!!)
    }

    private fun safeAppInfo(packageManager: PackageManager, pkg: String): ApplicationInfo? {
        return try {
            packageManager.getApplicationInfo(pkg, 0)
        } catch (e: Exception) {
            JarvisLog.w(TAG, "safeAppInfo: no app info for $pkg: ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------ launching

    private fun launch(intent: Intent, label: String): String {
        return when (launchOutcome(intent, "فتح $label")) {
            LaunchOutcome.STARTED -> "فتحت $label"
            LaunchOutcome.NOTIFIED -> "النظام مانع الفتح المباشر في الخلفية — حطيت إشعار، دوس عليه يفتح $label"
            LaunchOutcome.FAILED -> "مش قادر أفتح «$label» — النظام رفض التشغيل"
        }
    }

    /**
     * Tries a direct launch (with NEW_TASK); on failure falls back to a
     * tap-notification that carries the same intent. Returns which path won.
     */
    private fun launchOutcome(intent: Intent, label: String): LaunchOutcome {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            LaunchOutcome.STARTED
        } catch (e: Exception) {
            JarvisLog.w(TAG, "launchOutcome: direct start failed for $label, trying notification: ${e.message}")
            if (notifyTap(intent, label)) LaunchOutcome.NOTIFIED else LaunchOutcome.FAILED
        }
    }

    private fun notifyTap(intent: Intent, label: String): Boolean {
        return try {
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    "jarvis_actions",
                    "أوامر جارفيس",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
            val id = (System.currentTimeMillis() % 2_000_000_000).toInt()
            val pending = PendingIntent.getActivity(
                context, id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = Notification.Builder(context, "jarvis_actions")
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("جارفيس")
                .setContentText("دوس هنا: $label")
                .setContentIntent(pending)
                .setAutoCancel(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    builder.setFullScreenIntent(pending, true)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "notifyTap: setFullScreenIntent failed: ${e.message}")
                }
            }
            notificationManager.notify(id, builder.build())
            true
        } catch (e: Exception) {
            JarvisLog.e(TAG, "notifyTap failed for $label", e)
            false
        }
    }

    companion object {
        /**
         * Static-style entry points used by [OfflineSession] (and the
         * accessibility service path): `DeviceActions.execute(ctx, tool, args)`.
         * Phase 2 shipped the session calling these as if they were static
         * while the class only had instance methods — these thin wrappers
         * delegate to a fresh instance so the offline call path compiles
         * and works. No behaviour change: the instance method does the work.
         */
        fun execute(context: Context, tool: String, args: JSONObject = JSONObject()): String =
            DeviceActions(context).execute(tool, args)

        fun installedAppsSummary(context: Context): String =
            DeviceActions(context).installedAppsSummary()

        /**
         * Arabic normalisation, ported verbatim from 4.21.7: strips diacritics
         * and tatweel, unifies alef forms to ا, ة to ه, ى/ئ to ي, ؤ to و,
         * lowercases (US locale) and trims.
         */
        fun normalizeArabic(str: String?): String {
            if (str == null) return ""
            return str.replace(Regex("[\\u064B-\\u0652\\u0670\\u0640]"), "")
                .replace('\u0623', '\u0627') // أ -> ا
                .replace('\u0625', '\u0627') // إ -> ا
                .replace('\u0622', '\u0627') // آ -> ا
                .replace('\u0671', '\u0627') // ٱ -> ا
                .replace('\u0629', '\u0647') // ة -> ه
                .replace('\u0649', '\u064A') // ى -> ي
                .replace('\u0626', '\u064A') // ئ -> ي
                .replace('\u0624', '\u0648') // ؤ -> و
                .trim().lowercase(Locale.US)
        }
    }
}
