package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.linesStatus
import com.rkeelan.rune.shutDownWhenDone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory

/**
 * Editing, undoing, saving, finishing the line index, and Copy, none of which reads the file on the main thread, where a provider
 * that stalls would stall the app. Line counts that need a page not yet read are unknown until it arrives, and the line under the
 * name says so rather than show a count that is out of date. The file records every read made on the main thread.
 */
@RunWith(RobolectricTestRunner::class)
class MainThreadReadsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var large: File
    private val main get() = shadowOf(Looper.getMainLooper())
    private val pools = CopyOnWriteArrayList<CountingPool>()
    private val slowFiles = ArrayList<SlowFile>()
    private val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())

    private val threads = ThreadFactory { task ->
        Thread(task).apply {
            isDaemon = true
            setUncaughtExceptionHandler { _, e -> uncaught += e }
        }
    }

    // Twenty pages of short lines, so that the editor's first screen reads the first page alone.
    private val text = (0 until 20 * 65536 / 16).joinToString("") { "line ${it.toString().padStart(9, '0')}\n" }
    private val lines = text.count { it == '\n' } + 1L

    @Before
    fun setUp() {
        dir = folder.newFolder()
        large = File(dir, "large.md").apply { writeText(text) }
    }

    @After
    fun tearDown() {
        slowFiles.forEach { it.answer() }
        shutDownWhenDone(pools)
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    /** Documents opened on threads of their own, each working on its file on another, and reading the file rather than a copy. */
    private fun documents(): Documents {
        val host =
            DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), CountingPool.cached(threads).also { pools += it }) {
                CountingPool.single(threads).also { pools += it }
            }
        host.copyLimit = 0
        return Documents(host, Recents(File(dir, "recents.json"), CountingPool.single(threads).also { pools += it }))
    }

    private fun slow(hangRead: (Long) -> Boolean = { false }) = SlowFile(large, hangOpen = false).also {
        it.hangRead = hangRead
        slowFiles += it
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            main.idle()
            Thread.sleep(5)
        }
        main.idle()
    }

    private fun openAndWait(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        waitFor("${file.name} to open") { opened != null }
        return opened!!
    }

    /** Inserts [inserted] at [offset], as typing does: an insertion, which reads none of the bytes around it. */
    private fun insert(document: OpenDocument, offset: Long, inserted: String) {
        document.document.replace(offset, 0, inserted.toByteArray(), offset)
        document.onEdited(hasSelection = false)
    }

    private fun assertNoMainThreadReads(file: SlowFile) {
        assertEquals(emptyList<String>(), file.mainThreadReads.map { it.stackTraceToString() })
    }

    private fun isReader() = Thread.currentThread().name.startsWith("pages-")

    @Test
    fun `an edit whose line count needs a page not yet read says it is counting until the page arrives`() {
        val file = slow(hangRead = { isReader() })
        val document = openAndWait(documents(), file)
        waitFor("the line index") { document.lineCount == lines }

        insert(document, 10L * 65536 + 16, "new\n")
        assertNull(document.lineCount)
        assertEquals("Counting lines", linesStatus(document.lineCount, document.indexed))

        file.answer()
        waitFor("the count") { document.lineCount == lines + 1 }
        assertEquals("${"%,d".format(lines + 1)} lines", linesStatus(document.lineCount, document.indexed))
        assertNoMainThreadReads(file)
    }

    @Test
    fun `an edit made before the line index is complete is counted once it completes, without reading on the main thread`() {
        val file = slow(hangRead = { Thread.currentThread().name.startsWith("index-") || isReader() })
        val document = openAndWait(documents(), file)
        insert(document, 10L * 65536 + 16, "new\n")
        assertEquals("Counting lines, 0%", linesStatus(document.lineCount, document.indexed))

        file.answer()
        waitFor("the count") { document.lineCount == lines + 1 }
        assertNoMainThreadReads(file)
    }

    @Test
    fun `opening deep in the file where the editor was reads its first screen before it is shown, not on the main thread`() {
        // Nothing but the open itself reads the file, so the page at the top is in only if the open read it.
        val file = slow(hangRead = { Thread.currentThread().name.startsWith("index-") || isReader() })
        val top = text.indexOf("line ${"15000".padStart(9, '0')}\n").toLong()
        var opened: OpenDocument? = null
        documents().open(file, OpenAt.Position(SavedPosition(top, selectionStart = top + 3))) { opened = it }
        waitFor("${file.name} to open") { opened != null }
        val document = opened!!
        assertEquals(top, document.position.anchor.start)
        assertEquals(top + 3, document.position.selectionStart)

        assertEquals(text.substring(top.toInt(), top.toInt() + 15), String(document.document.tree.bytes(top, 15)))
        assertNoMainThreadReads(file)
    }

    @Test
    fun `undoing, saving, and reading for Copy read nothing on the main thread`() {
        val file = slow()
        val document = openAndWait(documents(), file)
        waitFor("the line index") { document.lineCount == lines }
        val at = 10 * 65536 + 16
        insert(document, at.toLong(), "new\n")
        waitFor("the count") { document.lineCount == lines + 1 }
        val edited = text.substring(0, at) + "new\n" + text.substring(at)

        document.document.undo(0)
        document.onEdited(hasSelection = false)
        assertEquals(lines, document.lineCount)
        document.document.redo(0)
        document.onEdited(hasSelection = false)
        document.save()
        waitFor("the save") { document.saveState == SaveState.Idle && !document.dirty }
        assertEquals(edited, large.readText())
        assertEquals(lines + 1, document.lineCount)

        var copied: String? = null
        val from = 18 * 65536
        document.readText(document.document.tree, from.toLong(), from + 32L) { copied = it }
        waitFor("the text") { copied != null }
        assertEquals(edited.substring(from, from + 32), copied)
        assertNoMainThreadReads(file)
    }
}
