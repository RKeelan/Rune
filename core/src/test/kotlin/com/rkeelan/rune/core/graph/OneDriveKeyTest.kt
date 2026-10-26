package com.rkeelan.rune.core.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A file in OneDrive keeps one key however Graph spells its drive's ID, so that its journal is found. */
class OneDriveKeyTest {
    @Test
    fun `the key holds the IDs in lower case`() {
        assertEquals("onedrive:fedcba9876543210/fedcba9876543210!s0123456789abcde", OneDriveKey.of("FEDCBA9876543210", "FEDCBA9876543210!S0123456789ABCDE"))
    }

    @Test
    fun `a drive ID in either case gives the same key`() {
        // As in onedrive-api-docs issue #1902: the drive's ID in lower case beside an item ID that starts with it in upper case.
        assertEquals(OneDriveKey.of("FEDCBA9876543210", "FEDCBA9876543210!s1"), OneDriveKey.of("fedcba9876543210", "FEDCBA9876543210!s1"))
    }

    @Test
    fun `a drive ID that lost its leading zero is padded back to 16 digits`() {
        val full = OneDriveKey.of("0ABCDEF123456789", "0ABCDEF123456789!s1")
        assertEquals("onedrive:0abcdef123456789/0abcdef123456789!s1", full)
        assertEquals(full, OneDriveKey.of("ABCDEF123456789", "0ABCDEF123456789!s1"))
        assertEquals(full, OneDriveKey.of("abcdef123456789", "ABCDEF123456789!S1"))
    }

    @Test
    fun `an item ID in the older numeric form keeps its number`() {
        assertEquals("onedrive:1234567890abcdef/1234567890abcdef!123", OneDriveKey.of("1234567890ABCDEF", "1234567890ABCDEF!123"))
    }

    @Test
    fun `an ID that is not a short run of hexadecimal digits is only lower-cased`() {
        assertEquals("onedrive:b!cuzrqphefu6/01bye5rz6qn3zwbtu", OneDriveKey.of("b!CuZrqPHEFU6", "01BYE5RZ6QN3ZWBTU"))
        assertEquals("0123456789abcdef0", OneDriveKey.driveId("0123456789ABCDEF0"))
    }

    @Test
    fun `an item reference's key is the key of its IDs`() {
        assertEquals(OneDriveKey.of("ABCDEF123456789", "0ABCDEF123456789!s5"), ItemRef("ABCDEF123456789", "0ABCDEF123456789!s5").key)
    }

    @Test
    fun `a key gives back the IDs it holds, and the same key`() {
        val key = OneDriveKey.of("ABCDEF123456789", "0ABCDEF123456789!s5")
        val ref = OneDriveKey.refOf(key)
        assertEquals(ItemRef("0abcdef123456789", "0abcdef123456789!s5"), ref)
        assertEquals(key, ref!!.key)
    }

    @Test
    fun `what is not a OneDrive file's key gives no IDs`() {
        for (key in listOf("content://a/b", "/sdcard/a.md", "onedrive:", "onedrive:abc", "onedrive:/item", "onedrive:drive/")) {
            assertNull(key, OneDriveKey.refOf(key))
        }
        assertTrue(OneDriveKey.isKey("onedrive:a/b"))
        assertFalse(OneDriveKey.isKey("content://a/b"))
    }
}
