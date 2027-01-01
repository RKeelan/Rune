package com.rkeelan.rune

import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.SnippetPart
import com.rkeelan.rune.core.SnippetText
import com.rkeelan.rune.core.search.SearchOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `the search's toggles start off and are kept, while whether it is open and its pattern are not`() {
        val dir = folder.newFolder()
        val preferences = testPreferences(dir)
        assertEquals(SearchOptions(), preferences.searchOptions)
        preferences.searchOptions = SearchOptions(matchCase = true, wholeWord = false, regex = true)
        preferences.searchOpen = true
        preferences.lastSearch = "ERROR"
        val next = testPreferences(dir)
        assertEquals(SearchOptions(matchCase = true, wholeWord = false, regex = true), next.searchOptions)
        assertFalse(next.searchOpen)
        assertEquals("", next.lastSearch)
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
    fun `the defaults are the snippets when nothing has been chosen`() {
        assertEquals(Snippet.DEFAULTS, testPreferences(folder.newFolder()).snippets)
    }

    @Test
    fun `snippets are kept for the next start of the app, an empty list too`() {
        val dir = folder.newFolder()
        val snippets = listOf(Snippet("r", SnippetText.parts("Rune ‸⟨date⟩ \"quoted\" \\ ⏎\n")), Snippet.DEFAULTS[1].copy(types = listOf("log")))
        testPreferences(dir).snippets = snippets
        assertEquals(snippets, testPreferences(dir).snippets)
        testPreferences(dir).snippets = emptyList()
        assertEquals("the defaults stay deleted", emptyList<Snippet>(), testPreferences(dir).snippets)
    }

    @Test
    fun `a snippet this build cannot read is left out, and the rest kept`() {
        val dir = folder.newFolder()
        File(dir, "preferences.json").writeText(
            """{"lineNumbers":false,"snippets":[{"trigger":"a","parts":[{"type":"time"}]},{"trigger":"b","parts":[{"type":"text","text":"B"}]}]}""",
        )
        val preferences = testPreferences(dir)
        assertFalse(preferences.lineNumbers)
        assertEquals(listOf(Snippet("b", listOf(SnippetPart.Text("B")))), preferences.snippets)
    }

    @Test
    fun `a snippet this build cannot read is written back as it was, for a build that can`() {
        val dir = folder.newFolder()
        val unreadable = """{"trigger":"a","parts":[{"type":"time","format":"HH:mm"}]}"""
        File(dir, "preferences.json").writeText("""{"snippets":[$unreadable,{"trigger":"b","parts":[{"type":"text","text":"B"}]}]}""")
        val preferences = testPreferences(dir)
        preferences.lineNumbers = false
        preferences.snippets = preferences.snippets + Snippet("c", listOf(SnippetPart.Text("C")))
        val written = File(dir, "preferences.json").readText()
        assertTrue(written, written.contains(unreadable))
        assertEquals(listOf("b", "c"), testPreferences(dir).snippets.map { it.trigger })
    }

    @Test
    fun `a deletion is kept at once, and Undo puts the snippet back where it was and keeps that`() {
        val dir = folder.newFolder()
        val preferences = testPreferences(dir)
        preferences.deleteSnippet(0)
        assertEquals("the editor no longer offers it", listOf(Snippet.DEFAULTS[1]), preferences.snippets)
        assertEquals(listOf(Snippet.DEFAULTS[1]), testPreferences(dir).snippets)
        assertEquals("Deleted \$r", preferences.deletedSnippet?.message)
        preferences.undoDeleteSnippet()
        assertNull(preferences.deletedSnippet)
        assertEquals(Snippet.DEFAULTS, preferences.snippets)
        assertEquals(Snippet.DEFAULTS, testPreferences(dir).snippets)
    }

    @Test
    fun `only the last deletion can be undone, and an offer that has expired takes nothing back`() {
        val preferences = testPreferences(folder.newFolder())
        preferences.deleteSnippet(1)
        val first = preferences.deletedSnippet!!
        preferences.deleteSnippet(0)
        preferences.expire(first)
        assertEquals("a stale offer leaves the newer one", "Deleted \$r", preferences.deletedSnippet?.message)
        preferences.undoDeleteSnippet()
        assertEquals(listOf(Snippet.DEFAULTS[0]), preferences.snippets)
        preferences.deleteSnippet(0)
        preferences.expire(preferences.deletedSnippet!!)
        preferences.undoDeleteSnippet()
        assertEquals(emptyList<Snippet>(), preferences.snippets)
    }

    @Test
    fun `file types written in capitals are read in lower case`() {
        val dir = folder.newFolder()
        File(dir, "preferences.json").writeText("""{"snippets":[{"trigger":"#D","parts":[{"type":"text","text":"x"}],"types":["MD","Mdx"]}]}""")
        val snippet = testPreferences(dir).snippets.single()
        assertEquals(listOf("md", "mdx"), snippet.types)
        assertTrue(snippet.appliesTo("Log.md"))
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
