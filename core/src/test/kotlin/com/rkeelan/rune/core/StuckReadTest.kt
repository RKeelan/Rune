package com.rkeelan.rune.core

import com.rkeelan.rune.core.highlight.MemorySource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * A document whose file has stopped answering a read, which must hold up nothing the editing thread does: finishing a save,
 * adopting a copy of the file, cancelling a save, and closing the document all return at once, and the file is closed once the
 * read returns. And a save cancelled part way through writing the archive, which must never touch it again.
 */
class StuckReadTest {
    private val root: Path = Files.createTempDirectory("stuck-read-test")
    private val directory: Path = root.resolve("journal")
    private val documents = ArrayList<Document>()
    private val stalling = ArrayList<StallingSource>()
    private var clock = 0L

    @After
    fun tearDown() {
        stalling.forEach { it.answer() }
        documents.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    // Forty pages, so that the line index's scan, which reads sixteen at a time, reads past the first read it makes.
    private val initial = (0 until 40).joinToString("") { page -> "line ${page.toString().padStart(2, '0')}\n".repeat(pageSize / 8) }

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun text(document: Document) = String(document.tree.bytes(0, document.length.toInt()), Charsets.ISO_8859_1)

    /** For each close of the document's file that left it open, the number of reads of it then in flight. */
    private val leftOpen: MutableList<Int> = Collections.synchronizedList(ArrayList())

    /** A document reading [file], with a journal, as the app opens one: through a source closed once reads of it end. */
    private fun open(file: ByteSource): Document {
        val original = OriginalBuffer(PageCache(ClosesWhenIdle(file) { leftOpen += it }, pageSize, maxPages))
        val journal = Journal.create(directory, OriginalIdentity("file", file.size, null), PagePool(pageSize, maxPages))
        return Document(Buffers(original), { clock }, journal).also(documents::add)
    }

    /** The file, whose reads on the line index's thread wait until it is answered. */
    private fun stuckForTheIndex() = StallingSource(bytes(initial)) { Thread.currentThread().name == INDEX }.also(stalling::add)

    /** Builds [document]'s line index on a thread of its own until its first read of the file stalls. */
    private fun startIndex(document: Document, file: StallingSource): Thread {
        val indexing = thread(name = INDEX, isDaemon = true) { val _ = runCatching { document.buffers.original!!.buildIndex() } }
        file.awaitStall()
        return indexing
    }

    @Test
    fun `a save finishes while the line index is stuck in a read of the file, and the file closes once the read returns`() {
        val file = stuckForTheIndex()
        val document = open(file)
        val original = document.buffers.original!!
        val indexing = startIndex(document, file)
        // A replacement, which reads none of the bytes it replaces, of a page past the index's first read.
        document.replace(20L * pageSize, pageSize.toLong(), bytes("replaced\n"), 20L * pageSize)

        val save = document.beginSave()
        assertTrue(save.write())
        returnsAtOnce("finishing the save") { document.finishSave(save) }
        eventually("the file to be left open") { leftOpen.toList() == listOf(1) }
        assertFalse(file.closed)

        file.answer()
        indexing.join(5_000)
        // The scan read its first pages from the file, and the rest from where the save moved them, which hold the same bytes.
        assertEquals(initial.count { it == '\n' }.toLong(), original.index!!.newlineCount)
        eventually("the file to close") { file.closed }
        document.undo(0)
        assertEquals(initial, text(document))
    }

    @Test
    fun `adopting a copy of the file waits for no read of the file in flight`() {
        val file = stuckForTheIndex()
        val document = open(file)
        val original = document.buffers.original!!
        val indexing = startIndex(document, file)
        val copy = document.journal!!.newCopyFile()
        Files.write(copy, bytes(initial))

        returnsAtOnce("adopting the copy") { document.adoptCopy(copy) }
        eventually("the file to be left open") { leftOpen.toList() == listOf(1) }

        file.answer()
        indexing.join(5_000)
        // The scan read its first pages from the file, and the rest from the copy, which holds the same bytes.
        assertEquals(initial.count { it == '\n' }.toLong(), original.index!!.newlineCount)
        eventually("the file to close") { file.closed }
    }

    @Test
    fun `closing a document whose line index is stuck in a read of its file waits for nothing, and the file closes once the read returns`() {
        val file = stuckForTheIndex()
        val document = open(file)
        val indexing = startIndex(document, file)

        returnsAtOnce("closing the document") { document.close() }
        assertEquals(listOf(1), leftOpen.toList())
        assertFalse("the journal is deleted", Files.exists(directory))
        assertFalse(file.closed)

        file.answer()
        indexing.join(5_000)
        eventually("the file to close") { file.closed }
    }

    @Test
    fun `cancelling a save waits for no append to the archive in flight`() {
        val document = open(MemorySource(bytes(initial)))
        document.replace(0, pageSize.toLong(), bytes("replaced\n"), 0)
        val save = document.beginSave()
        val archive = document.journal!!.archive
        val appending = CountDownLatch(1)
        val appended = CountDownLatch(1)
        // Holds the archive as an append does.
        thread(isDaemon = true) {
            synchronized(archive) {
                appending.countDown()
                appended.await()
            }
        }
        appending.await()
        try {
            returnsAtOnce("cancelling the save") { document.cancelSave(save) }
        } finally {
            appended.countDown()
        }
        assertFalse("the save, once cancelled, writes nothing", save.write())
    }

    @Test
    fun `a save cancelled after it appended to the archive never touches it again, and the next save writes it afresh`() {
        // Five pages, of which the second and fourth are replaced, so that only writing the archive reads them.
        val five = "abcde".map { it.toString().repeat(pageSize) }.joinToString("")
        val file = StallingSource(bytes(five)) { Thread.currentThread().name == ABANDONED && it == 3L * pageSize }.also(stalling::add)
        val document = open(file)
        clock += 5000
        document.replace(3L * pageSize, pageSize.toLong(), bytes("D"), 3L * pageSize)
        clock += 5000
        document.replace(1L * pageSize, pageSize.toLong(), bytes("B"), 1L * pageSize)
        val archive = document.journal!!.archive

        val abandoned = document.beginSave()
        var abandonedWrote: Boolean? = null
        val writer = thread(name = ABANDONED, isDaemon = true) { abandonedWrote = abandoned.write() }
        file.awaitStall()
        assertEquals("the second page is in the archive", pageSize.toLong(), archive.size)
        returnsAtOnce("cancelling the save") { document.cancelSave(abandoned) }

        val later = document.beginSave()
        assertTrue(later.write())
        assertEquals("the archive holds the later save's bytes alone", 2L * pageSize, archive.size)
        document.finishSave(later)
        document.journal!!.flush()
        // The abandoned write's read returns once the later save has written the archive.
        file.answer()
        writer.join(5_000)
        assertEquals(false, abandonedWrote)
        assertEquals(2L * pageSize, archive.size)
        assertFalse(Files.exists(abandoned.file))

        // Replaying reads the replaced pages from the archive, where no page cache holds them.
        val copy = Files.createDirectory(root.resolve("copy"))
        Files.list(directory).use { it.toList() }.forEach { Files.copy(it, copy.resolve(it.fileName)) }
        val recovered =
            Journal.recover(copy, PagePool(pageSize, maxPages)) {
                fail("The file was read")
                error("")
            }.also(documents::add)
        recovered.undo(0)
        recovered.undo(0)
        assertEquals(five, text(recovered))
    }

    private companion object {
        const val INDEX = "index"
        const val ABANDONED = "abandoned"
    }
}
