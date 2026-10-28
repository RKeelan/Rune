package com.rkeelan.rune

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The choices made in Settings: their defaults, and keeping them in a file that the next start of the app reads. */
class PreferencesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `line numbers are on when nothing has been chosen`() {
        assertTrue(testPreferences(folder.newFolder()).lineNumbers)
    }

    @Test
    fun `a choice is kept for the next start of the app`() {
        val dir = folder.newFolder()
        testPreferences(dir).lineNumbers = false
        assertFalse(testPreferences(dir).lineNumbers)
        testPreferences(dir).lineNumbers = true
        assertTrue(testPreferences(dir).lineNumbers)
    }

    @Test
    fun `a file that cannot be read leaves each choice at its default`() {
        val dir = folder.newFolder()
        File(dir, "preferences.json").writeText("{ not JSON")
        assertTrue(testPreferences(dir).lineNumbers)
    }
}
