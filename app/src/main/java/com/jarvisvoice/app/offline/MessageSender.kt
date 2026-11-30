package com.jarvisvoice.app.offline

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.jarvisvoice.app.device.ArabicText
import com.jarvisvoice.app.util.JarvisLog
import java.net.URLEncoder

/**
 * Sending messages — defect 26 (Phase 3, part 2).
 *
 * "ابعت رسالة لماما ..." / "ابعت واتساب لأحمد ..." — the 4.21.7 router
 * had no send-message tool at all.
 *
 * Safety rules (Phase 2, defect 25 — sending is SENSITIVE):
 * - The router ALWAYS sets `needsConfirm = true` for `send_message`
 *   ([CommandRouter.isSensitiveTool] already lists it): the user hears the
 *   recipient and the text and must say "أيوه / ابعت" explicitly.
 * - Sending is INTENTS ONLY: an SMS intent (`ACTION_SENDTO smsto:` with
 *   `sms_body`) or a WhatsApp intent (`wa.me` link). The message app
 *   opens with the text pre-filled and the USER taps send — Jarvis never
 *   sends silently, and the spoken reply says so honestly ("فتحت الواتساب
 *   ... والرسالة جاهزة — راجعها ودوس إرسال بنفسك").
 * - The contact is resolved by name first (single filtered contacts query,
 *   same rule as calling: refuse to guess when several numbers match).
 *
 * Split of responsibilities (pure vs Android), so the parsing is
 * unit-testable on the JVM:
 * - [MessageParser] — pure parsing of recipient / text / channel from the
 *   normalised utterance, plus raw-text recovery and wa.me phone
 *   normalisation. No Android imports.
 * - [MessageSender] — Android intent builders only (they take an already
 *   resolved phone number; contact lookup lives in `DeviceActions`).
 */
enum class MessageChannel { SMS, WHATSAPP }

data class ParsedMessage(
    val recipient: String,
    val text: String,
    val channel: MessageChannel,
    /** The marker word that introduced the text ("قولها"، "ان"...), if any. */
    val marker: String?
)

object MessageParser {

    private val SEND_VERBS = setOf("ابعت", "ابعث", "ارسل", "بعت", "ابعتلي", "ابعتي", "ارسلي")
    private val SKIP_BEFORE_RECIPIENT = setOf(
        "واتساب", "واتس", "whatsapp", "رساله", "رسالة", "رسايل", "مسج", "sms"
    )
    private val MESSAGE_MARKERS = setOf(
        "قول", "قوله", "قولها", "قولي", "قولو", "بتقول", "بيقول",
        "ان", "انه", "انها", "اني"
    )
    private val PRONOUNS = setOf("انا", "انت", "انتي", "هو", "هي", "احنا", "انتو")
    /** Tokens starting with "ل" that are NOT "ل" + a name ("لما"، "لو"...). */
    private val NOT_A_RECIPIENT = setOf("لما", "لو", "لازم", "لكن", "ليه", "لي")

