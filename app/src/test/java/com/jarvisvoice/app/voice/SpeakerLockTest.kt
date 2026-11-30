package com.jarvisvoice.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Pure JVM tests for the Phase 3 SpeakerLock rework (defect 13):
 * - the blanket open window is gone: only a ≤5 s same-turn session exists;
 * - short commands are verified (lower threshold), never rejected;
 * - per-action gating: sensitive vs non-sensitive classification + the
 *   decision table;
 * - the one-time legacy migration is idempotent;
 * - enrollment averaging / outlier detection (pure math reused by the UI).
 *
 * Only the pure policy core is tested here ([SpeakerLock.isSensitiveTool],
 * [SpeakerLock.thresholdFor], [SpeakerLock.scorePasses],
 * [SpeakerLock.minSamplesFor], [SpeakerLock.isWithinShortSession],
 * [SpeakerLock.decideGate], [SpeakerLock.migrationDecision],
 * [SpeakerLock.averageEnrollment], [SpeakerLock.outlierTake]). The
 * `Context`/ONNX shells ([SpeakerLock.gate], [SpeakerLock.verifySample],
 * [SpeakerLock.verifyForAction]) delegate to this core and need a device
 * or Robolectric — they are NOT claimed tested here.
 */
class SpeakerLockTest {

    // ---------------------------------------------------------- window rules

    @Test
    fun shortSession_isFiveSeconds() {
        assertEquals(5, SpeakerLock.SHORT_SESSION_SECONDS)
        assertEquals(5_000L, SpeakerLock.SHORT_SESSION_MS)
    }

