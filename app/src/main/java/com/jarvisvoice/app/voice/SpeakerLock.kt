package com.jarvisvoice.app.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import com.jarvisvoice.app.device.SpeakerDsp
import com.jarvisvoice.app.util.JarvisLog
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Experimental text-independent speaker check: each command must sound like
 * the enrolled voice. Port of `SpeakerLock.java`.
 *
 * # Verification policy (Phase 3 rework of defect 13)
 *
 * The 4.21.7 / Phase 2 design had a blanket open window: after ONE verified
 * command, [unlockedUntil] (default 20 s, up to 90 s via the `spkWin`
 * preference) let ANY voice through with no check at all. That window is
 * GONE. The new rules are:
 *
 * 1. **No blanket pass.** There is no `unlockedUntil` and no `spkWin`
 *    preference any more (a stale `spkWin` value in prefs is simply ignored).
 *    After a verified utterance, only a SHORT session of at most
 *    [SHORT_SESSION_SECONDS] seconds exists, and it is valid ONLY for
 *    non-sensitive actions AND only within the same continuous turn
 *    (see [isWithinShortSession]). It never authorises a sensitive action.
 * 2. **Per-sensitive-action verification.** Every sensitive action — call,
 *    send message, delete, change settings, pay, arbitrary UI tap, typing
 *    into a field (see [isSensitiveTool]) — is re-scored from the
 *    just-recorded audio before it executes, on BOTH paths: the offline
 *    gate ([gate]) and the Live tool hook ([verifyForAction] via
 *    [SpeakerGate]). A sensitive action with too little audio is refused
 *    with a request to repeat the full command; it never falls back to the
 *    short session.
 * 3. **Short commands are verified, never rejected.** "ولّع الكشاف" and
 *    similar short commands (down to [MIN_SHORT_SAMPLES], 0.4 s of speech)
 *    are scored from whatever audio exists, with a LOWER threshold
 *    ([SHORT_RELAX]) instead of the old +0.10 penalty. The old
 *    "قول أمر أطول" rejection is deleted: no command is ever refused for
 *    being short — at most, a *sensitive* action asks for the full command
 *    to be repeated so it can be verified.
 * 4. **Fail closed.** A verification error, missing audio, or a failed
 *    score denies the action (and clears the short session on a wrong
 *    speaker). Unknown tool names classify as non-sensitive ONLY because an
 *    unknown tool executes nothing ([DeviceActions] answers
 *    "أداة غير معروفة").
 *
 * # What is kept from Phase 2
 *
 * - **Encrypted voiceprint.** `speaker-enroll-v2.bin` is stored with
 *   [EncryptedFile] (AES256_GCM_HKDF_4KB, key in the AndroidKeyStore via
 *   [MasterKey]); it is never plaintext on disk. The one-time legacy
 *   migration from the 4.21.7 plaintext file is kept, but its decision is
 *   now explicit and idempotent ([migrationDecision]): once the encrypted
 *   file reads, the legacy path never runs again.
 * - **Enrollment flow** (7 takes x 5 s, outlier-take redo, averaged
 *   embedding) — the averaging/outlier logic is now pure
 *   ([averageEnrollment], [outlierTake]) and the UI is Compose
 *   ([SpeakerLockUi.kt]).
 * - The feature stays off by default (`spkLock` = false): the user must
 *   enrol their voice and enable it.
 *
 * # Testability
 *
 * The decision core is pure (no `Context`, no ONNX) so it is unit-tested on
 * the JVM: [isSensitiveTool], [thresholdFor], [scorePasses],
 * [minSamplesFor], [isWithinShortSession], [decideGate],
 * [migrationDecision], [averageEnrollment], [outlierTake]. The
 * `Context`-dependent methods ([gate], [verifySample], [verifyForAction],
 * [gateLiveEntry]) are thin shells over that core.
 */
object SpeakerLock {

    private const val TAG = "SpeakerLock"

    val THRESHOLDS = floatArrayOf(0.40f, 0.50f, 0.60f)
    val THRESHOLD_LABELS = arrayOf("متساهل (0.40)", "متوسط (0.50)", "صارم (0.60)")

