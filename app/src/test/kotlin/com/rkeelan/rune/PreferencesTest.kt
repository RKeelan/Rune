package com.rkeelan.rune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The choices made in Settings: their defaults, keeping them in a file that the next start of the app reads, and handing the theme to
 * Android.
 */
// Under Robolectric, for the line a failed hand-over logs.
@RunWith(RobolectricTestRunner::class)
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

    @Test
    fun `the theme follows the phone when nothing has been chosen`() {
        assertEquals(Theme.System, testPreferences(folder.newFolder()).theme)
    }

    @Test
    fun `a theme chosen is handed to Android once the file holds it`() {
        val dir = folder.newFolder()
        // Each theme handed over, with the theme the file held at the time.
        val handed = mutableListOf<Pair<Theme, Theme>>()
        val preferences = testPreferences(dir) { theme -> handed += theme to testPreferences(dir).theme }
        preferences.theme = Theme.Dark
        preferences.theme = Theme.Light
        assertEquals(listOf(Theme.System to Theme.System, Theme.Dark to Theme.Dark, Theme.Light to Theme.Light), handed)
    }

    @Test
    fun `each start of the app hands the kept theme to Android again`() {
        val dir = folder.newFolder()
        testPreferences(dir).theme = Theme.Dark
        val handed = mutableListOf<Theme>()
        testPreferences(dir) { handed += it }
        assertEquals(listOf(Theme.Dark), handed)
    }

    @Test
    fun `a theme Android refuses is kept, and handed over again at the next start`() {
        val dir = folder.newFolder()
        val preferences = testPreferences(dir) { throw IllegalStateException("the system server died") }
        preferences.theme = Theme.Dark
        assertEquals(Theme.Dark, preferences.theme)
        val handed = mutableListOf<Theme>()
        testPreferences(dir) { handed += it }
        assertEquals(listOf(Theme.Dark), handed)
    }

    @Test
    fun `another choice leaves the theme alone`() {
        val handed = mutableListOf<Theme>()
        val preferences = testPreferences(folder.newFolder()) { handed += it }
        preferences.lineNumbers = false
        assertEquals("only as the app starts", listOf(Theme.System), handed)
    }

    @Test
    fun `a theme this build does not know leaves the other choices as they were`() {
        val dir = folder.newFolder()
        File(dir, "preferences.json").writeText("""{"lineNumbers":false,"theme":"Sepia"}""")
        val preferences = testPreferences(dir)
        assertFalse(preferences.lineNumbers)
        assertEquals(Theme.System, preferences.theme)
    }
}
