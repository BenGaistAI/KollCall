package com.example.kollcall.missedcalls

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Converts a missed call's timestamp into the way a person would say it in
 * Hebrew, and a phone number into a slow, digit-by-digit Hebrew readout.
 * Pure functions (no Android framework calls) so they're unit-testable.
 */
object CallTimeFormatter {

    private val HEBREW_WEEKDAYS = mapOf(
        Calendar.SUNDAY to "ראשון",
        Calendar.MONDAY to "שני",
        Calendar.TUESDAY to "שלישי",
        Calendar.WEDNESDAY to "רביעי",
        Calendar.THURSDAY to "חמישי",
        Calendar.FRIDAY to "שישי",
        Calendar.SATURDAY to "שבת"
    )

    private val HEBREW_DIGITS = mapOf(
        '0' to "אפס", '1' to "אחת", '2' to "שתיים", '3' to "שלוש", '4' to "ארבע",
        '5' to "חמש", '6' to "שש", '7' to "שבע", '8' to "שמונה", '9' to "תשע"
    )

    /**
     * @param nowMillis current time
     * @param callMillis the missed call's timestamp (must be <= nowMillis)
     */
    fun formatRelativeTime(
        nowMillis: Long,
        callMillis: Long,
        zone: TimeZone = TimeZone.getDefault()
    ): String {
        val minutesAgo = (nowMillis - callMillis) / 60000L
        if (minutesAgo < 60) {
            val minutes = if (minutesAgo < 1) 1 else minutesAgo
            return if (minutes == 1L) "לפני דקה" else "לפני $minutes דקות"
        }
        return formatAbsoluteDayTime(nowMillis, callMillis, zone)
    }

    /**
     * Always a day label + clock time ("היום בשעה 14:20" / "אתמול בשעה
     * 20:15" / "ביום שלישי בשעה 18:40"), even for a call from minutes ago -
     * used for the missed-call card's "when" line, separate from the "how
     * long ago" line below it (see [formatElapsedDuration]).
     */
    fun formatAbsoluteDayTime(
        nowMillis: Long,
        callMillis: Long,
        zone: TimeZone = TimeZone.getDefault()
    ): String {
        val now = Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
        val call = Calendar.getInstance(zone).apply { timeInMillis = callMillis }
        val dayDiff = dayDifference(now, call)
        val timeOfDay = String.format(
            Locale.ROOT, "%02d:%02d", call.get(Calendar.HOUR_OF_DAY), call.get(Calendar.MINUTE)
        )

        return when {
            dayDiff <= 0 -> "היום בשעה $timeOfDay"
            dayDiff == 1 -> "אתמול בשעה $timeOfDay"
            else -> {
                val weekday = HEBREW_WEEKDAYS[call.get(Calendar.DAY_OF_WEEK)].orEmpty()
                "ביום $weekday בשעה $timeOfDay"
            }
        }
    }

    /**
     * Always a plain elapsed-duration phrase ("לפני 20 דקות" / "לפני שעתיים"
     * / "לפני יומיים"), regardless of how long ago - the missed-call card's
     * "how long ago" line, under [formatAbsoluteDayTime]'s "when" line.
     */
    fun formatElapsedDuration(nowMillis: Long, callMillis: Long): String {
        val minutesAgo = (nowMillis - callMillis) / 60000L
        if (minutesAgo < 60) {
            val minutes = if (minutesAgo < 1) 1 else minutesAgo
            return if (minutes == 1L) "לפני דקה" else "לפני $minutes דקות"
        }

        val hoursAgo = minutesAgo / 60
        if (hoursAgo < 24) {
            return when (hoursAgo) {
                1L -> "לפני שעה"
                2L -> "לפני שעתיים"
                else -> "לפני $hoursAgo שעות"
            }
        }

        val daysAgo = hoursAgo / 24
        return when (daysAgo) {
            1L -> "לפני יום"
            2L -> "לפני יומיים"
            else -> "לפני $daysAgo ימים"
        }
    }

    private fun dayDifference(now: Calendar, call: Calendar): Int {
        val nowMidnight = truncateToMidnight(now)
        val callMidnight = truncateToMidnight(call)
        val diffMillis = nowMidnight.timeInMillis - callMidnight.timeInMillis
        return (diffMillis / (24 * 60 * 60 * 1000L)).toInt()
    }

    private fun truncateToMidnight(source: Calendar): Calendar {
        val copy = source.clone() as Calendar
        copy.set(Calendar.HOUR_OF_DAY, 0)
        copy.set(Calendar.MINUTE, 0)
        copy.set(Calendar.SECOND, 0)
        copy.set(Calendar.MILLISECOND, 0)
        return copy
    }

    /**
     * Slow, digit-by-digit Hebrew readout of a number, grouped in threes so
     * it's easier to follow by ear, e.g. "אפס חמש שתיים, אחת שתיים שלוש".
     * Non-digit characters (spaces, dashes, a leading +) are dropped first.
     */
    fun formatDigitsSpeech(rawNumber: String): String {
        val digits = rawNumber.filter { it.isDigit() }
        if (digits.isEmpty()) return ""
        return digits.chunked(3).joinToString(", ") { group ->
            group.map { HEBREW_DIGITS[it].orEmpty() }.joinToString(" ")
        }
    }
}