    /**
     * Maximum length of the short post-verification session, in seconds.
     * Non-sensitive actions only, same continuous turn only. This REPLACES
     * the old 20–90 s blanket window — it is a deliberate, tiny allowance
     * for follow-ups whose own audio is too short to score, not a pass.
     */
    const val SHORT_SESSION_SECONDS = 5
    const val SHORT_SESSION_MS = SHORT_SESSION_SECONDS * 1000L

    /** Minimum speech (samples @ 16 kHz) for a verification attempt: 1.2 s. */
    const val MIN_VERIFY = 19200

    /**
     * Minimum speech for a SHORT-command verification attempt: 0.4 s.
     * Non-sensitive commands are scored from any audio at/above this length
     * instead of being rejected for being short.
     */
    const val MIN_SHORT_SAMPLES = 6400

    /** Audio at/above this length counts as a "long" utterance (2 s). */
    const val LONG_ENOUGH = 32000

    /**
     * Short non-sensitive utterances are scored against a LOWER threshold
     * (base − [SHORT_RELAX]) because a short embedding is noisier than a
     * long one. This replaces the old +0.10 penalty, which punished exactly
     * the short commands users say most ("ولّع الكشاف"). Sensitive actions
     * never get this relaxation — they use the full threshold and need full
     * ([MIN_VERIFY]) audio.
     */
    const val SHORT_RELAX = 0.05f

    /** Floor for the relaxed short-command threshold. */
    const val SHORT_THRESHOLD_FLOOR = 0.30f

    private const val MODEL_ASSET = "speaker/campplus.onnx"
    private const val MODEL_FILE = "campplus-v1.onnx"
    private const val ENROLL_FILE = "speaker-enroll-v2.bin"

    /**
     * When the last verification succeeded (epoch ms). 0 = never / cleared.
     * Replaces the old `unlockedUntil`: this timestamp alone authorises
     * NOTHING — it only feeds the ≤5 s same-turn session check for
     * non-sensitive actions ([isWithinShortSession]).
     */
    @Volatile
    private var lastVerifiedAtMs: Long = 0

    /** Turn id the last verification belongs to, or null when unknown. */
    @Volatile
    private var verifiedTurnId: String? = null

    @Volatile
    var lastScore: Float = -1.0f

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String? = null

    @Volatile
    private var enrolled: FloatArray? = null

    class Decision {
        var route: Boolean = false
        var message: String? = null
    }

    /**
     * Result of a verification decision ([decideGate], [verifyForAction]).
     */
    sealed interface GateDecision {
        /** The action may execute. */
        data object Allow : GateDecision

        /** The speaker does not match — refuse, and clear the session. */
        data class Deny(val message: String) : GateDecision

        /** No usable verification exists — ask the user to speak first. */
        data class NeedVerification(val message: String) : GateDecision
    }

    /**
     * Result of the Live-entry gate check ([gateLiveEntry]).
     */
    sealed interface LiveGate {
        /** SpeakerLock is off, or the speaker was verified just now. */
        data object Allowed : LiveGate

        /** SpeakerLock is on and the speaker is not verified — verify first. */
        data class NeedsVerification(val message: String) : LiveGate
    }

    /**
     * Minimal hook the Live path uses to gate tool execution
     * ([com.jarvisvoice.app.live.LiveSession.handleToolCall]).
     * The default implementation is [DefaultSpeakerGate]; LiveSession takes
     * an optional override so tests can substitute a fake.
     */
    fun interface SpeakerGate {
        fun verify(tool: String, audio: FloatArray?, turnId: String?): GateDecision
    }

    /** [SpeakerGate] backed by [verifyForAction] (needs a `Context`). */
    class DefaultSpeakerGate(private val context: Context) : SpeakerGate {
        override fun verify(tool: String, audio: FloatArray?, turnId: String?): GateDecision =
            verifyForAction(context, tool, audio, turnId)
    }

    // ------------------------------------------------------------ pure policy

