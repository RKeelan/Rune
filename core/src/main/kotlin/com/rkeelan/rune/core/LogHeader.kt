package com.rkeelan.rune.core

import java.time.Clock
import java.time.LocalDate
import java.util.Locale

/**
 * The heading that starts a day's entry in a log, such as `# 12-Nov-2026: `, which the editor offers in place of `#D` typed at
 * the start of a line. The day is zero-padded, the month is its English abbreviation, and the digits are ASCII, whatever the
 * phone's locale.
 */
object LogHeader {
    /** What is typed to be offered the heading, ignoring case, since Gboard may lowercase the `D`. */
    const val TRIGGER = "#D"

    private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** Whether [lineBeforeCursor], the cursor's line from its start to the cursor, is the trigger and nothing else. */
    fun triggers(lineBeforeCursor: CharSequence): Boolean = lineBeforeCursor.toString().equals(TRIGGER, ignoreCase = true)

    /** The heading for [date], ending in the colon and space that the entry's title follows. */
    fun heading(date: LocalDate): String = String.format(Locale.ROOT, "# %02d-%s-%04d: ", date.dayOfMonth, MONTHS[date.monthValue - 1], date.year)

    /** The heading for today, by [clock]'s date in its time zone. */
    fun heading(clock: Clock): String = heading(LocalDate.now(clock))
}
