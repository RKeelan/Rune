package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class LogHeaderTest {
    @Test
    fun theTriggerIsHashDInEitherCase() {
        assertTrue(LogHeader.triggers("#D"))
        assertTrue(LogHeader.triggers("#d"))
    }

    @Test
    fun anythingElseOnTheLineIsNotTheTrigger() {
        for (line in listOf("", "#", "# D", "#Da", " #D", "##D", "x#D", "#T", "D")) assertFalse(line, LogHeader.triggers(line))
    }

    @Test
    fun theDayIsZeroPaddedAndTheMonthAbbreviated() {
        assertEquals("# 12-Nov-2026: ", LogHeader.heading(LocalDate.of(2026, 11, 12)))
        assertEquals("# 01-Jan-2027: ", LogHeader.heading(LocalDate.of(2027, 1, 1)))
        assertEquals("# 10-Sep-2026: ", LogHeader.heading(LocalDate.of(2026, 9, 10)))
    }

    @Test
    fun everyMonthHasItsEnglishAbbreviation() {
        val months = (1..12).map { LogHeader.heading(LocalDate.of(2026, it, 1)).substring(5, 8) }
        assertEquals(listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"), months)
    }

    @Test
    fun monthsAndDigitsAreEnglishWhateverTheLocale() {
        val default = Locale.getDefault()
        try {
            for (locale in listOf(Locale.FRANCE, Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("fa-IR"))) {
                Locale.setDefault(locale)
                assertEquals("# 05-Feb-2026: ", LogHeader.heading(LocalDate.of(2026, 2, 5)))
            }
        } finally {
            Locale.setDefault(default)
        }
    }

    @Test
    fun todayIsTheDateInTheClocksTimeZone() {
        // 04:30 UTC on 13 November is still 12 November in Toronto.
        val instant = Instant.parse("2026-11-13T04:30:00Z")
        assertEquals("# 12-Nov-2026: ", LogHeader.heading(Clock.fixed(instant, ZoneId.of("America/Toronto"))))
        assertEquals("# 13-Nov-2026: ", LogHeader.heading(Clock.fixed(instant, ZoneId.of("UTC"))))
    }
}