    /**
     * Whether a tool is SENSITIVE: it must be re-verified from fresh audio
     * on every execution and may never use the short session. Aligned with
     * [com.jarvisvoice.app.offline.CommandRouter.isSensitiveTool] for the
     * names both sides share, plus `type_text` (typing into a field can
     * send/act) for the Live tool set. Everything else — opening apps,
     * reading the screen/time, flashlight, volume, alarms, timers,
     * navigation — is non-sensitive.
     *
     * Unknown/`null` names return `false`: an unknown tool executes nothing
     * (the executor answers "أداة غير معروفة"), so failing open there is
     * safe and keeps the classifier total.
     */
    fun isSensitiveTool(tool: String?): Boolean = when (tool) {
        "call_contact", "send_message", "payment", "delete",
        "change_settings", "tap_on", "type_text" -> true
        else -> false
    }

    /**
     * Minimum speech samples a verification attempt needs. Sensitive actions
     * need a full [MIN_VERIFY] (1.2 s) utterance; non-sensitive actions
     * accept a short [MIN_SHORT_SAMPLES] (0.4 s) one.
     */
    fun minSamplesFor(sensitive: Boolean): Int =
        if (sensitive) MIN_VERIFY else MIN_SHORT_SAMPLES

    /**
     * Effective score threshold for one attempt. Short non-sensitive
     * utterances get the relaxed bar (`base − SHORT_RELAX`, floored at
     * [SHORT_THRESHOLD_FLOOR]); long utterances and ALL sensitive actions
     * use the full base threshold.
     */
    fun thresholdFor(audioSamples: Int, baseThreshold: Float, sensitive: Boolean): Float {
        if (sensitive || audioSamples >= LONG_ENOUGH) return baseThreshold
        return (baseThreshold - SHORT_RELAX).coerceAtLeast(SHORT_THRESHOLD_FLOOR)
    }

    /** Whether [score] passes for an attempt of this length/sensitivity. */
    fun scorePasses(score: Float, audioSamples: Int, baseThreshold: Float, sensitive: Boolean): Boolean =
        score >= thresholdFor(audioSamples, baseThreshold, sensitive)

    /**
     * Whether the short post-verification session is open: the verification
     * happened at most [SHORT_SESSION_MS] ago AND belongs to the same
     * continuous turn. A null/unknown turn never counts as "same turn"
     * (fail closed) — the only exception is Live entry ([gateLiveEntry]),
     * where the verification capture immediately precedes the session start.
     */
    fun isWithinShortSession(verifiedAtMs: Long, nowMs: Long, sameTurn: Boolean): Boolean =
        sameTurn && nowMs >= verifiedAtMs && nowMs - verifiedAtMs <= SHORT_SESSION_MS

    /**
     * The pure decision table. `score` is null when no audio was scored
     * (too little / no audio). Never touches disk, prefs, or the model.
     *
     * - Feature off → [GateDecision.Allow].
     * - Enough audio + a score → Allow iff [scorePasses], else Deny.
     * - Too little audio → non-sensitive actions may still use the short
     *   same-turn session; sensitive actions always need fresh verification.
     * - A sensitive action is NEVER allowed on the session alone.
     */
    fun decideGate(
        enabled: Boolean,
        sensitive: Boolean,
        audioSamples: Int,
        score: Float?,
        baseThreshold: Float,
        verifiedAtMs: Long,
        nowMs: Long,
        sameTurn: Boolean,
    ): GateDecision {
        if (!enabled) return GateDecision.Allow
        if (audioSamples >= minSamplesFor(sensitive) && score != null) {
            return if (scorePasses(score, audioSamples, baseThreshold, sensitive)) {
                GateDecision.Allow
            } else {
                GateDecision.Deny(
                    "مش صوتك (${f2(score)} أقل من ${f2(thresholdFor(audioSamples, baseThreshold, sensitive))})",
                )
            }
        }
        if (!sensitive && isWithinShortSession(verifiedAtMs, nowMs, sameTurn)) {
            return GateDecision.Allow
        }
        return if (sensitive) {
            GateDecision.NeedVerification(
                "الأمر ده حساس — لازم أتحقق من صوتك الأول، قول الأمر كامل بصوتك",
            )
        } else {
            GateDecision.NeedVerification(
                "محتاج أتحقق من صوتك الأول — قول أي جملة قصيرة بصوتك",
            )
        }
    }

