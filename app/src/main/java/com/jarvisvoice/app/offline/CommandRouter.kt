package com.jarvisvoice.app.offline

import com.jarvisvoice.app.device.ArabicText
import com.jarvisvoice.app.util.JarvisLog
import org.json.JSONObject
import java.util.regex.Pattern

/**
 * Offline command router: matches a normalized Arabic (or English) utterance
 * against the ~20 fixed on-device tools and returns a [Result] describing the
 * tool, its args, and whether the user must confirm first.
 *
 * Kotlin port of `CommandRouter.java` (4.21.7). Matching is otherwise unchanged,
 * with these fixes:
 *
 * - Defect 26 (part 1 of 2 — Phase 3 does the big expansion): the old 12-word
 *   limit is REMOVED entirely, so long natural sentences route normally.
 *   The old blanket negation rejection (any negation word ANYWHERE in the
 *   sentence killed the command) is replaced by the narrow rule in
 *   [startsWithNegation]: only a command that STARTS with a negation word is
 *   rejected. Rationale: a negation at the start ("بلاش تفتح الواتساب",
 *   "متتصلش بماما") reads as cancelling the command, while a negation later
 *   in the sentence ("افتح الواتساب بلاش تتأخر"، "اتصل بماما ما تستناش")
 *   is usually filler or part of a longer instruction, not a cancellation.
 *   This is a heuristic — it can still misread a leading "ما" in a question
 *   ("ما هو الوقت؟" is unaffected: it is not a tool command anyway) — and
 *   Phase 3 may replace it with a smarter router.
 * - Defect 25: confirmation is required ONLY for sensitive actions
 *   (call, send, payment, delete, settings changes). Everyday commands —
 *   volume, flashlight, open-app, time/date, media, navigation — now execute
 *   immediately (`needsConfirm = false`). See [isSensitiveTool].
 * - Defect 26 (part 2 of 2 — Phase 3): the big expansion — real reminders
 *   (`set_reminder` / `list_reminders` / `cancel_reminders`, parsed by
 *   [ReminderParser], never a timer any more), real web search
 *   (`web_search`, incl. YouTube — an intent launch, never typing into a
 *   field), and message sending (`send_message`, always confirmed, intents
 *   only). "الغي التذكير" is checked before the leading-negation rejection:
 *   cancelling a reminder IS the command, not a negation of one.
 *
 * The pure decision helpers ([norm], [startsWithNegation], [isSensitiveTool],
 * [match]) use no Android APIs and are unit-tested on the JVM.
 */
object CommandRouter {

    private const val TAG = "CommandRouter"

    private val ACCESS_KWS = arrayOf(
        "اقرا", "دوس", "اضغط", "اسكرول", "سكرول", "انزل الشاشه", "اطلع الشاشه",
        "اشعارات", "اكتب", "كتابه", "فكرني", "نبهني", "ذكرني", "ابحث", "دور",
        "دوّر", "ابعت", "read the screen", "read screen", "tap",
        "press", "scroll", "notifications", "type", "go back", "go home"
    )

    class Result {
        var args: JSONObject = JSONObject()
        var confirmQuestion: String? = null
        var needsConfirm: Boolean = false
        var tool: String? = null
    }

    /**
     * Normalises Arabic text. Delegates to [ArabicText.norm] (device module) —
     * the same implementation; kept as a member so existing call sites are unchanged.
     */
    fun norm(str: String): String = ArabicText.norm(str)

