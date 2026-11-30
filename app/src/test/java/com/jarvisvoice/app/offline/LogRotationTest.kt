package com.jarvisvoice.app.offline

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure JVM tests for the defect-21 log rotation ([LogRotator]).
 * Rotation keeps only the newest [LogRotator.MAX_LINES] lines.
 */
class LogRotationTest {

    @Test
    fun appendBeyondMaxLines_keepsOnlyNewest() {
        val lines = (1..(LogRotator.MAX_LINES + 5)).map { "line $it" }
        val rotated = LogRotator.rotate(lines)
        assertEquals(LogRotator.MAX_LINES, rotated.size)
        assertEquals("line 6", rotated.first())
        assertEquals("line ${LogRotator.MAX_LINES + 5}", rotated.last())
    }

    @Test
    fun exactlyMaxLines_isUnchanged() {
        val lines = (1..LogRotator.MAX_LINES).map { "line $it" }
        assertEquals(lines, LogRotator.rotate(lines))
    }

    @Test
    fun fewerThanMaxLines_isUnchanged() {
        val lines = listOf("a", "b", "c")
        assertEquals(lines, LogRotator.rotate(lines))
    }

    @Test
    fun customMaxLines_keepsOnlyNewestN() {
        val lines = listOf("1", "2", "3", "4", "5")
        assertEquals(listOf("3", "4", "5"), LogRotator.rotate(lines, maxLines = 3))
    }
}