    // ------------------------------------------------- migration (pure part)

    /** Outcome of the one-time legacy-voiceprint migration decision. */
    enum class VoiceprintMigration {
        /** An encrypted voiceprint already reads — never touch legacy again. */
        ALREADY_ENCRYPTED,

        /** No encrypted voiceprint, but the old plaintext file is there. */
        MIGRATE,

        /** Nothing to migrate (no file at all). */
        NONE_NEEDED,
    }

    /**
     * Pure, idempotent migration decision. The legacy plaintext file and the
     * encrypted file share one path ([ENROLL_FILE]), so the decision is
     * driven by whether the encrypted read already succeeds:
     * once a migration has succeeded, `encryptedReadable` is true and every
     * later run answers [VoiceprintMigration.ALREADY_ENCRYPTED] — the
     * migration can never run twice.
     */
    fun migrationDecision(encryptedReadable: Boolean, filePresent: Boolean): VoiceprintMigration =
        when {
            encryptedReadable -> VoiceprintMigration.ALREADY_ENCRYPTED
            filePresent -> VoiceprintMigration.MIGRATE
            else -> VoiceprintMigration.NONE_NEEDED
        }

    // ------------------------------------------- enrollment math (pure part)

    /**
     * Normalised mean of the enrollment takes (same math as the 4.21.7
     * `finish()`). All takes must share one dimension.
     */
    fun averageEnrollment(embeddings: List<FloatArray>): FloatArray {
        require(embeddings.isNotEmpty()) { "no enrollment takes" }
        val dim = embeddings[0].size
        val avg = FloatArray(dim)
        for (embedding in embeddings) {
            require(embedding.size == dim) { "mismatched embedding dimension" }
            for (i in 0 until dim) avg[i] += embedding[i]
        }
        var norm = 0.0
        for (value in avg) norm += value * value
        norm = sqrt(norm) + 1e-9
        for (i in avg.indices) avg[i] /= norm.toFloat()
        return avg
    }

    /**
     * Index of the take that disagrees most with the others, or -1 when all
     * takes agree (worst leave-one-out cosine >= [minScore]). The caller
     * re-records that take. Same 0.40 bar as the 4.21.7 `finish()`.
     */
    fun outlierTake(embeddings: List<FloatArray>, minScore: Float = 0.40f): Int {
        if (embeddings.size < 2) return -1
        val dim = embeddings[0].size
        var worst = -1
        var worstScore = 1.0f
        for (i in embeddings.indices) {
            val others = FloatArray(dim)
            for (j in embeddings.indices) {
                if (j == i) continue
                for (k in 0 until dim) others[k] += embeddings[j][k]
            }
            val score = SpeakerDsp.cosine(embeddings[i], others)
            if (score < worstScore) {
                worstScore = score
                worst = i
            }
        }
        return if (worstScore < minScore) worst else -1
    }

    // ------------------------------------------------------- prefs / state

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun isEnrolled(context: Context): Boolean {
        return try {
            val file = File(context.filesDir, ENROLL_FILE)
            file.isFile && file.length() > 0
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to check enrollment file", e)
            false
        }
    }

    fun enabled(context: Context): Boolean {
        return try {
            prefs(context).getBoolean("spkLock", false) && isEnrolled(context)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to read spkLock preference", e)
            false
        }
    }

    /**
     * Enables/disables the lock. Enabling without an enrollment is refused
     * (returns false) — enrol first. Disabling clears the short session.
     */
    fun setEnabled(context: Context, on: Boolean): Boolean {
        if (on && !isEnrolled(context)) return false
        return try {
            prefs(context).edit().putBoolean("spkLock", on).apply()
            if (!on) lockNow()
            true
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to write spkLock preference", e)
            false
        }
    }

    fun threshold(context: Context): Float {
        val index = sensitivityIndex(context)
        return THRESHOLDS[index.coerceIn(0, 2)]
    }

    fun sensitivityIndex(context: Context): Int {
        return try {
            prefs(context).getInt("spkSens", 1).coerceIn(0, 2)
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to read spkSens preference", e)
            1
        }
    }

