package com.jarvisvoice.app.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Pure JVM tests for the offline router expansion — defect 26, part 2
 * (Phase 3): real reminders, real web search, message sending.
 *
 * Everything tested here is pure Kotlin (no Android APIs):
 * [ReminderParser], [ReminderCodec], [MessageParser] and the router
 * decision itself ([CommandRouter.match]). The Android halves
 * (AlarmManager scheduling, notification/TTS delivery, intent launching,
 * contact lookup) are verified by review only — no Android SDK here —
 * and still need device testing (see the report).
 */
class RouterExpansionTest {

    // ------------------------------------------------------------ helpers

    /** Normalises + converts number words, exactly as CommandRouter.match does. */
    private fun normed(raw: String): String =
        CommandRouter.numberWords(" ${CommandRouter.norm(raw)} ")

    /** A fixed "now": 2026-11-30 13:00 local time. */
    private fun fixedNow(): Long = calendarAt(2026, Calendar.NOVEMBER, 30, 13, 0)

    private fun calendarAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(year, month, day, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun minutesAfter(now: Long, minutes: Long) = now + minutes * 60_000L

    // ------------------------------------------------- reminder: durations

    @Test
    fun reminderDuration_minutesAndText() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(
            normed("فكرني بعد 10 دقايق اشرب دوا"), now
        )
        assertNotNull(parsed)
        assertEquals(minutesAfter(now, 10), parsed!!.triggerAtMillis)
        assertEquals("اشرب دوا", parsed.text)
    }

