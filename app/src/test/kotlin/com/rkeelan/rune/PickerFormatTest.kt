package com.rkeelan.rune

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** How the picker's rows give a file's size and date and a folder's count of items, and when a kept listing was made. */
class PickerFormatTest {
    private val zone = ZoneId.of("America/Toronto")
    private val now = at("2026-10-25T15:30:00-04:00")

    private fun at(time: String) = Instant.parse(time).toEpochMilli()

    @Test
    fun `a size is in bytes below a kilobyte, and in kilobytes, megabytes, or gigabytes to one place above`() {
        assertEquals("0 bytes", formatSize(0))
        assertEquals("1 byte", formatSize(1))
        assertEquals("312 bytes", formatSize(312))
        assertEquals("1023 bytes", formatSize(1023))
        assertEquals("1.0 KB", formatSize(1024))
        assertEquals("2.4 KB", formatSize(2458))
        assertEquals("1.2 MB", formatSize(1_258_291))
        assertEquals("3.1 GB", formatSize(3_328_599_654))
    }

    @Test
    fun `a folder says how many items it holds`() {
        assertEquals("Empty", formatItems(0))
        assertEquals("1 item", formatItems(1))
        assertEquals("12 items", formatItems(12))
    }

    @Test
    fun `a date is today or yesterday with the time, and otherwise the day`() {
        assertEquals("Today, 14:02", formatWhen(at("2026-10-25T14:02:00-04:00"), now, zone))
        assertEquals("Today, 00:05", formatWhen(at("2026-10-25T00:05:00-04:00"), now, zone))
        assertEquals("Yesterday, 23:59", formatWhen(at("2026-10-24T23:59:00-04:00"), now, zone))
        assertEquals("23 Oct 2026", formatWhen(at("2026-10-23T14:02:00-04:00"), now, zone))
        assertEquals("5 Jan 2025", formatWhen(at("2025-01-05T09:00:00-05:00"), now, zone))
    }

    @Test
    fun `a kept listing says when it was made, to follow as listed`() {
        assertEquals("at 14:02", formatListedAt(at("2026-10-25T14:02:00-04:00"), now, zone))
        assertEquals("yesterday at 09:15", formatListedAt(at("2026-10-24T09:15:00-04:00"), now, zone))
        assertEquals("on 23 Oct 2026", formatListedAt(at("2026-10-23T14:02:00-04:00"), now, zone))
    }
}
