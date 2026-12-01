package com.jarvisvoice.app.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for the router fixes (defects 25 and 26):
 * - the 12-word limit is gone — long commands route normally;
 * - only a LEADING negation rejects a command;
 * - confirmation is required only for sensitive actions.
 *
 * [CommandRouter.match] is pure (org.json only, no Android APIs), so these
 * run on the JVM.
 */
class RouterLimitsTest {

    @Test
    fun twentyWordCommand_routesNormally() {
        val command = "افتح الواتساب الآن بسرعة من فضلك يا جارفيس لو سمحت " +
            "حالا فورا دلوقتي بسرعة جدا جدا جدا جدا جدا جدا"
        assertEquals(20, command.trim().split(" ").size)
        val result = CommandRouter.match(command)
        assertNotNull("a 20-word command must route (old 12-word limit is gone)", result)
        assertEquals("open_app", result!!.tool)
    }

    @Test
    fun commandStartingWithBalash_isRejected() {
        assertNull(CommandRouter.match("بلاش افتح الواتساب"))
    }

    @Test
    fun commandStartingWithLa_isRejected() {
        assertNull(CommandRouter.match("لا تفتح الواتساب"))
    }

    @Test
    fun commandStartingWithMat_isRejected() {
        assertNull(CommandRouter.match("متفتحش الواتساب"))
    }

    @Test
    fun negationMidSentence_doesNotReject() {
        // Defect 26 heuristic: only a LEADING negation cancels the command.
        val result = CommandRouter.match("افتح الواتساب بلاش تتأخر")
        assertNotNull(result)
        assertEquals("open_app", result!!.tool)
    }

    @Test
    fun volumeUp_needsNoConfirmation() {
        val result = CommandRouter.match("علّي الصوت")
        assertNotNull(result)
        assertEquals("volume", result!!.tool)
        assertEquals("up", result.args.optString("direction"))
        assertFalse("volume is not sensitive — must execute immediately", result.needsConfirm)
    }

    @Test
    fun flashlight_needsNoConfirmation() {
        val result = CommandRouter.match("ولّع الكشاف")
        assertNotNull(result)
        assertEquals("torch", result!!.tool)
        assertFalse("flashlight is not sensitive — must execute immediately", result.needsConfirm)
    }

    @Test
    fun openApp_needsNoConfirmation() {
        val result = CommandRouter.match("افتح الواتساب")
        assertNotNull(result)
        assertEquals("open_app", result!!.tool)
        assertFalse("open-app is not sensitive — must execute immediately", result.needsConfirm)
    }

    @Test
    fun callContact_needsConfirmation() {
        val result = CommandRouter.match("اتصل بماما")
        assertNotNull(result)
        assertEquals("call_contact", result!!.tool)
        assertEquals("ماما", result.args.optString("name"))
        assertTrue("calling is sensitive — must ask first", result.needsConfirm)
    }

    @Test
    fun startsWithNegation_pureHelper() {
        assertTrue(CommandRouter.startsWithNegation(CommandRouter.norm("بلاش افتح")))
        assertTrue(CommandRouter.startsWithNegation(CommandRouter.norm("الغي المنبه")))
        assertTrue(CommandRouter.startsWithNegation(CommandRouter.norm("ما تفتح")))
        assertFalse(CommandRouter.startsWithNegation(CommandRouter.norm("افتح الواتساب بلاش")))
        // "ماما" starts with the letters ما but is NOT a negation.
        assertFalse(CommandRouter.startsWithNegation(CommandRouter.norm("اتصل بماما")))
    }

    @Test
    fun sttTrailingPeriod_greetingStillMatches() {
        // Phone-tested 2026-12-01: Moonshine appends "." to transcriptions
        // ("أهلاً."), and the greeting branch uses full-string matches — the
        // period made every greeting fall through to "مش فاهم".
        val result = CommandRouter.match("أهلاً.")
        assertNotNull(result)
        assertEquals("reply", result!!.tool)
    }

    @Test
    fun sttTrailingPeriod_flashlightStillMatches() {
        // Same bug family: "ولا كشف." is the STT's hearing of "ولّع الكشاف".
        // Two things had to hold: norm() must strip the trailing "." (it does
        // now) AND the router must match "كشف" itself — "كشف" is 3 letters,
        // so the fuzzy branch's 4-letter guard never matches it against "كشاف".
        val result = CommandRouter.match("ولا كشف.")
        assertNotNull(result)
        assertEquals("torch", result!!.tool)
    }

    @Test
    fun sttTrailingPeriod_kashfDoesNotFireOnAkshif() {
        // "كشف" is token-level exact: "اكشف لي الحقيقة" must NOT turn
        // the flashlight on.
        assertNull(CommandRouter.match("اكشف لي الحقيقة"))
    }

    @Test
    fun norm_stripsTrailingPeriod() {
        assertEquals("اهلا", CommandRouter.norm("أهلاً."))
        assertEquals("ولا كشف", CommandRouter.norm("ولا كشف."))
    }
}