    fun editDist(a: String?, b: String?, max: Int): Int {
        if (a == null || b == null) return max + 1
        if (kotlin.math.abs(a.length - b.length) > max) return max + 1
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                val cost = if (a[i - 1] != b[j - 1]) 1 else 0
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > max) return max + 1
            prev = cur
        }
        return prev[b.length]
    }

    private fun core(t: String): String {
        if (t.length > 3 && (t.startsWith("وال") || t.startsWith("بال") ||
                t.startsWith("فال") || t.startsWith("كال"))
        ) return t.substring(3)
        if (t.length > 3 && (t.startsWith("ال") || t.startsWith("لل"))) return t.substring(2)
        return t
    }

    /** Token-level match (with Arabic "ال" and one-letter prefixes, and one typo for words of 4+ letters). No substring hits inside longer words. */
    fun hasFuzzy(text: String, keyword: String): Boolean {
        val kc = core(keyword)
        for (t in text.split(" ")) {
            if (t.isEmpty()) continue
            val tc = core(t)
            if (tc == kc) return true
            if (tc.length == kc.length + 1 && "وبلف".indexOf(tc[0]) >= 0 &&
                tc.substring(1) == kc
            ) return true
            if (kc.length >= 4 && tc.length >= 4 && editDist(tc, kc, 1) <= 1) return true
        }
        return false
    }

    private fun cleanName(str: String): String {
        return str.trim()
            .replace("[.!؟?،,]+$".toRegex(), "")
            .replace("(?u)(لو سمحت|من فضلك|please|يا جارفيس|جارفيس|بسرعه|دلوقتي)$".toRegex(), "")
            .replace("(?u)^(تطبيق|برنامج|ابليكيشن|app)\\s+".toRegex(), "")
            .replace("[.!؟?،,]+$".toRegex(), "")
            .trim()
    }

    fun numberWords(str: String): String {
        val words = arrayOf(
            arrayOf("واحده", "1"), arrayOf("واحد", "1"), arrayOf("اتنين", "2"),
            arrayOf("تنين", "2"), arrayOf("تلاته", "3"), arrayOf("ثلاثه", "3"),
            arrayOf("اربعه", "4"), arrayOf("خمسه", "5"), arrayOf("سته", "6"),
            arrayOf("سبعه", "7"), arrayOf("تمانيه", "8"), arrayOf("ثمانيه", "8"),
            arrayOf("تسعه", "9"), arrayOf("عشره", "10"), arrayOf("حداشر", "11"),
            arrayOf("اتناشر", "12"), arrayOf("عشرين", "20"), arrayOf("عشرون", "20"),
            arrayOf("ثالثه", "3"), arrayOf("الثالثه", "3"), arrayOf("تلاتين", "30"),
            arrayOf("تلات", "3"), arrayOf("اربع", "4"), arrayOf("خمس", "5"),
            arrayOf("سبع", "7"), arrayOf("تمان", "8"), arrayOf("تسع", "9"),
            arrayOf("عشر", "10")
        )
        val ord = arrayOf(
            arrayOf("الواحده", "1"), arrayOf("الاولي", "1"),
            arrayOf("الثانيه عشره", "12"), arrayOf("الحاديه عشره", "11"),
            arrayOf("الثانيه", "2"), arrayOf("التانيه", "2"),
            arrayOf("الثالثه", "3"), arrayOf("التالته", "3"),
            arrayOf("الرابعه", "4"), arrayOf("الخامسه", "5"),
            arrayOf("السادسه", "6"), arrayOf("السابعه", "7"),
            arrayOf("الثامنه", "8"), arrayOf("التاسعه", "9"),
            arrayOf("العاشره", "10")
        )
        var result = str
        for (o in ord) result = result.replace(" ${o[0]} ", " ${o[1]} ")
        for (w in words) result = result.replace(" ${w[0]} ", " ${w[1]} ")
        return result
    }

    private const val NAME_RE = "(?:يا\\s+)?(?:ج[اوي]?ر[دفبوز][يو]?[سزص]|جارفيس|jarvis|jarvice)"

    fun stripName(t: String): String {
        var r = t.replace("^$NAME_RE(?=\\s|$)\\s*".toRegex(), "")
        r = r.replace("\\s*(?<=^|\\s)$NAME_RE$".toRegex(), "").trim()
        return r
    }

    /**
     * Narrow negation rule (defect 26): reject only when the command STARTS
     * with a negation word. Leading "لا / بلاش / إلغي / ألغي / الغاء" as the
     * first token, a first token beginning with "مت" ("متفتحش"، "متتصلش") or a
     * first token exactly "ما" ("ما تفتح") all read as cancelling the command.
     * Negation later in the sentence no longer kills the command.
     * Takes already-normalized text (see [norm]); the first token is checked.
     */
    fun startsWithNegation(normalized: String): Boolean {
        val first = normalized.trim().substringBefore(' ').trim()
        if (first.isEmpty()) return false
        if (first == "لا" || first == "بلاش" || first == "الغي" || first == "الغاء" ||
            first == "ما"
        ) return true
        if (first.startsWith("مت")) return true
        return false
    }

    /**
     * Defect 25: only sensitive actions need confirmation — calling, sending,
     * paying, deleting, and changing settings. Everything else (volume,
     * flashlight, open-app, time/date, media, navigation, typing, reading the
     * screen, screenshots, timers/alarms) executes immediately.
     *
     * `tap_on` still confirms: a tap can land anywhere on screen (including a
     * delete or buy button), so its effect is unpredictable by nature.
     */
    fun isSensitiveTool(tool: String?): Boolean = when (tool) {
        "call_contact", "send_message", "payment", "delete", "change_settings" -> true
        "tap_on" -> true // arbitrary UI tap — effect is unpredictable
        else -> false
    }

    fun match(str: String?): Result? {
        if (str == null) return null
        val trimmed = stripName(norm(str).trim())
        if (trimmed.isEmpty()) return null
        // Defect 26 (Phase 3): "الغي التذكير" is a command in its own right
        // — cancelling a reminder — not a negation of some other command,
        // so it is checked BEFORE the leading-negation rejection below.
        ReminderParser.parseCancel(trimmed)?.let { cancel ->
            return Result().apply {
                tool = "cancel_reminders"
                try {
                    args.put("all", cancel.all)
                    if (cancel.textFilter != null) args.put("text", cancel.textFilter)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build cancel_reminders args", e)
                }
            }
        }
        // Defect 26: narrow negation — only a LEADING negation rejects.
        if (startsWithNegation(trimmed)) return null
        // Defect 26: the old 12-word limit is gone — long sentences route normally.
        val numbered = numberWords(" $trimmed ")
        if (trimmed.matches("صح|صح كده|تمام كده|مظبوط كده|كده تمام".toRegex())) {
            return Result().apply {
                tool = "reply"
                try {
                    args.put("text", "تمام. لو عايز تنفذ أمر، قوله.")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build reply args", e)
                }
            }
        }
        if (trimmed.matches(
                "اهلا|اهلين|اهلا وسهلا|ازيك|ازيك يا جارفيس|عامل ايه|عامله ايه|عامل ايه يا جارفيس|اخبارك|ايه الاخبار|صباح الخير|صباح الفل|صباح النور|مساء الخير|مساء النور|السلام عليكم|هلا|مرحبا|هاي|hello|hi".toRegex()
            )
        ) {
            return Result().apply {
                tool = "reply"
                try {
                    args.put("text", "أهلاً بيك يا بوب! قول أمر وأنا أنفذه.")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build reply args", e)
                }
            }
        }
        if (trimmed.matches("شايف.*|بتشوف.*|تقدر (تقرا|تشوف|تسمع|تتكلم).*".toRegex())) {
            return Result().apply {
                tool = "reply"
                try {
                    args.put("text", "أقدر أقرا اللي على الشاشة لو قلتلي: اقرا الشاشة.")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build reply args", e)
                }
            }
        }
        val callMatcher = Pattern.compile(
            "(?:اتصل ب|اتصل علي|كلم |طلب |رن علي|رن ل|رن ب|دق علي|دق ل|عيط ل|call )\\s*(.+)"
        ).matcher(numbered)
        if (callMatcher.find()) {
            var name = cleanName(callMatcher.group(1))
            if (!(callMatcher.group().startsWith("كلم") ||
                    callMatcher.group().startsWith("طلب") ||
                    callMatcher.group().startsWith("call"))
            ) {
                name = name.replace("(?u)^بـ?".toRegex(), "")
            }
            name = name.trim()
            if (name.isNotEmpty()) {
                return Result().apply {
                    tool = "call_contact"
                    try {
                        args.put("name", name)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build call_contact args", e)
                    }
                    needsConfirm = true
                    confirmQuestion = "هتصل بـ$name، موافق؟"
                }
            }
        }
        // --- Defect 26 (Phase 3): send a message — ALWAYS confirmed, because
        // sending is sensitive (see isSensitiveTool). Intents only: the
        // message app opens with the text pre-filled and the user taps send.
        // The text is taken from the RAW utterance when possible, so the
        // recipient sees the message exactly as the user said it.
        MessageParser.parse(trimmed)?.let { parsed ->
            val displayText = MessageParser.extractRawMessage(str, parsed) ?: parsed.text
            return Result().apply {
                tool = "send_message"
                try {
                    args.put("name", parsed.recipient)
                    args.put("text", displayText)
                    args.put(
                        "channel",
                        if (parsed.channel == MessageChannel.WHATSAPP) "whatsapp" else "sms"
                    )
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build send_message args", e)
                }
                needsConfirm = true
                val where = if (parsed.channel == MessageChannel.WHATSAPP) "واتساب" else "رسالة"
                confirmQuestion = "هبعت $where لـ${parsed.recipient}: «$displayText» — أبعت؟"
            }
        }
        // --- Defect 26 (Phase 3): REAL reminders (not a timer) ---
        // List: "إيه التذكيرات اللي عليا" / "وريني التذكيرات".
        if (ReminderParser.isListIntent(trimmed)) {
            return Result().apply { tool = "list_reminders" }
        }
        // Create: "فكرني بعد 10 دقايق أشرب دوا" / "فكرني الساعة 5 أشرب دوا".
        // (Cancel was already handled before the negation check above.)
        if (trimmed.contains("فكرني") || trimmed.contains("نبهني") ||
            trimmed.contains("ذكرني")
        ) {
            ReminderParser.parse(numbered, System.currentTimeMillis())?.let { parsed ->
                return Result().apply {
                    tool = "set_reminder"
                    try {
                        args.put("trigger_at", parsed.triggerAtMillis)
                        args.put("text", parsed.text)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build set_reminder args", e)
                    }
                }
            }
            // Unparseable reminder ("فكرني بعد شوية" — no usable time):
            // fall through. The alarm block below may still catch
            // "فكرني الساعة 5" as a real alarm; anything else ends as
            // "مش فاهم" rather than silently becoming a timer.
        }
        var max = 0
        // Defect 26 (Phase 3): "فكرني / نبهني / ذكرني" are NO LONGER timer
        // triggers — they are real reminders handled above, and must never
        // silently degrade into a timer again. Only real timer words reach here.
        if (numbered.contains(" تايمر") || numbered.contains("موقت") ||
            numbered.contains("مؤقت") || numbered.contains(" عداد") ||
            numbered.contains("timer")
        ) {
            val numMatcher = Pattern.compile("([0-9]+)").matcher(numbered)
            if (numMatcher.find()) {
                try {
                    max = numMatcher.group(1).toInt()
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not parse timer minutes", e)
                }
                if (max > 0) {
                    if (numbered.contains("ثاني") || numbered.contains("ثوان") ||
                        numbered.contains("second")
                    ) {
                        max = maxOf(1, (max + 59) / 60)
                    } else if (numbered.contains("ساعه") || numbered.contains("ساعات") ||
                        numbered.contains("hour") || numbered.contains(" hr")
                    ) {
                        max *= 60
                    }
                    return Result().apply {
                        tool = "set_timer"
                        try {
                            args.put("minutes", max)
                        } catch (e: Exception) {
                            JarvisLog.w(TAG, "could not build set_timer args", e)
                        }
                    }
                }
            }
            if (!numbered.contains("ساعه") && !numbered.contains("ساعات")) return null
            return Result().apply {
                tool = "set_timer"
                try {
                    args.put("minutes", 60)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build set_timer args", e)
                }
            }
        }
        if (numbered.contains("منبه") || numbered.contains("صحيني") ||
            numbered.contains("فكرني") || numbered.contains("قومني") ||
            numbered.contains("نبهني") || numbered.contains("ذكرني") ||
            numbered.contains("alarm") || numbered.contains("wake me")
        ) {
            val alarmMatcher = Pattern.compile(
                "([0-9]{1,2})(?:\\s*[:.]\\s*([0-9]{1,2}))?"
            ).matcher(numbered)
            if (alarmMatcher.find()) {
                try {
                    var hour = alarmMatcher.group(1).toInt()
                    var minute = if (alarmMatcher.group(2) != null) alarmMatcher.group(2).toInt() else 0
                    if (alarmMatcher.group(2) == null) {
                        if (numbered.contains("ونص") || numbered.contains(" ونص ")) minute = 30
                        else if (numbered.contains("وربع")) minute = 15
                        else if (numbered.contains("وتلت")) minute = 45
                    }
                    val pm = numbered.contains("الضهر") || numbered.contains("الظهر") ||
                        numbered.contains("العصر") || numbered.contains("المغرب") ||
                        numbered.contains("العشيه") || numbered.contains("الليل") ||
                        numbered.contains("بليل") || numbered.contains("مساء") ||
                        numbered.contains("pm")
                    val am = numbered.contains("الصبح") || numbered.contains("الفجر") ||
                        numbered.contains("صباح") || numbered.contains("الضحى") ||
                        numbered.contains("am")
                    if (pm && am) return null
                    if (pm && hour < 12) hour += 12
                    if (am && hour == 12) hour = 0
                    val finalHour = if (numbered.contains("الليل") && hour == 12) 0 else hour
                    if (finalHour in 0..23 && minute <= 59) {
                        return Result().apply {
                            tool = "set_alarm"
                            try {
                                args.put("hour", finalHour)
                                args.put("minute", minute)
                            } catch (e: Exception) {
                                JarvisLog.w(TAG, "could not build set_alarm args", e)
                            }
                        }
                    }
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not parse alarm time", e)
                    return null
                }
            }
            return null
        }
        if (hasFuzzy(numbered, "كشاف") || hasFuzzy(numbered, "كشف") || hasFuzzy(numbered, "مصباح") ||
            // "كشف" is matched as its own keyword (fix 2026-12-01,
            // phone-tested): the STT hears "ولّع الكشاف" as "ولا كشف", and
            // "كشف" is only 3 letters, so the fuzzy branch's 4-letter guard
            // never matches it against "كشاف". Token-level exact match only
            // — "اكشف" (reveal) does NOT fire the torch.
            // "فلاش" is matched EXACTLY, not fuzzy: the negation word "بلاش"
            // ("don't") is edit-distance 1 from "فلاش" and used to fire the
            // torch branch for sentences like "افتح الواتساب بلاش تتاخر".
            numbered.contains("فلاش") || hasFuzzy(numbered, "ليد") ||
            hasFuzzy(numbered, "لمبه") || numbered.contains("النور") ||
            numbered.contains("نور التليفون") || numbered.contains("تورش") ||
            numbered.contains("flashlight") || numbered.contains("torch")
        ) {
            // Defect 25: flashlight executes immediately, no confirmation.
            val off = numbered.contains("اطفي") || numbered.contains("طفي") ||
                numbered.contains("قفل") || numbered.contains("اقفل") ||
                numbered.contains("سكر") || numbered.contains("عتم") ||
                numbered.contains(" off")
            return Result().apply {
                tool = "torch"
                needsConfirm = false
                confirmQuestion = if (off) "هطفي الكشاف، موافق؟" else "هشغل الكشاف، موافق؟"
                try {
                    args.put("on", !off)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build torch args", e)
                }
            }
        }
        if ((hasFuzzy(numbered, "المزيكا") && (numbered.contains("وقف") || numbered.contains("باوز"))) ||
            numbered.contains("ايقاف الاغنيه") || numbered.contains("وقف الاغنيه") ||
            numbered.contains("وقف الاغاني") || numbered.contains("وقف الموسيقي") ||
            numbered.contains("وقف التراك") || numbered.contains("وقف الصوت ده") ||
            numbered.contains("باوز") || numbered.contains("pause") ||
            numbered.contains("stop the music")
        ) {
            return simple("media", "action", "pause")
        }
        if ((hasFuzzy(numbered, "المزيكا") && (numbered.contains("كمل") || numbered.contains("شغل"))) ||
            numbered.contains("كمل الاغنيه") || numbered.contains("كمل الاغاني") ||
            numbered.contains("شغل الاغاني") || numbered.contains("شغل الموسيقي") ||
            numbered.contains("شغل تراك") || numbered.contains("كمل التراك") ||
            numbered.contains("play") || numbered.contains("resume")
        ) {
            return simple("media", "action", "play")
        }
        if (((hasFuzzy(numbered, "الاغنيه") && (numbered.contains("بعدها") || numbered.contains("بعده"))) ||
                numbered.contains("اللي بعده") || numbered.contains("الي بعدها") ||
                numbered.contains("التالي") || numbered.contains("التراك اللي بعده") ||
                numbered.contains("سكيب") || numbered.contains("next track") ||
                numbered.contains("skip")) &&
            !numbered.contains("دوس") && !numbered.contains("اضغط") && !numbered.contains("كليك")
        ) {
            return simple("media", "action", "next")
        }
        if (((hasFuzzy(numbered, "الاغنيه") && (numbered.contains("فاتت") || numbered.contains("فات") || numbered.contains("اللي قبله"))) ||
                numbered.contains("اللي قبله") || numbered.contains("الي قبلها") ||
                numbered.contains("السابق") || numbered.contains("رجع الاغنيه") ||
                numbered.contains("التراك اللي فات") || numbered.contains("previous track")) &&
            !numbered.contains("دوس") && !numbered.contains("اضغط") && !numbered.contains("كليك")
        ) {
            return simple("media", "action", "previous")
        }
        if (numbered.contains("لقطه شاشه") || numbered.contains("لقطه الشاشه") ||
            hasFuzzy(numbered, "سكرين") || numbered.contains("سكرينشوت") ||
            numbered.contains("خد صوره الشاشه") || numbered.contains("صور الشاشه") ||
            numbered.contains("صوروا الشاشه") || numbered.contains("صورلي الشاشه") ||
            numbered.contains("خد سكرين") || numbered.contains("screenshot")
        ) {
            return Result().apply { tool = "screenshot" }
        }
        if (numbered.contains("ارجع") || numbered.contains("رجوع") ||
            numbered.contains("رجعني") || numbered.contains(" باك ") ||
            numbered.contains(" go back") || numbered.contains(" back")
        ) {
            return simpleNoArgs("nav", "which", "back")
        }
        if (hasFuzzy(numbered, "الرييسيه") || numbered.contains("هوم") ||
            numbered.contains("الهوم") || numbered.contains("الصفحه الرئيسيه") ||
            numbered.contains("القائمه الرئيسيه") || numbered.contains("اخرج بره") ||
            numbered.contains("اخرج خالص") || numbered.contains("اقفل التطبيق") ||
            numbered.contains(" go home") || numbered.contains("home screen")
        ) {
            return simpleNoArgs("nav", "which", "home")
        }
        if (numbered.contains("التطبيقات الاخيره") || numbered.contains("المفتوحه") ||
            numbered.contains("recents") || numbered.contains("recent apps")
        ) {
            return simpleNoArgs("nav", "which", "recents")
        }
        if (hasFuzzy(numbered, "الاشعارات") || numbered.contains("النوتيفيكيشن") ||
            numbered.contains("التنبيهات") || numbered.contains("notifications")
        ) {
            return simpleNoArgs("nav", "which", "notifications")
        }
        if (numbered.contains("انزل") || numbered.contains("نزّل") ||
            numbered.contains("اسكرول لتحت") || numbered.contains("سكرول لتحت") ||
            numbered.contains("نزل الشاشه") || numbered.contains("scroll down")
        ) {
            return simpleNoArgs("scroll2", "direction", "down")
        }
        if (numbered.contains("اطلع") || numbered.contains("طلّع") ||
            numbered.contains("اسكرول لفوق") || numbered.contains("سكرول لفوق") ||
            numbered.contains("طلع الشاشه") || numbered.contains("scroll up")
        ) {
            return simpleNoArgs("scroll2", "direction", "up")
        }
        if (numbered.contains("كتم") || numbered.contains("صامت") ||
            numbered.contains("اسكات") || numbered.contains("ميوت") ||
            numbered.contains("هادي") || numbered.contains("mute")
        ) {
            // Defect 25: mute executes immediately, no confirmation.
            return simpleNoArgs("volume2", "direction", "mute")
        }
        if (numbered.contains("الاضاءه") || numbered.contains("السطوع") ||
            numbered.contains("brightness")
        ) {
            return Result().apply {
                tool = "open_settings"
                try {
                    args.put("panel", "display")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build open_settings args", e)
                }
            }
        }
        if (trimmed.split(" ").size <= 6 &&
            (numbered.contains("كم الساعه") || numbered.contains("الساعه الان") ||
                numbered.contains("الساعه كام") || numbered.contains("الساعه كم") ||
                numbered.contains("كام الساعه") || numbered.contains("الوقت") ||
                numbered.contains("what time"))
        ) {
            return simpleNoArgs("device_info", "what", "time")
        }
        if (trimmed.split(" ").size <= 6 &&
            (numbered.contains("تاريخ") || numbered.contains("التاريخ") ||
                numbered.contains("النهارده كام") || numbered.contains("اليوم ايه") ||
                numbered.contains("what date") || numbered.contains("what day"))
        ) {
            return simpleNoArgs("device_info", "what", "date")
        }
        if (trimmed.split(" ").size <= 6 &&
            (hasFuzzy(numbered, "البطاريه") || numbered.contains("الشحن") ||
                numbered.contains("فيه شحن") || numbered.contains("الشاحن") ||
                numbered.contains("battery"))
        ) {
            return simpleNoArgs("device_info", "what", "battery")
        }
        val tapMatcher = Pattern.compile(
            "(?:دوسلي علي|دوسلي على|دوس علي|دوس على|اضغطلي علي|اضغط علي|اضغط على|كليك علي|كليك على|اختار رقم|دوس|اضغط|اختار|tap |press )\\s*(.+)"
        ).matcher(numbered)
        if (tapMatcher.find()) {
            val target = cleanName(tapMatcher.group(1))
            if (target.isNotEmpty()) {
                return Result().apply {
                    tool = "tap_on"
                    try {
                        args.put("target", target)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build tap_on args", e)
                    }
                    needsConfirm = true
                    confirmQuestion = "هدوّس على «$target»، متاكد؟"
                }
            }
        }
        val typeMatcher = Pattern.compile("(?:اكتبلي|اكتبيلي|اكتبولي|اكتب|طيبع|type )\\s*(.+)")
            .matcher(numbered)
        if (typeMatcher.find()) {
            val rawMatcher = Pattern.compile("(?:اكتبلي|اكتب|type)\\s+(.+)", Pattern.CASE_INSENSITIVE)
                .matcher(str)
            val text = (if (rawMatcher.find()) rawMatcher.group(1) else typeMatcher.group(1)).trim()
            if (text.isNotEmpty()) {
                return Result().apply {
                    tool = "type_text"
                    try {
                        args.put("text", text)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build type_text args", e)
                    }
                }
            }
        }
        // --- Defect 26 (Phase 3): REAL search — a web-search intent launch,
        // never typing into an open field (that was the 4.21.7 fake: "ابحث عن X"
        // just typed X into whatever text field was open). "ابحث في يوتيوب عن X"
        // launches a YouTube search instead. The query is taken from the RAW
        // utterance so the search sees exactly what the user said.
        val searchMatcher = Pattern.compile(
            "(?:ابحث في يوتيوب عن|ابحث في اليوتيوب عن|دور في يوتيوب على|" +
                "دور في اليوتيوب على|ابحث عن|ابحث في|دور على|دور علي|" +
                "ابحث|دور|ابحثلي عن|دورلي على|search for |search )\\s*(.+)"
        ).matcher(numbered)
        if (searchMatcher.find()) {
            val rawMatcher = Pattern.compile(
                "(?:ابحث في يوتيوب عن|ابحث في اليوتيوب عن|دور في يوتيوب على|" +
                    "دور في اليوتيوب على|ابحث عن|ابحث في|دوّر على|دور على|" +
                    "دوّر علي|دور علي|ابحث|دوّر|دور|ابحثلي عن|دورلي على|" +
                    "search for|search)\\s+(.+)",
                Pattern.CASE_INSENSITIVE
            ).matcher(str)
            val rawText = (if (rawMatcher.find()) rawMatcher.group(1) else searchMatcher.group(1)).trim()
            val youtube = numbered.contains("يوتيوب") || numbered.contains("يوتوب") ||
                numbered.contains("youtube")
            val query = rawText.split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .filter { token ->
                    val n = norm(token)
                    n != "يوتيوب" && n != "يوتوب" && n != "youtube"
                }
                .dropWhile { norm(it) == "في" || norm(it) == "على" || norm(it) == "علي" || norm(it) == "عن" }
                .joinToString(" ").trim()
            if (query.isNotEmpty()) {
                return Result().apply {
                    tool = "web_search"
                    try {
                        args.put("query", query)
                        args.put("youtube", youtube)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build web_search args", e)
                    }
                }
            }
        }
        if (((hasFuzzy(numbered, "اقرا") || numbered.contains("اقري")) && hasFuzzy(numbered, "الشاشه")) ||
            numbered.contains("اقرالي الشاشه") || numbered.contains("اقرال الشاشه") ||
            numbered.contains("اقرا يلي قدامك") || numbered.contains("اقرا اللي قدامك") ||
            numbered.contains("ايه اللي علي الشاشه") || numbered.contains("ايه المكتوب") ||
            numbered.contains("شوف الشاشه") || numbered.contains("اقرا الصفحه") ||
            numbered.contains("read the screen") || numbered.contains("read screen") ||
            numbered.contains("read my screen")
        ) {
            return Result().apply { tool = "read_screen" }
        }
        if (hasFuzzy(numbered, "اعدادات") || numbered.contains("الضبط") ||
            numbered.contains("settings")
        ) {
            val panel = when {
                numbered.contains("واي فاي") || numbered.contains("وي فاي") ||
                    numbered.contains("وايفاي") || numbered.contains("wifi") ||
                    numbered.contains("wi-fi") -> "wifi"
                numbered.contains("بلوتوث") || numbered.contains("بلوتوف") ||
                    numbered.contains("بلوتوس") || numbered.contains("bluetooth") -> "bluetooth"
                else -> "main"
            }
            return Result().apply {
                tool = "open_settings"
                try {
                    args.put("panel", panel)
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build open_settings args", e)
                }
            }
        }
        if ((numbered.contains("واي فاي") || numbered.contains("وي فاي") ||
                numbered.contains("وايفاي") || numbered.contains(" wifi ")) &&
            (numbered.contains("شغل") || numbered.contains("افتح") ||
                numbered.contains("قفل") || numbered.contains("طفي") ||
                numbered.contains("turn") || numbered.contains("on ") ||
                numbered.contains("off "))
        ) {
            return Result().apply {
                tool = "open_settings"
                try {
                    args.put("panel", "wifi")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build open_settings args", e)
                }
            }
        }
        if ((numbered.contains("بلوتوث") || numbered.contains("بلوتوف") ||
                numbered.contains("بلوتوس") || numbered.contains("bluetooth")) &&
            (numbered.contains("شغل") || numbered.contains("افتح") ||
                numbered.contains("قفل") || numbered.contains("طفي") ||
                numbered.contains("turn") || numbered.contains("on ") ||
                numbered.contains("off "))
        ) {
            return Result().apply {
                tool = "open_settings"
                try {
                    args.put("panel", "bluetooth")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build open_settings args", e)
                }
            }
        }
        if (numbered.contains("علي الصوت") || numbered.contains("علّي الصوت") ||
            numbered.contains("زود الصوت") || numbered.contains("اعلي الصوت") ||
            numbered.contains("كبر الصوت") || numbered.contains("ارفع الصوت") ||
            numbered.contains("علي صوت") || numbered.contains("زود الصوت شويه") ||
            numbered.contains("volume up") || numbered.contains("raise the volume")
        ) {
            // Defect 25: volume up executes immediately, no confirmation.
            return Result().apply {
                tool = "volume"
                needsConfirm = false
                confirmQuestion = "هغيّر الصوت، موافق؟"
                try {
                    args.put("direction", "up")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build volume args", e)
                }
            }
        }
        if (numbered.contains("وطي الصوت") || numbered.contains("قلل الصوت") ||
            numbered.contains("خفض الصوت") || numbered.contains("وطي صوت") ||
            numbered.contains("صغر الصوت") || numbered.contains("نزل الصوت") ||
            numbered.contains("انزل الصوت") || numbered.contains("خفف الصوت") ||
            numbered.contains("volume down") || numbered.contains("lower the volume")
        ) {
            // Defect 25: volume down executes immediately, no confirmation.
            return Result().apply {
                tool = "volume"
                needsConfirm = false
                confirmQuestion = "هغيّر الصوت، موافق؟"
                try {
                    args.put("direction", "down")
                } catch (e: Exception) {
                    JarvisLog.w(TAG, "could not build volume args", e)
                }
            }
        }
        val openMatcher = Pattern.compile(
            "(?:افتح|افتحي|افتحلي|ابدأ|ابدا|شغل|شغلي|شغليلي|شغلت|فتحت|هفتح|هشغل|تفتح|تشغل|تشغللي|هات|هاتلي|جيب|جيبي|وديني علي|وديني ل|خدني علي|خدني ل|نقلني علي|نقلني ل|open|launch|start)\\s+(.+)"
        ).matcher(numbered)
        if (openMatcher.find()) {
            val name = cleanName(openMatcher.group(1))
            if (name.isNotEmpty()) {
                // Defect 25: opening an app executes immediately, no confirmation.
                return Result().apply {
                    tool = "open_app"
                    needsConfirm = false
                    confirmQuestion = "هفتح تطبيق «$name»، موافق؟"
                    try {
                        args.put("app_name", name)
                    } catch (e: Exception) {
                        JarvisLog.w(TAG, "could not build open_app args", e)
                    }
                }
            }
        }
        return null
    }

    /** Defect 25: everyday tools execute immediately — no confirmation is set here. */
    private fun simple(tool: String, key: String, value: String): Result {
        return Result().apply {
            this.tool = tool
            try {
                args.put(key, value)
            } catch (e: Exception) {
                JarvisLog.w(TAG, "could not build $tool args", e)
            }
        }
    }

    private fun simpleNoArgs(tool: String, key: String, value: String): Result =
        simple(tool, key, value)

    fun isRouterTool(tool: String?): Boolean = when (tool) {
        "open_app", "set_alarm", "set_timer", "call_contact", "read_screen",
        "open_settings", "volume", "torch", "media", "screenshot", "nav",
        "scroll2", "volume2", "device_info", "tap_on", "type_text",
        // Defect 26 (Phase 3): the three new tools.
        "set_reminder", "list_reminders", "cancel_reminders", "web_search",
        "send_message" -> true
        else -> false
    }

    fun looksLikeCommand(str: String?): Boolean {
        if (str == null) return false
        if (match(str) != null) return true
        val padded = " " + norm(str) + " "
        return ACCESS_KWS.any { padded.contains(it) }
    }

    fun looksLikeTyping(str: String?): Boolean {
        if (str == null) return false
        val padded = " " + norm(str) + " "
        return padded.contains("اكتب") || padded.contains("كتابه") ||
            padded.contains("طباعه") || padded.contains("type")
    }

    fun looksLikeCall(str: String?): Boolean {
        if (str == null) return false
        val padded = " " + norm(str) + " "
        return padded.contains("اتصل") || padded.contains("كلم") ||
            padded.contains("مكالمه") || padded.contains("call")
    }

    fun isYes(str: String?): Boolean {
        if (str == null || isNo(str)) return false
        return norm(str).trim().replace("[.!؟?،,]".toRegex(), "").trim()
            .matches(
                "ايوه|ايوا|نعم|موافق|ماشي|تمام|اوكي|اكد|نفذ|صح|صح كده|اه|اه والله|اتفضل|اكيد|بالظبط|مظبوط|ضبط|يلا|هو ده|هو دا|yes|yeah|yep|sure|ok".toRegex()
            )
    }

    fun isStop(str: String?): Boolean {
        if (str == null) return false
        val normalized = norm(str)
        if (normalized.isEmpty()) return false
        val stopWords = setOf(
            "بس", "كفايه", "كفاية", "وقف", "استنى", "استني", "اهدى", "اهدي", "خلاص"
        )
        // True only when EVERY token is a stop word (matches the original).
        return normalized.split(" ").all { it in stopWords }
    }

    fun isNo(str: String?): Boolean {
        if (str == null) return false
        val padded = " " + norm(str) + " "
        val noWords = arrayOf(
            " لا ", " لأ ", " بلاش", " كنسل", " الغي", " الغاء", " مش عايز",
            " مش كده", " غلط", " مش هو", " no ", " cancel", " don't"
        )
        return noWords.any { padded.contains(it) }
    }
}