    fun setSensitivityIndex(context: Context, index: Int) {
        try {
            prefs(context).edit().putInt("spkSens", index.coerceIn(0, 2)).apply()
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to write spkSens preference", e)
        }
    }

    /**
     * Clears the short verification session (timestamp + turn). Called on a
     * failed score, on disable, and on enrollment clear. Note there is no
     * longer any long window to clear: the session is at most 5 s by
     * construction ([SHORT_SESSION_MS]).
     */
    fun lockNow() {
        lastVerifiedAtMs = 0
        verifiedTurnId = null
    }

    /**
     * Compatibility shim for the in-flight Compose UI worker
     * (`ui/SpeakerLockScreen.kt`): "unlocked" now means ONLY "verified
     * within the last [SHORT_SESSION_SECONDS] seconds" (entry semantics) —
     * NOT the old 20–90 s blanket pass. Do not use for gating decisions;
     * use [verifyForAction]/[decideGate] instead. Kept so the UI worker's
     * status line keeps compiling; the parent should point that line at
     * the new policy text instead.
     */
    @Deprecated(
        "The blanket window is gone: this is now just 'verified within the last 5 s'. " +
            "Use verifyForAction/decideGate for gating.",
    )
    fun isUnlocked(): Boolean =
        isWithinShortSession(lastVerifiedAtMs, System.currentTimeMillis(), sameTurn = true)

    /**
     * Compatibility shim: the `spkWin` preference (10/20/45/90 s) is DEAD —
     * the long window was removed, so this always returns
     * [SHORT_SESSION_SECONDS]. The settings stepper that writes `spkWin`
     * must be removed by the UI worker (flagged in the Phase 3 report);
     * this shim exists only so nothing breaks before that cleanup.
     */
    @Deprecated(
        "The follow-up window is fixed at 5 s now; the spkWin preference is ignored.",
    )
    fun windowSeconds(@Suppress("UNUSED_PARAMETER") context: Context): Int = SHORT_SESSION_SECONDS

    private fun stampVerification(nowMs: Long, turnId: String?) {
        lastVerifiedAtMs = nowMs
        verifiedTurnId = turnId
    }

    /**
     * Live-entry gate (defect 13b). Call before starting a Live session:
     * - [LiveGate.Allowed] when SpeakerLock is disabled or the speaker was
     *   verified within the last [SHORT_SESSION_SECONDS] seconds.
     * - [LiveGate.NeedsVerification] otherwise — the caller must ask for
     *   verification first (capture a sample, call [verifySample]) instead
     *   of starting the session.
     *
     * Entry is the ONE place the short session applies without a turn id:
     * the verification capture immediately precedes the session start, so
     * the capture itself is the turn start. Inside the session, every
     * sensitive tool re-verifies via [verifyForAction] regardless.
     */
    fun gateLiveEntry(context: Context): LiveGate {
        if (!enabled(context)) {
            return LiveGate.Allowed
        }
        val now = System.currentTimeMillis()
        // Entry is the turn start, so the capture that stamped the session
        // counts as "same turn" here (see the KDoc above).
        if (isWithinShortSession(lastVerifiedAtMs, now, sameTurn = true)) {
            return LiveGate.Allowed
        }
        return LiveGate.NeedsVerification(
            "التحقق من الصوت مفعّل — لازم أتحقق من صوتك الأول قبل ما أفتح المحادثة",
        )
    }

    /**
     * Scores one fresh voice sample against the enrollment (entry
     * verification). Short samples are ACCEPTED: anything from
     * [MIN_SHORT_SAMPLES] (0.4 s) up is scored with the relaxed
     * short-command threshold. On success the short session is stamped
     * (with [turnId] when the caller knows the turn); on failure the
     * session is cleared. Does not route or reject anything itself.
     */
    fun verifySample(context: Context, pcm: FloatArray, turnId: String? = null): Boolean {
        return try {
            val trimmed = SpeakerDsp.trimSilence(pcm)
            if (trimmed.size < MIN_SHORT_SAMPLES) {
                JarvisLog.w(TAG, "verification sample too short: ${trimmed.size} samples")
                return false
            }
            val score = SpeakerDsp.cosine(embed(context, trimmed), loadEnrollment(context))
            lastScore = score
            val threshold = thresholdFor(trimmed.size, threshold(context), sensitive = false)
            if (score >= threshold) {
                stampVerification(System.currentTimeMillis(), turnId)
                JarvisLog.i(TAG, "speaker verified for Live entry (score ${f2(score)})")
                true
            } else {
                lockNow()
                JarvisLog.i(TAG, "speaker verification failed (score ${f2(score)} < ${f2(threshold)})")
                false
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "speaker verification failed", e)
            false
        }
    }

