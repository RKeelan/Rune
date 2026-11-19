package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.rkeelan.rune.Closing
import com.rkeelan.rune.CountingPool
import com.rkeelan.rune.InlineExecutor
import com.rkeelan.rune.Navigation
import com.rkeelan.rune.Screen
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.OriginalIdentity
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.ScrollAnchor
import com.rkeelan.rune.shutDownWhenDone
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory

/**
 * Moving an open document to another key, as recreating a file deleted from OneDrive or renaming one to a new URI needs: its edits,
 * undo history, and place come with it, the recent files and the screens follow it, and the app being killed at any point leaves
 * one journal, under one key.
 */
@RunWith(RobolectricTestRunner::class)
class MoveTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var notes: File
    private lateinit var renamed: File
    private val main get() = shadowOf(Looper.getMainLooper())

    // Edits made 5 s apart, so that each is an undo step of its own.
    private var clock = 0L

    @Before
    fun setUp() {
        dir = folder.newFolder()
        notes = File(dir, "notes.md").apply { writeText("hello\n") }
        renamed = File(dir, "renamed.md").apply { writeText("hello\n") }
    }

    private fun text(document: OpenDocument) = String(document.document.tree.bytes(0, document.document.length.toInt()))

    private fun open(documents: Documents, file: DocumentFile): OpenDocument {
        var opened: OpenDocument? = null
        documents.open(file) { opened = it }
        main.idle()
        return checkNotNull(opened) { "${file.name} did not open" }
    }

    private fun type(document: OpenDocument, offset: Long, text: String) {
        clock += 5_000
        document.document.replace(offset, 0, text.toByteArray(), offset, now = clock)
        document.onEdited(hasSelection = false)
    }

    /** Moves [document] to [to], running the main thread until it has, and returns the document in its place. */
    private fun move(documents: Documents, document: OpenDocument, to: DocumentFile): OpenDocument {
        var moved: OpenDocument? = null
        assertTrue(documents.move(document, to, onFailed = { throw AssertionError(it) }) { moved = it })
        main.idle()
        return checkNotNull(moved) { "${document.name} was not moved" }
    }

    /** Undoes [document] to its start, checking each version, newest first. */
    private fun checkUndo(document: OpenDocument, versions: List<String>) {
        for (version in versions.dropLast(1)) {
            assertEquals(version, text(document))
            assertTrue(document.document.undo(0) != null)
        }
        assertEquals(versions.last(), text(document))
        assertFalse(document.document.canUndo)
    }

    private fun journalDirectory(root: File, key: String) =
        DocumentHost(Handler(Looper.getMainLooper()), File(root, "private"), InlineExecutor()) { InlineExecutor() }.journalDirectory(key)

    /** The directories of the journals in [root]'s private storage, kept ones aside. */
    private fun journals(root: File): List<File> =
        File(root, "private").listFiles().orEmpty().filter { DocumentHost.KEPT !in it.name && Journal.exists(it.toPath()) }

    /** A copy of the app's storage as the app being killed now would leave it. */
    private fun killed(): File {
        val root = folder.newFolder()
        File(dir, "private").copyRecursively(File(root, "private"))
        File(dir, "recents.json").takeIf { it.exists() }?.copyTo(File(root, "recents.json"))
        return root
    }

    /** [file], failing the test if it is ever opened, so that a move that asks its provider anything is caught. */
    private class NeverOpened(file: File) : DocumentFile by PathFile(file) {
        override fun open(cancel: CancellationSignal?): ByteSource = throw AssertionError("$name was opened")
    }

    @Test
    fun `a moved document keeps its edits, undo history, and place under the new key, and the recent files and screens follow it`() {
        val documents = testDocuments(dir)
        val other = File(dir, "other.md").apply { writeText("other\n") }
        open(documents, PathFile(notes))
        open(documents, PathFile(other))
        val document = open(documents, PathFile(notes))
        open(documents, PathFile(File(dir, "third.md").apply { writeText("third\n") }))
        type(document, 5, " big")
        type(document, 9, " world")
        val place = EditorPosition(ScrollAnchor(6), 8, 10)
        document.position = place
        val navigation = Navigation(listOf(Screen.Home, Screen.Editor(notes.path)))
        documents.onKeyMoved = navigation::rekey
        val recentKeys = documents.recents.files.map { it.key }
        val index = documents.open.indexOf(document)
        val tab = documents.tabs.indexOf(document)

        val moved = move(documents, document, NeverOpened(renamed))
        assertNotSame(document, moved)
        assertEquals(renamed.path, moved.key)
        assertEquals("renamed.md", moved.name)
        assertSame(moved, documents.find(renamed.path))
        assertNull(documents.find(notes.path))
        assertEquals("it keeps its place among the open documents", index, documents.open.indexOf(moved))
        assertEquals("and among the tabs", tab, documents.tabs.indexOf(moved))
        assertEquals(3, documents.tabs.size)
        assertEquals(place, moved.position)
        assertTrue(moved.dirty)
        assertFalse(moved.isReloading)
        assertEquals(recentKeys.map { if (it == notes.path) renamed.path else it }, documents.recents.files.map { it.key })
        assertEquals(listOf(Screen.Home, Screen.Editor(renamed.path)), navigation.stack)
        assertEquals(renamed.path, documents.currentKey(notes.path))
        assertFalse(journalDirectory(dir, notes.path).exists())
        assertEquals(renamed.path, Journal.peek(journalDirectory(dir, renamed.path).toPath()).uri)

        type(moved, 0, "Oh, ")
        checkUndo(moved, listOf("Oh, hello big world\n", "hello big world\n", "hello big\n", "hello\n"))
    }

    @Test
    fun `a move on threads of its own loses nothing and throws nothing on any thread`() {
        val pools = CopyOnWriteArrayList<CountingPool>()
        val uncaught: MutableList<Throwable> = Collections.synchronizedList(ArrayList())
        val threads = ThreadFactory { task ->
            Thread(task).apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, e -> uncaught += e }
            }
        }
        try {
            val host =
                DocumentHost(Handler(Looper.getMainLooper()), File(dir, "private"), CountingPool.cached(threads).also { pools += it }) {
                    CountingPool.single(threads).also { pools += it }
                }
            val documents = Documents(host, Recents(File(dir, "recents.json"), CountingPool.single(threads).also { pools += it }))
            var document: OpenDocument? = null
            documents.open(PathFile(notes)) { document = it }
            waitFor("notes.md to open") { document != null }
            type(document!!, 5, " big")

            var moved: OpenDocument? = null
            assertTrue(documents.move(document, NeverOpened(renamed), onFailed = { throw AssertionError(it) }) { moved = it })
            waitFor("notes.md to move") { moved != null }
            type(moved!!, 0, "Oh, ")
            checkUndo(moved, listOf("Oh, hello big\n", "hello big\n", "hello\n"))
        } finally {
            shutDownWhenDone(pools)
        }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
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

    @Test
    fun `a document that reads its file is moved without its file being opened again, and reads the new file after a kill`() {
        val documents = testDocuments(dir, copyLimit = 0)
        val document = open(documents, PathFile(notes))
        assertTrue(document.readsFile)
        type(document, 5, " big")

        val moved = move(documents, document, NeverOpened(renamed))
        assertTrue("it reads the file it was opened from, handed across", moved.readsFile)
        assertEquals("hello big\n", text(moved))
        moved.document.journal!!.flush()

        val root = killed()
        val after = testDocuments(root, copyLimit = 0)
        main.idle()
        assertEquals(listOf(renamed.path), after.restored.map { it.key })
        assertEquals("renamed.md", after.restored.single().name)
        val reopened = open(after, PathFile(renamed))
        checkUndo(reopened, listOf("hello big\n", "hello\n"))
    }

    @Test
    fun `a moved document is restored under its new key after a kill, with its undo history`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        val moved = move(documents, document, PathFile(renamed))
        type(moved, 0, "Oh, ")
        moved.document.journal!!.flush()
        main.idle()

        val after = testDocuments(killed())
        main.idle()
        assertEquals(listOf(renamed.path), after.restored.map { it.key })
        assertTrue(after.restored.single().dirty)
        checkUndo(open(after, PathFile(renamed)), listOf("Oh, hello big\n", "hello big\n", "hello\n"))
    }

    @Test
    fun `the app being killed after any step of a move leaves one journal, under one key or the other`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        document.document.journal!!.flush()
        main.idle()

        val steps =
            listOf<(File, File) -> String>(
                { from, _ ->
                    Journal.writeMoved(from.toPath(), renamed.path)
                    notes.path
                },
                { from, _ ->
                    Journal.writeMoved(from.toPath(), renamed.path)
                    Journal.replaceWithMoved(from.toPath())
                    renamed.path
                },
                { from, to ->
                    Journal.move(from.toPath(), to.toPath(), renamed.path)
                    renamed.path
                },
            )
        for ((i, step) in steps.withIndex()) {
            val root = killed()
            val expected = step(journalDirectory(root, notes.path), journalDirectory(root, renamed.path))

            val after = testDocuments(root)
            main.idle()
            assertEquals("after step ${i + 1}", listOf(expected), after.restored.map { it.key })
            val left = journals(root)
            assertEquals("after step ${i + 1}", listOf(journalDirectory(root, expected)), left)
            assertFalse("after step ${i + 1}", File(left.single(), Journal.MOVED_LOG).exists())
            val reopened = open(after, PathFile(File(expected)))
            assertEquals("after step ${i + 1}", "hello big\n", text(reopened))
        }
    }

    @Test
    fun `a move into a directory that holds a journal is refused, and the document reopens where it was with its edits`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        val stale = journalDirectory(dir, renamed.path).toPath()
        Journal.create(stale, OriginalIdentity(renamed.path, renamed.length(), null)).close()

        var failed: String? = null
        assertTrue(documents.move(document, PathFile(renamed), onFailed = { failed = it }) { throw AssertionError("moved") })
        main.idle()
        val reopened = documents.find(notes.path)!!
        assertNotSame(document, reopened)
        assertEquals("Couldn't move notes.md: renamed.md already has a journal. Edits kept.", failed)
        assertEquals(failed, reopened.notice)
        assertFalse(reopened.isReloading)
        checkUndo(reopened, listOf("hello big\n", "hello\n"))
        assertEquals("the other journal is untouched", renamed.path, Journal.peek(stale).uri)
        assertEquals(notes.path, documents.currentKey(notes.path))
        assertEquals(listOf(notes.path, renamed.path).map { journalDirectory(dir, it) }.sorted(), journals(dir).sorted())
    }

    /** [file], whose sources' reads fail while [failing] is set. */
    private class FailingReads(file: File) : DocumentFile by PathFile(file) {
        @Volatile
        var failing = false
        private val path = PathFile(file)

        override fun open(cancel: CancellationSignal?): ByteSource {
            val source = path.open(cancel)
            return object : ByteSource by source {
                override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
                    if (failing) throw IOException("the provider failed")
                    return source.read(position, dst, offset, length)
                }
            }
        }
    }

    /** [file], whose type cannot be had, which fails opening a document of it with an exception nothing expects. */
    private class NoType(file: File) : DocumentFile by PathFile(file) {
        override val typeName: String get() = throw IllegalStateException("no type")
    }

    /**
     * Checks that a move that failed once its journal was under [key] has left the document listed as restored under [key], its
     * journal held by nothing, so that it opens with its edits and closing it deletes the journal.
     */
    private fun checkRestoredAfterFailure(documents: Documents, key: String, failed: String?) {
        assertTrue(failed, failed!!.startsWith("Couldn't move notes.md: "))
        assertEquals(failed, documents.error)
        assertTrue(documents.open.isEmpty())
        assertEquals(listOf(key), documents.restored.map { it.key })
        assertTrue("the move is over", documents.move(open(documents, PathFile(File(key))), PathFile(File(dir, "third.md"))))
        main.idle()
        val reopened = documents.find(File(dir, "third.md").path)!!
        assertEquals("hello big\n", text(reopened))
        documents.close(reopened)
        documents.finishClose(reopened)
        main.idle()
        assertFalse("nothing else holds the journal", journalDirectory(dir, reopened.key).exists())
    }

    @Test
    fun `a moved document whose file cannot be read again closes, and is listed as restored under the new key`() {
        val documents = testDocuments(dir, copyLimit = 0)
        val file = FailingReads(notes)
        val document = open(documents, file)
        type(document, 5, " big")
        file.failing = true

        var failed: String? = null
        assertTrue(documents.move(document, PathFile(renamed), onFailed = { failed = it }) { throw AssertionError("moved") })
        main.idle()
        file.failing = false
        File(dir, "third.md").writeText("hello\n")
        checkRestoredAfterFailure(documents, renamed.path, failed)
    }

    @Test
    fun `a move that fails with an exception nothing expects ends, and leaves the document restored under the key its journal has`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")

        var failed: String? = null
        assertTrue(documents.move(document, NoType(renamed), onFailed = { failed = it }) { throw AssertionError("moved") })
        main.idle()
        File(dir, "third.md").writeText("hello\n")
        checkRestoredAfterFailure(documents, renamed.path, failed)
    }

    @Test
    fun `a document restored after a failed move keeps where the editor was`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        val position = EditorPosition(ScrollAnchor(0, 0, 4), 3, 5)
        document.position = position

        assertTrue(documents.move(document, NoType(renamed), onFailed = {}) { throw AssertionError("moved") })
        main.idle()
        assertEquals(SavedPosition(0, 0, 4, 3, 5), documents.restored.single().identity?.position)
        var reopened: OpenDocument? = null
        documents.open(PathFile(renamed), OpenAt.Remembered) { reopened = it }
        main.idle()
        assertEquals(position, reopened?.position)
    }

    @Test
    fun `a copy left in the journal's directory, as one cancelled by the move may be, is deleted once the journal has moved`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        File(journalDirectory(dir, notes.path), "original-copy-999").writeText("hel")

        move(documents, document, PathFile(renamed))
        assertFalse(File(journalDirectory(dir, renamed.path), "original-copy-999").exists())
    }

    @Test
    fun `a move is refused while the document saves or reloads, and to a key already open`() {
        val documents = testDocuments(dir)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")
        open(documents, PathFile(renamed))
        assertFalse("the key is in use", documents.move(document, PathFile(renamed)))

        val third = File(dir, "third.md").apply { writeText("third\n") }
        document.beginMove()
        assertFalse("it is being reloaded or moved", documents.move(document, PathFile(third)))
        document.endReload()
        main.idle()
        assertTrue(documents.move(document, PathFile(third)))
        assertFalse("a move is under way", documents.move(document, PathFile(File(dir, "fourth.md"))))
        assertFalse("its key is being moved to", documents.open(PathFile(third)) {})
        main.idle()
        assertTrue(documents.find(third.path)!!.dirty)
    }

    @Test
    fun `a document whose close Undo still offers is not moved, and once brought back it is`() {
        val documents = testDocuments(dir)
        val closing = Closing(documents)
        val document = open(documents, PathFile(notes))
        type(document, 5, " big")

        closing.close(document)
        assertFalse(documents.move(document, PathFile(renamed)))
        closing.undo()
        assertEquals("hello big\n", text(move(documents, document, PathFile(renamed))))
    }

    @Test
    fun `a swipe while the document moves is refused, and neither its Undo nor its end brings back the old document`() {
        for (finish in listOf(true, false)) {
            val root = folder.newFolder()
            val documents = testDocuments(root)
            val closing = Closing(documents)
            val document = open(documents, PathFile(File(root, "notes.md").apply { writeText("hello\n") }))
            type(document, 5, " big")

            assertTrue(documents.move(document, PathFile(File(root, "renamed.md").apply { writeText("hello\n") })))
            closing.close(document)
            assertEquals(listOf(document), documents.open.toList())
            main.idle()
            val moved = documents.open.single()
            assertNotSame(document, moved)
            if (finish) closing.finish() else closing.undo()
            assertEquals(listOf(moved), documents.open.toList())
            assertEquals("hello big\n", text(moved))
            assertTrue(Journal.exists(journalDirectory(root, moved.key).toPath()))
        }
    }
}
