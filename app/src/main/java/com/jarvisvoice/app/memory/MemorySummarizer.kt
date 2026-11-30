package com.jarvisvoice.app.memory

/**
 * Pure-Kotlin extractive summarizer. This file imports nothing Android, so
 * it is unit testable on the plain JVM (see `MemorySummarizerTest`).
 *
 * Keeps the first user request (what the conversation was about), the last
 * few exchanges (where it ended up), and the count of the older turns that
 * were compacted away. Output is bounded to a short Arabic string.
 */
object MemorySummarizer {

    private const val MAX_SUMMARY_CHARS = 800
    private const val MAX_EXCERPT_CHARS = 200
    private const val LAST_EXCHANGES = 3

    fun summarize(turns: List<ChatTurn>): String {
        if (turns.isEmpty()) {
            return "لا توجد محادثة سابقة."
        }
        if (turns.size == 1) {
            val only = turns.single()
            return "محادثة سابقة (${only.role}): ${excerpt(only.text)}"
        }
        val chronological = turns.sortedWith(
            compareBy<ChatTurn> { it.createdAt }.thenBy { it.id },
        )
        val firstUser = chronological.firstOrNull { it.role == "user" }
        // Last few exchanges = last (2 * LAST_EXCHANGES) turns, newest last.
        val tail = chronological.takeLast(LAST_EXCHANGES * 2)
        val olderCount = (chronological.size - tail.size).coerceAtLeast(0)
        val summary = buildString {
            append("ملخص محادثة سابقة (")
            append(chronological.size)
            append(" دور): ")
            if (firstUser != null) {
                append("أول طلب: ").append(excerpt(firstUser.text)).append(". ")
            }
            if (olderCount > 0) {
                append("ثم ").append(olderCount).append(" دور أقدم تم تلخيصها. ")
            }
            append("آخر التبادلات: ")
            append(
                tail.joinToString(" | ") { turn ->
                    "${turn.role}: ${excerpt(turn.text)}"
                },
            )
        }
        return if (summary.length <= MAX_SUMMARY_CHARS) {
            summary
        } else {
            summary.take(MAX_SUMMARY_CHARS)
        }
    }

    private fun excerpt(text: String): String {
        val cleaned = text.replace('\n', ' ').trim()
        return if (cleaned.length <= MAX_EXCERPT_CHARS) {
            cleaned
        } else {
            cleaned.take(MAX_EXCERPT_CHARS) + "…"
        }
    }
}
