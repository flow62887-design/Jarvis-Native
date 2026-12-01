package com.jarvisvoice.app.device

/**
 * Arabic text normalisation and edit distance, shared by [AppResolver] and
 * [AliasStore]. Ported from 4.21.7 `CommandRouter.norm` and
 * `AppResolver.editDist` (the device module keeps its own copy so it does
 * not depend on the offline router module; the offline `CommandRouter`
 * should delegate here rather than duplicating the logic).
 *
 * `norm`: strips non-spacing marks and tatweel, turns punctuation into
 * spaces, converts Arabic-Indic digits to ASCII, unifies alef forms to ا,
 * ؤ to و, ئ/ى to ي, ة to ه, collapses whitespace and trims.
 *
 * The '.' is in the punctuation set on purpose (fix 2026-12-01,
 * phone-tested): the offline STT appends a trailing full stop to
 * transcriptions ("أهلاً."), and without it the exact-match branches
 * (greetings use full-string `matches()`) AND the fuzzy token matches
 * ("كشف." is edit-distance 2 from "كشاف", so the torch branch missed)
 * both failed — every utterance fell through to "مش فاهم".
 */
internal object ArabicText {

    fun norm(str: String?): String {
        if (str.isNullOrEmpty()) return ""
        val sb = StringBuilder()
        for (c in str.lowercase()) {
            if (Character.getType(c) != Character.NON_SPACING_MARK.toInt() && c != '\u0640') {
                if ("!؟?،,؛.".indexOf(c) >= 0) {
                    sb.append(' ')
                } else if (c < '\u0660' || c > '\u0669') {
                    when (c) {
                        '\u0622', '\u0623', '\u0625' -> sb.append('\u0627') // آ/أ/إ -> ا
                        '\u0624' -> sb.append('\u0648') // ؤ -> و
                        '\u0626', '\u0649' -> sb.append('\u064A') // ئ/ى -> ي
                        '\u0629' -> sb.append('\u0647') // ة -> ه
                        else -> sb.append(c)
                    }
                } else {
                    sb.append('0' + (c - '\u0660'))
                }
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Bounded Levenshtein distance (ported from `AppResolver.editDist`).
     * Returns `limit + 1` when the distance exceeds `limit`.
     */
    fun editDist(str: String, str2: String, limit: Int): Int {
        val len = str.length
        val len2 = str2.length
        if (kotlin.math.abs(len - len2) > limit) return limit + 1
        val size = len2 + 1
        var prev = IntArray(size) { it }
        for (i in 1..len) {
            val cur = IntArray(size)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..len2) {
                cur[j] = minOf(
                    minOf(prev[j] + 1, cur[j - 1] + 1),
                    prev[j - 1] + if (str[i - 1] == str2[j - 1]) 0 else 1
                )
                if (cur[j] < rowMin) rowMin = cur[j]
            }
            if (rowMin > limit) return limit + 1
            prev = cur
        }
        return prev[len2]
    }
}