    @Test
    fun reminderDuration_numberWordsConverted() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني بعد عشر دقايق"), now)
        assertNotNull(parsed)
        assertEquals(minutesAfter(now, 10), parsed!!.triggerAtMillis)
        assertEquals("تذكير", parsed.text)
    }

    @Test
    fun reminderDuration_halfHour() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 30),
            ReminderParser.parse(normed("فكرني بعد نص ساعة"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_quarterHour() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 15),
            ReminderParser.parse(normed("فكرني بعد ربع ساعة"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_hourAndHalf() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 90),
            ReminderParser.parse(normed("فكرني بعد ساعة ونص"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_twoHours() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 120),
            ReminderParser.parse(normed("فكرني بعد ساعتين"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_numericHours() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 120),
            ReminderParser.parse(normed("فكرني بعد 2 ساعة"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_secondsClampedToOneMinute() {
        val now = fixedNow()
        assertEquals(
            minutesAfter(now, 1),
            ReminderParser.parse(normed("فكرني بعد 30 ثانية"), now)!!.triggerAtMillis
        )
    }

    @Test
    fun reminderDuration_noTextDefaultsToGeneric() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني بعد 10 دقايق"), now)
        assertNotNull(parsed)
        assertEquals("تذكير", parsed!!.text)
    }

    @Test
    fun reminderDuration_connectorWordStrippedFromText() {
        val parsed = ReminderParser.parse(
            normed("فكرني بعد 10 دقايق اني اشرب دوا"), fixedNow()
        )
        assertNotNull(parsed)
        assertEquals("اشرب دوا", parsed!!.text)
    }

    @Test
    fun reminderDuration_noTimeReturnsNull() {
        assertNull(ReminderParser.parse(normed("فكرني بعد شوية"), fixedNow()))
    }

    // ------------------------------------------------- reminder: clock times

    @Test
    fun reminderClock_noMarkerAfternoonFallback() {
        // Said at 13:00, "الساعة 5" means 17:00 today — not 05:00 tomorrow.
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5 اشرب دوا"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.NOVEMBER, 30, 17, 0), parsed!!.triggerAtMillis)
        assertEquals("اشرب دوا", parsed.text)
    }

    @Test
    fun reminderClock_morningMarkerRollsToNextDay() {
        // Said at 13:00, "الساعة 5 الصبح" is already gone today.
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5 الصبح"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.DECEMBER, 1, 5, 0), parsed!!.triggerAtMillis)
    }

    @Test
    fun reminderClock_eveningMarkerSameDay() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5 مساء اشرب دوا"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.NOVEMBER, 30, 17, 0), parsed!!.triggerAtMillis)
    }

    @Test
    fun reminderClock_halfHourSuffix() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5 ونص"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.NOVEMBER, 30, 17, 30), parsed!!.triggerAtMillis)
    }

    @Test
    fun reminderClock_colonMinutes() {
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5:30 اشرب دوا"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.NOVEMBER, 30, 17, 30), parsed!!.triggerAtMillis)
    }

    @Test
    fun reminderClock_quarterTo() {
        // "5 إلا ربع" at 13:00 → 16:45 today.
        val now = fixedNow()
        val parsed = ReminderParser.parse(normed("فكرني الساعة 5 الا ربع"), now)
        assertNotNull(parsed)
        assertEquals(calendarAt(2026, Calendar.NOVEMBER, 30, 16, 45), parsed!!.triggerAtMillis)
    }

    @Test
    fun reminderClock_contradictoryMarkersRefused() {
        assertNull(
            ReminderParser.parse(normed("فكرني الساعة 5 الصبح مساء"), fixedNow())
        )
    }

    @Test
    fun computeClockTrigger_futureTodayAndPastTomorrow() {
        val now = fixedNow() // 13:00
        assertEquals(
            calendarAt(2026, Calendar.NOVEMBER, 30, 15, 0),
            ReminderParser.computeClockTrigger(15, 0, now)
        )
        assertEquals(
            calendarAt(2026, Calendar.DECEMBER, 1, 12, 0),
            ReminderParser.computeClockTrigger(12, 0, now)
        )
    }

    // ------------------------------------------------- reminder: list/cancel

    @Test
    fun listIntent_recognised() {
        assertTrue(ReminderParser.isListIntent(normed("ايه التذكيرات اللي عليا")))
        assertTrue(ReminderParser.isListIntent(normed("وريني التذكيرات")))
        assertTrue(ReminderParser.isListIntent(normed("عندي تذكيرات ايه")))
        assertFalse(ReminderParser.isListIntent(normed("افتح الواتساب")))
        assertFalse(ReminderParser.isListIntent(normed("الغي التذكير")))
    }

    @Test
    fun cancel_singleReminder() {
        val cancel = ReminderParser.parseCancel(normed("الغي التذكير"))
        assertNotNull(cancel)
        assertFalse(cancel!!.all)
        assertNull(cancel.textFilter)
    }

    @Test
    fun cancel_allReminders() {
        val cancel = ReminderParser.parseCancel(normed("الغي كل التذكيرات"))
        assertNotNull(cancel)
        assertTrue(cancel!!.all)
        val plural = ReminderParser.parseCancel(normed("امسح التذكيرات"))
        assertNotNull(plural)
        assertTrue(plural!!.all)
    }

    @Test
    fun cancel_specificReminderByText() {
        val cancel = ReminderParser.parseCancel(normed("الغي تذكير الدوا"))
        assertNotNull(cancel)
        assertFalse(cancel!!.all)
        assertEquals("الدوا", cancel.textFilter)
    }

    @Test
    fun cancel_nonReminderReturnsNull() {
        assertNull(ReminderParser.parseCancel(normed("الغي المنبه")))
        assertNull(ReminderParser.parseCancel(normed("افتح الواتساب")))
    }

    // ------------------------------------------------- reminder: storage codec

    @Test
    fun reminderCodec_roundTripPreservesArabicAndSpecialChars() {
        val reminders = listOf(
            Reminder("id-1", 1_764_547_200_000L, "اشرب دوا | بعد الأكل"),
            Reminder("id-2", 1_764_547_260_000L, "كلم ماما\nومتنساش")
        )
        val decoded = ReminderCodec.decode(ReminderCodec.encode(reminders))
        assertEquals(reminders, decoded)
    }

    @Test
    fun reminderCodec_corruptLinesSkipped() {
        val raw = "bad-line-without-tabs\n" +
            ReminderCodec.encode(listOf(Reminder("ok", 1000L, "سليم"))) +
            "\nnope\tbad-number\txxx"
        assertEquals(listOf(Reminder("ok", 1000L, "سليم")), ReminderCodec.decode(raw))
        assertEquals(emptyList<Reminder>(), ReminderCodec.decode(null))
        assertEquals(emptyList<Reminder>(), ReminderCodec.decode(""))
    }

    // ------------------------------------------------- router: reminders

    @Test
    fun router_reminderIsNotATimer() {
        // The 4.21.7 bug: "فكرني بعد 10 دقايق" became a set_timer.
        val result = CommandRouter.match("فكرني بعد 10 دقايق اشرب دوا")
        assertNotNull(result)
        assertEquals("set_reminder", result!!.tool)
        assertEquals("اشرب دوا", result.args.optString("text"))
        assertTrue(result.args.optLong("trigger_at", 0) > System.currentTimeMillis())
        assertFalse("reminders are not sensitive — no confirmation", result.needsConfirm)
    }

    @Test
    fun router_reminderClockTime() {
        val result = CommandRouter.match("فكرني الساعة 5 اشرب دوا")
        assertNotNull(result)
        assertEquals("set_reminder", result!!.tool)
        assertEquals("اشرب دوا", result.args.optString("text"))
    }

    @Test
    fun router_cancelReminderRoutesDespiteNegation() {
        // Old behaviour: leading "الغي" rejected the whole command (null).
        val result = CommandRouter.match("الغي التذكير")
        assertNotNull(result)
        assertEquals("cancel_reminders", result!!.tool)
        assertFalse(result.args.optBoolean("all", false))
    }

    @Test
    fun router_cancelAllReminders() {
        val result = CommandRouter.match("الغي كل التذكيرات")
        assertNotNull(result)
        assertEquals("cancel_reminders", result!!.tool)
        assertTrue(result.args.optBoolean("all", false))
    }

    @Test
    fun router_listReminders() {
        val result = CommandRouter.match("ايه التذكيرات اللي عليا")
        assertNotNull(result)
        assertEquals("list_reminders", result!!.tool)
        assertFalse(result.needsConfirm)
    }

    @Test
    fun router_timerStillWorks() {
        val result = CommandRouter.match("ظبط تايمر 5 دقايق")
        assertNotNull(result)
        assertEquals("set_timer", result!!.tool)
        assertEquals(5, result.args.optInt("minutes", -1))
    }

    // ------------------------------------------------- router: real search

    @Test
    fun router_webSearchPlain() {
        // Old behaviour: this became type_text (typing into an open field).
        val result = CommandRouter.match("ابحث عن طريقه عمل الكشري")
        assertNotNull(result)
        assertEquals("web_search", result!!.tool)
        assertEquals("طريقه عمل الكشري", result.args.optString("query"))
        assertFalse(result.args.optBoolean("youtube", true))
        assertFalse("search is not sensitive — no confirmation", result.needsConfirm)
    }

    @Test
    fun router_webSearchYoutube() {
        val result = CommandRouter.match("ابحث في يوتيوب عن اغاني ام كلثوم")
        assertNotNull(result)
        assertEquals("web_search", result!!.tool)
        assertTrue(result.args.optBoolean("youtube", false))
        assertEquals("اغاني ام كلثوم", result.args.optString("query"))
    }

    @Test
    fun router_webSearchDawwarAla() {
        val result = CommandRouter.match("دور على اقرب مطعم")
        assertNotNull(result)
        assertEquals("web_search", result!!.tool)
        assertEquals("اقرب مطعم", result.args.optString("query"))
        assertFalse(result.args.optBoolean("youtube", true))
    }

    // ------------------------------------------------- message parsing

    @Test
    fun messageParser_smsWithMarker() {
        val parsed = MessageParser.parse(normed("ابعت رسالة لماما قولها هتأخر شوية"))
        assertNotNull(parsed)
        assertEquals("ماما", parsed!!.recipient)
        assertEquals("هتاخر شويه", parsed.text)
        assertEquals(MessageChannel.SMS, parsed.channel)
        assertEquals("قولها", parsed.marker)
    }

    @Test
    fun messageParser_whatsApp() {
        val parsed = MessageParser.parse(normed("ابعت واتساب لأحمد انا جاي"))
        assertNotNull(parsed)
        assertEquals("احمد", parsed!!.recipient)
        assertEquals("انا جاي", parsed.text)
        assertEquals(MessageChannel.WHATSAPP, parsed.channel)
    }

    @Test
    fun messageParser_twoWordName() {
        val parsed = MessageParser.parse(normed("ابعت رسالة لأحمد علي انا جاي"))
        assertNotNull(parsed)
        assertEquals("احمد علي", parsed!!.recipient)
        assertEquals("انا جاي", parsed.text)
    }

    @Test
    fun messageParser_messageAfterNameWord() {
        val parsed = MessageParser.parse(normed("ابعت لماما رسالة هتأخر"))
        assertNotNull(parsed)
        assertEquals("ماما", parsed!!.recipient)
        assertEquals("هتاخر", parsed.text)
    }

    @Test
    fun messageParser_noTextReturnsNull() {
        assertNull(MessageParser.parse(normed("ابعت رسالة لماما")))
        assertNull(MessageParser.parse(normed("افتح الواتساب")))
        assertNull(MessageParser.parse(normed("ابعت رسالة")))
    }

    @Test
    fun messageParser_rawTextPreserved() {
        val parsed = MessageParser.parse(normed("ابعت رسالة لماما قولها هتأخر شوية!"))
        assertNotNull(parsed)
        assertEquals(
            "هتأخر شوية!",
            MessageParser.extractRawMessage("ابعت رسالة لماما قولها هتأخر شوية!", parsed!!)
        )
    }

    @Test
    fun messageParser_waMePhoneNormalization() {
        assertEquals("201206388284", MessageParser.normalizePhoneForWaMe("01206388284"))
        assertEquals("201206388284", MessageParser.normalizePhoneForWaMe("+201206388284"))
        assertEquals("201206388284", MessageParser.normalizePhoneForWaMe("00201206388284"))
        assertEquals("201206388284", MessageParser.normalizePhoneForWaMe("20 120 638 8284"))
    }

    // ------------------------------------------------- router: sending

    @Test
    fun router_sendMessageNeedsConfirmation() {
        val result = CommandRouter.match("ابعت رسالة لماما قولها هتأخر شوية")
        assertNotNull(result)
        assertEquals("send_message", result!!.tool)
        assertEquals("ماما", result.args.optString("name"))
        assertEquals("sms", result.args.optString("channel"))
        assertTrue("sending is sensitive — must ask first", result.needsConfirm)
        assertTrue(result.confirmQuestion!!.contains("ماما"))
    }

    @Test
    fun router_sendWhatsAppNeedsConfirmation() {
        val result = CommandRouter.match("ابعت واتساب لأحمد انا جاي")
        assertNotNull(result)
        assertEquals("send_message", result!!.tool)
        assertEquals("احمد", result.args.optString("name"))
        assertEquals("whatsapp", result.args.optString("channel"))
        assertTrue(result.needsConfirm)
        assertTrue(result.confirmQuestion!!.contains("واتساب"))
    }

    @Test
    fun router_sendWithoutTextDoesNotRoute() {
        assertNull(CommandRouter.match("ابعت رسالة لماما"))
    }

    @Test
    fun sensitivityClassification_newTools() {
        assertTrue(CommandRouter.isSensitiveTool("send_message"))
        assertFalse(CommandRouter.isSensitiveTool("set_reminder"))
        assertFalse(CommandRouter.isSensitiveTool("list_reminders"))
        assertFalse(CommandRouter.isSensitiveTool("cancel_reminders"))
        assertFalse(CommandRouter.isSensitiveTool("web_search"))
    }

    @Test
    fun routerTools_includeNewTools() {
        assertTrue(CommandRouter.isRouterTool("set_reminder"))
        assertTrue(CommandRouter.isRouterTool("list_reminders"))
        assertTrue(CommandRouter.isRouterTool("cancel_reminders"))
        assertTrue(CommandRouter.isRouterTool("web_search"))
        assertTrue(CommandRouter.isRouterTool("send_message"))
    }
}
