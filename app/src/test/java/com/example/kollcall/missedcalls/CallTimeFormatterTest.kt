package com.example.kollcall.missedcalls

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CallTimeFormatterTest {

    private val zone = TimeZone.getTimeZone("UTC")

    private fun millisAt(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(zone)
        cal.clear()
        cal.set(year, month, day, hour, minute, 0)
        return cal.timeInMillis
    }

    @Test
    fun underOneMinute_roundsUpToOneMinute() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        val call = now - 30_000
        assertEquals("לפני דקה", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun oneMinuteAgo_usesSingular() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 1)
        val call = now - 60_000
        assertEquals("לפני דקה", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun fiveMinutesAgo_usesPlural() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 5)
        val call = now - 5 * 60_000
        assertEquals("לפני 5 דקות", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun fiftyNineMinutesAgo_stillUsesMinutes() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 59)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני 59 דקות", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun earlierToday() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 18, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 9, 30)
        assertEquals("היום בשעה 09:30", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun yesterday() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 14, 20, 15)
        assertEquals("אתמול בשעה 20:15", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun severalDaysAgo_usesWeekdayName() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 13, 18, 40)
        assertEquals("ביום שלישי בשעה 18:40", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun sixDaysAgo_stillUsesWeekdayName() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 9, 8, 5)
        assertEquals("ביום שישי בשעה 08:05", CallTimeFormatter.formatRelativeTime(now, call, zone))
    }

    @Test
    fun digitsSpeech_groupsInThreesAndStripsFormatting() {
        assertEquals(
            "אפס חמש שתיים, אחת שתיים שלוש, ארבע חמש שש, שבע",
            CallTimeFormatter.formatDigitsSpeech("052-1234567")
        )
    }

    @Test
    fun digitsSpeech_emptyInputReturnsEmptyString() {
        assertEquals("", CallTimeFormatter.formatDigitsSpeech(""))
    }

    @Test
    fun absoluteDayTime_showsClockTimeEvenForARecentCall() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 1)
        val call = now - 60_000
        assertEquals("היום בשעה 10:00", CallTimeFormatter.formatAbsoluteDayTime(now, call, zone))
    }

    @Test
    fun absoluteDayTime_yesterday() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 14, 20, 15)
        assertEquals("אתמול בשעה 20:15", CallTimeFormatter.formatAbsoluteDayTime(now, call, zone))
    }

    @Test
    fun elapsedDuration_underOneHour() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 10, 20)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני 20 דקות", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_oneHour() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 11, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני שעה", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_twoHours_usesDualForm() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 12, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני שעתיים", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_severalHours() {
        val now = millisAt(2026, Calendar.JANUARY, 15, 18, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני 8 שעות", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_oneDay() {
        val now = millisAt(2026, Calendar.JANUARY, 16, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני יום", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_twoDays_usesDualForm() {
        val now = millisAt(2026, Calendar.JANUARY, 17, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני יומיים", CallTimeFormatter.formatElapsedDuration(now, call))
    }

    @Test
    fun elapsedDuration_severalDays() {
        val now = millisAt(2026, Calendar.JANUARY, 20, 10, 0)
        val call = millisAt(2026, Calendar.JANUARY, 15, 10, 0)
        assertEquals("לפני 5 ימים", CallTimeFormatter.formatElapsedDuration(now, call))
    }
}