    @Test
    fun sessionOpen_withinFiveSecondsSameTurn() {
        assertTrue(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 4_000L, sameTurn = true))
    }

    @Test
    fun sessionOpen_atExactlyFiveSeconds() {
        assertTrue(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 5_000L, sameTurn = true))
    }

    @Test
    fun sessionClosed_afterFiveSeconds_sameTurn() {
        // The old 20 s (up to 90 s) blanket pass is gone: 6 s is too late.
        assertFalse(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 6_000L, sameTurn = true))
        assertFalse(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 20_000L, sameTurn = true))
        assertFalse(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 90_000L, sameTurn = true))
    }

    @Test
    fun sessionClosed_differentTurnEvenImmediately() {
        assertFalse(SpeakerLock.isWithinShortSession(1_000L, 1_000L + 1_000L, sameTurn = false))
    }

    @Test
    fun sessionClosed_unknownTurn() {
        // A null/unknown turn never counts as "same turn" (fail closed).
        assertFalse(SpeakerLock.isWithinShortSession(1_000L, 1_000L, sameTurn = false))
    }

    @Test
    fun sessionClosed_verificationInFuture() {
        assertFalse(SpeakerLock.isWithinShortSession(5_000L, 1_000L, sameTurn = true))
    }

    // ------------------------------------------------- short-command acceptance

    @Test
    fun shortCommand_minimumIsPointFourSeconds() {
        // 0.4 s of speech is enough to attempt verification (was 1.2 s).
        assertEquals(6_400, SpeakerLock.MIN_SHORT_SAMPLES)
        assertEquals(6_400, SpeakerLock.minSamplesFor(sensitive = false))
    }

    @Test
    fun sensitiveAction_needsFullAudio() {
        assertEquals(19_200, SpeakerLock.MIN_VERIFY)
        assertEquals(19_200, SpeakerLock.minSamplesFor(sensitive = true))
    }

    @Test
    fun shortNonSensitive_thresholdIsLowered() {
        // "ولّع الكشاف" (~0.8 s): base 0.50 becomes 0.45, not 0.60.
        assertEquals(0.45f, SpeakerLock.thresholdFor(12_800, 0.50f, sensitive = false), 0.0001f)
        assertEquals(0.35f, SpeakerLock.thresholdFor(6_400, 0.40f, sensitive = false), 0.0001f)
    }

    @Test
    fun shortThreshold_neverBelowFloor() {
        assertEquals(0.30f, SpeakerLock.thresholdFor(6_400, 0.30f, sensitive = false), 0.0001f)
        assertEquals(0.30f, SpeakerLock.thresholdFor(6_400, 0.10f, sensitive = false), 0.0001f)
    }

    @Test
    fun longUtterance_keepsBaseThreshold() {
        assertEquals(0.50f, SpeakerLock.thresholdFor(32_000, 0.50f, sensitive = false), 0.0001f)
        assertEquals(0.50f, SpeakerLock.thresholdFor(80_000, 0.50f, sensitive = false), 0.0001f)
    }

    @Test
    fun sensitiveShortAudio_getsNoRelaxation() {
        assertEquals(0.50f, SpeakerLock.thresholdFor(12_800, 0.50f, sensitive = true), 0.0001f)
        assertEquals(0.50f, SpeakerLock.thresholdFor(6_400, 0.50f, sensitive = true), 0.0001f)
    }

    @Test
    fun shortCommandScore_belowBaseButAboveRelaxed_passes() {
        // Score 0.47 vs base 0.50: passes as a short non-sensitive command...
        assertTrue(SpeakerLock.scorePasses(0.47f, 12_800, 0.50f, sensitive = false))
        // ...but would fail as a sensitive action.
        assertFalse(SpeakerLock.scorePasses(0.47f, 12_800, 0.50f, sensitive = true))
        // And fails when even the relaxed bar is missed.
        assertFalse(SpeakerLock.scorePasses(0.40f, 12_800, 0.50f, sensitive = false))
    }

    // ------------------------------------------------ per-action gating decisions

    @Test
    fun sensitiveTools_classified() {
        for (tool in listOf(
            "call_contact", "send_message", "payment", "delete",
            "change_settings", "tap_on", "type_text",
        )) {
            assertTrue("$tool must be sensitive", SpeakerLock.isSensitiveTool(tool))
        }
    }

    @Test
    fun nonSensitiveTools_classified() {
        for (tool in listOf(
            "open_app", "find_app", "list_apps", "read_screen", "scroll",
            "global_action", "set_alarm", "set_timer", "torch", "volume",
            "volume2", "device_info", "media", "reply", "open_settings",
            "screenshot", "nav", "scroll2",
        )) {
            assertFalse("$tool must NOT be sensitive", SpeakerLock.isSensitiveTool(tool))
        }
    }

    @Test
    fun unknownTool_classifiedNonSensitive() {
        // Unknown tools execute nothing, so failing open there is safe.
        assertFalse(SpeakerLock.isSensitiveTool(null))
        assertFalse(SpeakerLock.isSensitiveTool(""))
        assertFalse(SpeakerLock.isSensitiveTool("definitely_not_a_tool"))
    }

    private fun decide(
        sensitive: Boolean,
        audioSamples: Int,
        score: Float?,
        verifiedAtMs: Long = 0L,
        nowMs: Long = 10_000L,
        sameTurn: Boolean = false,
        enabled: Boolean = true,
    ): SpeakerLock.GateDecision = SpeakerLock.decideGate(
        enabled = enabled,
        sensitive = sensitive,
        audioSamples = audioSamples,
        score = score,
        baseThreshold = 0.50f,
        verifiedAtMs = verifiedAtMs,
        nowMs = nowMs,
        sameTurn = sameTurn,
    )

    @Test
    fun disabledLock_alwaysAllows() {
        val decision = decide(sensitive = true, audioSamples = 0, score = null, enabled = false)
        assertTrue(decision is SpeakerLock.GateDecision.Allow)
    }

    @Test
    fun verifiedScore_allowsBothKinds() {
        assertTrue(decide(sensitive = false, audioSamples = 12_800, score = 0.60f) is SpeakerLock.GateDecision.Allow)
        assertTrue(decide(sensitive = true, audioSamples = 32_000, score = 0.60f) is SpeakerLock.GateDecision.Allow)
    }

    @Test
    fun wrongSpeaker_deniesAndNamesScore() {
        val decision = decide(sensitive = false, audioSamples = 32_000, score = 0.20f)
        assertTrue(decision is SpeakerLock.GateDecision.Deny)
        val message = (decision as SpeakerLock.GateDecision.Deny).message
        assertTrue("denial must name the score, got: $message", message.contains("0.20"))
        assertTrue("denial must say it is not the user's voice", message.contains("مش صوتك"))
    }

    @Test
    fun sensitiveAction_neverUsesShortSession() {
        // Even a fresh same-turn verification does NOT authorise a sensitive
        // action without its own audio — this is the core of the rework.
        val decision = decide(
            sensitive = true, audioSamples = 0, score = null,
            verifiedAtMs = 9_000L, nowMs = 10_000L, sameTurn = true,
        )
        assertTrue(decision is SpeakerLock.GateDecision.NeedVerification)
    }

    @Test
    fun sensitiveAction_withTooLittleAudio_needsFreshVerification() {
        // 0.8 s of audio is below the 1.2 s sensitive minimum: no score is
        // even attempted — ask for the full command, do not guess.
        val decision = decide(sensitive = true, audioSamples = 12_800, score = null)
        assertTrue(decision is SpeakerLock.GateDecision.NeedVerification)
        val message = (decision as SpeakerLock.GateDecision.NeedVerification).message
        assertTrue("must ask for the full command, got: $message", message.contains("قول الأمر كامل"))
    }

    @Test
    fun nonSensitiveAction_usesShortSessionWhenAudioTooShort() {
        val decision = decide(
            sensitive = false, audioSamples = 3_200, score = null,
            verifiedAtMs = 9_000L, nowMs = 10_000L, sameTurn = true,
        )
        assertTrue(decision is SpeakerLock.GateDecision.Allow)
    }

    @Test
    fun nonSensitiveAction_staleSession_needsVerification() {
        val decision = decide(
            sensitive = false, audioSamples = 0, score = null,
            verifiedAtMs = 1_000L, nowMs = 10_000L, sameTurn = true,
        )
        assertTrue(decision is SpeakerLock.GateDecision.NeedVerification)
        val message = (decision as SpeakerLock.GateDecision.NeedVerification).message
        // The old "قول أمر أطول" rejection must never appear.
        assertFalse("must never say 'قول أمر أطول'", message.contains("قول أمر أطول"))
    }

    @Test
    fun nonSensitiveAction_noSessionNoAudio_needsVerification() {
        val decision = decide(sensitive = false, audioSamples = 0, score = null)
        assertTrue(decision is SpeakerLock.GateDecision.NeedVerification)
    }

    // ------------------------------------------------- migration idempotency

    @Test
    fun migration_noEncryptedFileButLegacyPresent_migrates() {
        assertEquals(
            SpeakerLock.VoiceprintMigration.MIGRATE,
            SpeakerLock.migrationDecision(encryptedReadable = false, filePresent = true),
        )
    }

    @Test
    fun migration_noFileAtAll_nothingToDo() {
        assertEquals(
            SpeakerLock.VoiceprintMigration.NONE_NEEDED,
            SpeakerLock.migrationDecision(encryptedReadable = false, filePresent = false),
        )
    }

    @Test
    fun migration_encryptedAlreadyReadable_neverRunsAgain() {
        // After a successful migration the encrypted read succeeds, so the
        // legacy path is never retried — the migration runs exactly once.
        assertEquals(
            SpeakerLock.VoiceprintMigration.ALREADY_ENCRYPTED,
            SpeakerLock.migrationDecision(encryptedReadable = true, filePresent = true),
        )
        assertEquals(
            SpeakerLock.VoiceprintMigration.ALREADY_ENCRYPTED,
            SpeakerLock.migrationDecision(encryptedReadable = true, filePresent = false),
        )
    }

    // ------------------------------------------------------- enrollment math

    @Test
    fun averageEnrollment_ofIdenticalTakes_isNormalizedSameDirection() {
        val take = floatArrayOf(0.6f, 0.8f, 0.0f)
        val avg = SpeakerLock.averageEnrollment(listOf(take, take, take))
        assertEquals(3, avg.size)
        assertTrue(abs(avg[0] - 0.6f) < 0.001f)
        assertTrue(abs(avg[1] - 0.8f) < 0.001f)
        var norm = 0.0
        for (v in avg) norm += v * v
        assertTrue("average must be unit-normalised", abs(norm - 1.0) < 0.001)
    }

    @Test
    fun outlierTake_detectsOddOneOut() {
        val good = floatArrayOf(1.0f, 0.0f, 0.0f)
        val bad = floatArrayOf(0.0f, 1.0f, 0.0f)
        val takes = listOf(good, good, good, good, good, good, bad)
        assertEquals(6, SpeakerLock.outlierTake(takes))
    }

    @Test
    fun outlierTake_allAgree_returnsMinusOne() {
        val good = floatArrayOf(1.0f, 0.0f, 0.0f)
        assertEquals(-1, SpeakerLock.outlierTake(listOf(good, good, good)))
    }

    @Test
    fun outlierTake_singleTake_returnsMinusOne() {
        assertEquals(-1, SpeakerLock.outlierTake(listOf(floatArrayOf(1.0f, 0.0f))))
    }
}