    /**
     * Per-action gate for the LIVE path (defect 13, Phase 3). Call at the
     * tool-execution point with the tool name, the just-recorded audio
     * (may be null when unavailable), and the current turn id:
     * - Sensitive tools are scored from this audio every time. Too little
     *   audio → [GateDecision.NeedVerification]; a failed score → Deny
     *   (and the session is cleared).
     * - Non-sensitive tools are scored when audio suffices; otherwise they
     *   may use the short same-turn session, and only then.
     * - When the lock is off, always [GateDecision.Allow].
     */
    fun verifyForAction(
        context: Context,
        tool: String,
        pcm: FloatArray?,
        turnId: String? = null,
    ): GateDecision {
        if (!enabled(context)) return GateDecision.Allow
        val sensitive = isSensitiveTool(tool)
        val now = System.currentTimeMillis()
        val sameTurn = turnId != null && turnId == verifiedTurnId
        val trimmed = pcm?.let { SpeakerDsp.trimSilence(it) }
        val n = trimmed?.size ?: 0
        if (n >= minSamplesFor(sensitive)) {
            return try {
                val audio = trimmed ?: return GateDecision.NeedVerification(
                    "محتاج أتحقق من صوتك الأول — قول أي جملة قصيرة بصوتك",
                ) // Unreachable: n >= min implies non-null.
                val score = SpeakerDsp.cosine(embed(context, audio), loadEnrollment(context))
                lastScore = score
                when (val decision = decideGate(
                    enabled = true,
                    sensitive = sensitive,
                    audioSamples = n,
                    score = score,
                    baseThreshold = threshold(context),
                    verifiedAtMs = lastVerifiedAtMs,
                    nowMs = now,
                    sameTurn = sameTurn,
                )) {
                    is GateDecision.Allow -> {
                        stampVerification(now, turnId)
                        decision
                    }
                    is GateDecision.Deny -> {
                        lockNow()
                        decision
                    }
                    is GateDecision.NeedVerification -> decision
                }
            } catch (e: Exception) {
                JarvisLog.e(TAG, "speaker verification failed for action $tool", e)
                lockNow()
                GateDecision.Deny("تعذر التحقق من الصوت: ${e.javaClass.simpleName}")
            }
        }
        return decideGate(
            enabled = true,
            sensitive = sensitive,
            audioSamples = n,
            score = null,
            baseThreshold = threshold(context),
            verifiedAtMs = lastVerifiedAtMs,
            nowMs = now,
            sameTurn = sameTurn,
        )
    }

    @Synchronized
    private fun ensureSession(context: Context) {
        if (session != null) {
            return
        }
        val model = File(context.filesDir, MODEL_FILE)
        if (!model.isFile || model.length() < 1_000_000) {
            val part = File(context.filesDir, "$MODEL_FILE.part")
            context.assets.open(MODEL_ASSET).use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(65_536)
                    var n: Int
                    while (input.read(buf).also { n = it } > 0) {
                        out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            if (!part.renameTo(model)) {
                throw IOException("speaker model install failed")
            }
        }
        val environment = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
        }
        env = environment
        session = environment.createSession(model.absolutePath, options)
        inputName = session?.inputNames?.iterator()?.next()
    }

