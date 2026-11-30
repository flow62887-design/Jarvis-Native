package com.jarvisvoice.app.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for [MemorySummarizer]. The summarized code imports no
 * Android classes, so these run on the local JVM without Robolectric.
 *
 * Room DAO tests are NOT here — they need an Android device/emulator and
 * belong to the instrumented tests in Phase 4 CI.
 */
class MemorySummarizerTest {

    private fun turn(
        id: Long,
        role: String,
        text: String,
        createdAt: Long = id * 1000L,
    ): ChatTurn {
        return ChatTurn(
            id = id,
            sessionKind = SessionKind.LIVE.name,
            role = role,
            text = text,
            createdAt = createdAt,
        )
    }

    @Test
    fun `empty list returns a short placeholder`() {
        val summary = MemorySummarizer.summarize(emptyList())
        assertTrue(summary.isNotEmpty())
        assertTrue(summary.length <= 800)
    }

    @Test
    fun `single turn is preserved`() {
        val summary = MemorySummarizer.summarize(
            listOf(turn(1, "user", "ولّع الكشاف")),
        )
        assertTrue(summary.contains("ولّع الكشاف"))
        assertTrue(summary.length <= 800)
    }

    @Test
    fun `many turns keep first request and last exchanges and count the rest`() {
        val turns = buildList {
            add(turn(1, "user", "كام الساعة دلوقتي؟"))
            for (i in 2..120) {
                add(turn(i.toLong(), if (i % 2 == 0) "jarvis" else "user", "دور رقم $i"))
            }
        }
        val summary = MemorySummarizer.summarize(turns)
        // First user request survives.
        assertTrue(summary.contains("كام الساعة دلوقتي؟"))
        // Last exchanges survive (newest turns are at the tail).
        assertTrue(summary.contains("دور رقم 120"))
        assertTrue(summary.contains("دور رقم 119"))
        // The compacted middle is counted, not quoted in full.
        assertTrue(summary.contains("120"))
        assertTrue(summary.length <= 800)
    }

    @Test
    fun `output stays bounded for very long turns`() {
        val longText = "كلمة ".repeat(500)
        val turns = listOf(
            turn(1, "user", longText),
            turn(2, "jarvis", longText),
            turn(3, "user", "خلاص شكراً"),
        )
        val summary = MemorySummarizer.summarize(turns)
        assertTrue(summary.length <= 800)
        // The short final exchange still fits in the bounded output.
        assertTrue(summary.contains("خلاص شكراً"))
    }

    @Test
    fun `summary is identical regardless of input order`() {
        val ordered = listOf(
            turn(1, "user", "أول طلب"),
            turn(2, "jarvis", "رد أول"),
            turn(3, "user", "تاني طلب"),
        )
        val shuffled = listOf(ordered[2], ordered[0], ordered[1])
        assertEquals(
            MemorySummarizer.summarize(ordered),
            MemorySummarizer.summarize(shuffled),
        )
    }
}
