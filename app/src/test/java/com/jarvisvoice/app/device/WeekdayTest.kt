package com.jarvisvoice.app.device

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

/**
 * Defect 2 regression test: every [Calendar.DAY_OF_WEEK] value must map to
 * the correct Arabic day name. 4.21.7 used `(DAY_OF_WEEK + 5) % 7`, which
 * showed every day as the previous day (Sunday came out as "السبت").
 */
class WeekdayTest {

    @Test
    fun sundayIsAlAhad() {
        assertEquals("الأحد", Weekday.name(Calendar.SUNDAY))
    }

    @Test
    fun mondayIsAlIthnayn() {
        assertEquals("الاثنين", Weekday.name(Calendar.MONDAY))
    }

    @Test
    fun tuesdayIsAlThulatha() {
        assertEquals("الثلاثاء", Weekday.name(Calendar.TUESDAY))
    }

    @Test
    fun wednesdayIsAlArbiaa() {
        assertEquals("الأربعاء", Weekday.name(Calendar.WEDNESDAY))
    }

    @Test
    fun thursdayIsAlKhamis() {
        assertEquals("الخميس", Weekday.name(Calendar.THURSDAY))
    }

    @Test
    fun fridayIsAlJumaa() {
        assertEquals("الجمعة", Weekday.name(Calendar.FRIDAY))
    }

    @Test
    fun saturdayIsAlSabt() {
        assertEquals("السبت", Weekday.name(Calendar.SATURDAY))
    }

    @Test
    fun allSevenDaysMapInOrder() {
        val expected = listOf("الأحد", "الاثنين", "الثلاثاء", "الأربعاء", "الخميس", "الجمعة", "السبت")
        val actual = (Calendar.SUNDAY..Calendar.SATURDAY).map { Weekday.name(it) }
        assertEquals(expected, actual)
    }
}