    /** Normalized speaker embedding of 16 kHz mono PCM in [-1, 1]. */
    @Synchronized
    fun embed(context: Context, pcm: FloatArray): FloatArray {
        ensureSession(context)
        val environment = env ?: throw IllegalStateException("ONNX environment not ready")
        val ortSession = session ?: throw IllegalStateException("speaker session not ready")
        val name = inputName ?: throw IllegalStateException("speaker input name unknown")
        val features = SpeakerDsp.fbank(pcm)
            ?: throw IllegalArgumentException("audio too short")
        val buffer = FloatBuffer.allocate(features.size * SpeakerDsp.NMEL)
        for (row in features) {
            buffer.put(row)
        }
        buffer.rewind()
        OnnxTensor.createTensor(
            environment,
            buffer,
            longArrayOf(1, features.size.toLong(), SpeakerDsp.NMEL.toLong()),
        ).use { tensor ->
            ortSession.run(mapOf(name to tensor)).use { result ->
                val output = result.get(0).value as? Array<FloatArray>
                    ?: throw IllegalStateException("unexpected speaker model output")
                val embedding = output[0].clone()
                var norm = 0.0
                for (value in embedding) {
                    norm += value * value
                }
                norm = sqrt(norm) + 1e-9
                for (i in embedding.indices) {
                    embedding[i] /= norm.toFloat()
                }
                return embedding
            }
        }
    }

    /**
     * Stores the enrollment embedding, encrypted at rest (defect 13a).
     * Overwrites any previous file, plaintext or encrypted.
     */
    @Synchronized
    fun saveEnrollment(context: Context, embedding: FloatArray) {
        val buffer = ByteBuffer.allocate(embedding.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in embedding) {
            buffer.putFloat(value)
        }
        encryptedFile(context).openFileOutput().use { out ->
            out.write(buffer.array())
        }
        enrolled = embedding
        lockNow()
    }