    /**
     * Parses a normalised utterance ("ابعت رسالة لماما قولها هتأخر شوية").
     * The recipient is the word(s) after "لـ"; the message is everything
     * after it, with an optional intro marker ("قولها"، "ان") stripped.
     * A second token joins the name when it is not a message-start
     * ("أحمد علي") — a message usually starts with a pronoun, a marker,
     * or a future-tense verb ("أنا جاي"، "هتأخر"). Returns null when the
     * utterance is not a send command, or when it has no message text
     * ("ابعت رسالة لماما" — Jarvis must ask for the text, not send empty).
     */
    fun parse(normalized: String): ParsedMessage? {
        val tokens = normalized.trim().split(Regex("\\s+"))
            .map { it.trimEnd(':', '؛', '.', '!', '؟', '?') }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens[0] !in SEND_VERBS) return null
        val channel =
            if (tokens.any { it == "واتساب" || it == "واتس" || it == "whatsapp" }) {
                MessageChannel.WHATSAPP
            } else {
                MessageChannel.SMS
            }
        var i = 1
        while (i < tokens.size && tokens[i] in SKIP_BEFORE_RECIPIENT) i++
        if (i >= tokens.size) return null
        var recipient: String
        var nameEnd: Int
        val token = tokens[i]
        when {
            token == "ل" || token == "الى" || token == "الي" || token == "إلى" -> {
                if (i + 1 >= tokens.size) return null
                recipient = tokens[i + 1]
                nameEnd = i + 2
            }
            token.startsWith("ل") && token.length > 1 && token !in NOT_A_RECIPIENT -> {
                recipient = token.substring(1)
                nameEnd = i + 1
            }
            else -> return null
        }
        var j = nameEnd
        if (j < tokens.size) {
            val next = tokens[j]
            if (next == "رساله" || next == "رسالة") {
                j++ // "ابعت لماما رسالة هتأخر" — type word after the name
            } else if (!isMessageStart(next)) {
                recipient = "$recipient $next"
                j++
            }
        }
        var marker: String? = null
        while (j < tokens.size &&
            (tokens[j] in MESSAGE_MARKERS || tokens[j] == "رساله" || tokens[j] == "رسالة")
        ) {
            if (marker == null) marker = tokens[j]
            j++
        }
        val text = tokens.drop(j).joinToString(" ").trim()
        if (text.isEmpty()) return null
        return ParsedMessage(recipient, text, channel, marker)
    }

    /** True when a token looks like the start of the message, not of a name. */
    private fun isMessageStart(token: String): Boolean {
        if (token in MESSAGE_MARKERS || token in PRONOUNS ||
            token == "رساله" || token == "رسالة"
        ) return true
        // Future-tense verbs: هتأخر، هاجي، هنروح، هيجي ("ه" + ت/ي/ن/ا/و).
        if (token.length >= 3 && token[0] == 'ه' && token[1] in "تيناو") return true
        // بقول / بكلم.
        if (token.length > 3 && token[0] == 'ب' && token.substring(1) in setOf("قول", "كلم")) {
            return true
        }
        return false
    }

    /**
     * Recovers the message text from the RAW utterance (original spelling
     * and punctuation), using the marker word found by [parse]: the raw
     * tokens after the marker are the message as the user actually said it.
     * Returns null when there is no marker or it cannot be found, in which
     * case the caller falls back to the normalised text from [parse].
     */
    fun extractRawMessage(raw: String, parsed: ParsedMessage): String? {
        val marker = parsed.marker ?: return null
        val rawTokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val idx = rawTokens.indexOfFirst {
            ArabicText.norm(it.trimEnd(':', '؛', '.', '!', '؟', '?')) == marker
        }
        if (idx < 0 || idx + 1 >= rawTokens.size) return null
        return rawTokens.drop(idx + 1).joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }

    /**
     * Normalises a phone number for a `wa.me` link (digits only, with the
     * country code). Egyptian mobile numbers are the default assumption:
     * "01xxxxxxxxx" becomes "20" + the number. Pure, JVM-testable.
     */
    fun normalizePhoneForWaMe(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.startsWith("00") -> digits.substring(2)
            digits.startsWith("01") && digits.length == 11 -> "20" + digits.substring(1)
            else -> digits
        }
    }
}

object MessageSender {
    private const val TAG = "MessageSender"
    const val WHATSAPP_PACKAGE = "com.whatsapp"

    /** SMS intent: opens the messaging app with the text pre-filled. */
    fun buildSmsIntent(number: String, text: String): Intent =
        Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).apply {
            putExtra("sms_body", text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * WhatsApp intent: a `wa.me` link with the pre-filled text. When
     * WhatsApp is installed it is targeted directly; otherwise the link
     * opens in the browser (WhatsApp Web) — the user still sees the
     * message before sending either way.
     */
    fun buildWhatsAppIntent(number: String, text: String, whatsAppInstalled: Boolean): Intent {
        val uri = Uri.parse(
            "https://wa.me/${MessageParser.normalizePhoneForWaMe(number)}" +
                "?text=${URLEncoder.encode(text, Charsets.UTF_8)}"
        )
        return Intent(Intent.ACTION_VIEW, uri).apply {
            if (whatsAppInstalled) setPackage(WHATSAPP_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Best-effort WhatsApp check. NOTE: on API 30+ without a `<queries>`
     * entry for `com.whatsapp` in the manifest this returns false even
     * when WhatsApp is installed — the intent then falls back to the
     * browser `wa.me` link, which still works.
     */
    fun isWhatsAppInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getLaunchIntentForPackage(WHATSAPP_PACKAGE) != null
        } catch (e: Exception) {
            JarvisLog.w(TAG, "could not check WhatsApp install state", e)
            false
        }
    }
}
