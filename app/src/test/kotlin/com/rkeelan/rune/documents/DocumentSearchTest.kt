package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.search.Compiled
import com.rkeelan.rune.core.search.Match
import com.rkeelan.rune.core.search.SearchOptions
import com.rkeelan.rune.core.search.SearchQuery
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration

/** A document's search on the main thread: the match it is on stays on the right bytes as the document is edited. */
@RunWith(RobolectricTestRunner::class)
class DocumentSearchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    private fun open(text: String): OpenDocument {
        val file = File(folder.newFolder(), "notes.md").apply { writeText(text) }
        val documents = testDocuments(folder.newFolder())
        var opened: OpenDocument? = null
        documents.open(PathFile(file)) { opened = it }
        main.idle()
        return opened!!
    }

    /** Runs the main thread until [condition] holds. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idleFor(Duration.ofMillis(60))
            Thread.sleep(5)
        }
    }

    private fun query(pattern: String) = (SearchQuery.compile(pattern, SearchOptions()) as Compiled.Valid).query

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()))

    private fun OpenDocument.type(at: Long, text: String) {
        document.replace(at, 0, text.toByteArray(), 0)
        onEdited(hasSelection = false)
    }

    @Test
    fun `the match's number stays known after a change that moves nothing, as a save is`() {
        val doc = open("foo bar foo\n")
        val search = doc.search(query("foo"), 0)
        waitFor("the number") { search.status.complete && search.rank != null }
        search.edited(Document.Change.SAME, doc.document.tree)
        Thread.sleep(200)
        main.idleFor(Duration.ofMillis(200))
        assertEquals(1L, search.rank)
    }

    @Test
    fun `an answer that arrives after an edit is moved to where the match now is`() {
        val doc = open("foo bar foo\n")
        val search = doc.search(query("foo"), 0)
        waitFor("the first match") { search.status.complete && search.current != null }
        search.next(0)
        // The search answers and posts, and the text is typed into before the answer is taken.
        Thread.sleep(200)
        doc.type(0, "xyz")
        main.idleFor(Duration.ofMillis(200))
        val current = search.current!!
        assertEquals(Match(11, 14), current)
        assertEquals("foo", doc.text().substring(current.start.toInt(), current.end.toInt()))
    }

    @Test
    fun `an answer to a match an edit has since changed is asked for again`() {
        val doc = open("foo bar foo foo\n")
        val search = doc.search(query("foo"), 0)
        waitFor("the first match") { search.status.complete && search.current != null }
        search.next(0)
        Thread.sleep(200)
        // Breaks the second foo, which the answer names, before the answer is taken.
        doc.type(9, "x")
        waitFor("the match after it") { search.current == Match(13, 16) }
        assertEquals("foo", doc.text().substring(13, 16))
    }

    @Test
    fun `two steps asked for before the first is answered move two matches`() {
        val doc = open("a a a a\n")
        val search = doc.search(query("a"), 0)
        waitFor("the first match") { search.status.complete && search.current == Match(0, 1) }
        search.next(0)
        search.next(0)
        waitFor("two steps") { search.current == Match(4, 5) }
        Thread.sleep(100)
        main.idleFor(Duration.ofMillis(200))
        assertEquals(Match(4, 5), search.current)
        search.previous(0)
        search.previous(0)
        search.previous(0)
        waitFor("three steps back") { search.current == Match(6, 7) }
    }

    @Test
    fun `a search started without revealing finds its first match without moving the view`() {
        val doc = open("one two one\n")
        var moves = 0
        val search =
            DocumentSearch(query("one"), doc.document.tree, 100, "notes.md", Handler(Looper.getMainLooper()), {}, { moves++ }, reveal = false)
        waitFor("the first match") { search.current != null }
        assertEquals(Match(0, 3), search.current)
        assertEquals(0, moves)
        search.next(0)
        waitFor("the next match") { search.current == Match(8, 11) }
        assertEquals(1, moves)
        search.stop()
    }

    @Test
    fun `a late answer is moved across edits made while it waits, after an edit made with none out`() {
        val document = open("foo bar foo\n")
        val search = document.search(query("foo"), 0)
        waitFor("the search") { search.status.complete && search.current != null }
        document.type(11, "!")
        search.next(0)
        Thread.sleep(200)
        document.type(0, "xyz")
        main.idleFor(Duration.ofMillis(200))
        val current = search.current!!
        assertEquals("foo", document.text().substring(current.start.toInt(), current.end.toInt()))
        search.stop()
    }
}