    @Synchronized
    fun clearEnrollment(context: Context) {
        try {
            if (!File(context.filesDir, ENROLL_FILE).delete()) {
                JarvisLog.w(TAG, "no enrollment file to delete")
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to delete enrollment file", e)
        }
        enrolled = null
        lockNow()
        try {
            prefs(context).edit().putBoolean("spkLock", false).apply()
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to disable spkLock preference", e)
        }
    }

    /**
     * Reads the enrollment embedding. The file is encrypted (defect 13a);
     * a legacy plaintext file left by 4.21.7 is migrated exactly once: the
     * decision is [migrationDecision], so after a successful migration the
     * encrypted read succeeds and the legacy path never runs again.
     */
    @Synchronized
    private fun loadEnrollment(context: Context): FloatArray {
        enrolled?.let { return it }
        val file = File(context.filesDir, ENROLL_FILE)
        val bytes: ByteArray = try {
            encryptedFile(context).openFileInput().use { it.readBytes() }
        } catch (e: Exception) {
            JarvisLog.w(TAG, "encrypted enrollment read failed; checking legacy migration", e)
            val filePresent = file.isFile && file.length() > 0
            when (migrationDecision(encryptedReadable = false, filePresent = filePresent)) {
                VoiceprintMigration.MIGRATE -> {
                    readLegacyPlaintext(file)?.also { plain ->
                        try {
                            // Re-save encrypted right away; overwrite the plaintext.
                            encryptedFile(context).openFileOutput().use { out -> out.write(plain) }
                            JarvisLog.i(TAG, "migrated legacy plaintext voiceprint to encrypted storage")
                        } catch (migrationError: Exception) {
                            JarvisLog.e(TAG, "failed to migrate plaintext voiceprint", migrationError)
                            throw migrationError
                        }
                    } ?: throw IOException("no readable enrollment", e)
                }
                else -> throw IOException("no readable enrollment", e)
            }
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val embedding = FloatArray(bytes.size / 4)
        for (i in embedding.indices) {
            embedding[i] = buffer.float
        }
        enrolled = embedding
        return embedding
    }

    /** Reads the old 4.21.7 plaintext voiceprint, or `null` if unreadable. */
    private fun readLegacyPlaintext(file: File): ByteArray? {
        return try {
            if (!file.isFile || file.length() <= 0 || file.length() > 1_000_000) {
                null
            } else {
                FileInputStream(file).use { input ->
                    val bytes = ByteArray(file.length().toInt())
                    var offset = 0
                    while (offset < bytes.size) {
                        val n = input.read(bytes, offset, bytes.size - offset)
                        if (n < 0) break
                        offset += n
                    }
                    bytes
                }
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "failed to read legacy plaintext voiceprint", e)
            null
        }
    }

    /** Builds the [EncryptedFile] for the voiceprint (AES256_GCM_HKDF_4KB). */
    private fun encryptedFile(context: Context): EncryptedFile {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedFile.Builder(
            context,
            File(context.filesDir, ENROLL_FILE),
            masterKey,
            EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
        ).build()
    }

    /**
     * Decides what to do with a finished offline utterance (text-independent
     * verification). `pcm` may be null; `tool` is the routed tool name for
     * this utterance (from `CommandRouter`, supplied by the caller —
     * `null` means unknown/unrouted, treated as non-sensitive); `turnId`
     * identifies this utterance's turn (the short session never spans
     * turns). Sensitivity comes from `tool`, not from `text`.
     *
     * Short non-sensitive utterances are scored from whatever audio exists
     * (≥ [MIN_SHORT_SAMPLES]) — they are never refused for being short.
     * Sensitive actions need full audio and a fresh score every time.
     */
    fun gate(
        context: Context,
        text: String,
        pcm: FloatArray?,
        tool: String? = null,
        turnId: String? = null,
    ): Decision {
        @Suppress("UNUSED_PARAMETER")
        val unusedText = text
        val decision = Decision()
        if (!enabled(context)) {
            decision.route = true
            return decision
        }
        val sensitive = isSensitiveTool(tool)
        val now = System.currentTimeMillis()
        val sameTurn = turnId != null && turnId == verifiedTurnId
        val trimmed: FloatArray? = pcm?.let { SpeakerDsp.trimSilence(it) }
        val n = trimmed?.size ?: 0
        if (n >= minSamplesFor(sensitive)) {
            try {
                val audio = trimmed ?: return decision // Unreachable: n >= min implies non-null.
                val score = SpeakerDsp.cosine(embed(context, audio), loadEnrollment(context))
                lastScore = score
                when (val gateDecision = decideGate(
                    enabled = true,
                    sensitive = sensitive,
                    audioSamples = n,
                    score = score,
                    baseThreshold = threshold(context),
                    verifiedAtMs = lastVerifiedAtMs,
                    nowMs = now,
                    sameTurn = sameTurn,
                )) {
                    is GateDecision.Allow -> {
                        stampVerification(now, turnId)
                        decision.route = true
                    }
                    is GateDecision.Deny -> {
                        lockNow()
                        decision.route = false
                        decision.message = gateDecision.message
                    }
                    is GateDecision.NeedVerification -> {
                        decision.route = false
                        decision.message = gateDecision.message
                    }
                }
            } catch (e: Exception) {
                JarvisLog.e(TAG, "speaker verification failed for utterance", e)
                decision.route = false
                decision.message = "تعذر التحقق من الصوت: ${e.javaClass.simpleName}"
            }
            return decision
        }
        // Too little / no audio: only the short same-turn session can pass a
        // non-sensitive command. Sensitive actions always need fresh audio.
        when (val gateDecision = decideGate(
            enabled = true,
            sensitive = sensitive,
            audioSamples = n,
            score = null,
            baseThreshold = threshold(context),
            verifiedAtMs = lastVerifiedAtMs,
            nowMs = now,
            sameTurn = sameTurn,
        )) {
            is GateDecision.Allow -> decision.route = true
            is GateDecision.Deny -> {
                decision.route = false
                decision.message = gateDecision.message
            }
            is GateDecision.NeedVerification -> {
                decision.route = false
                decision.message = gateDecision.message
            }
        }
        return decision
    }

    /** Scores a test recording against the enrollment (no window side effects). */
    fun testScore(context: Context, pcm: FloatArray): Float {
        val trimmed = SpeakerDsp.trimSilence(pcm)
        if (trimmed.size < MIN_SHORT_SAMPLES) {
            throw IllegalArgumentException("short")
        }
        val score = SpeakerDsp.cosine(embed(context, trimmed), loadEnrollment(context))
        lastScore = score
        return score
    }

    fun f2(value: Float): String = String.format(java.util.Locale.US, "%.2f", value)
}
