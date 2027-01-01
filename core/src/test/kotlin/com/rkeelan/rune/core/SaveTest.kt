package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** What [Save.write] forces to storage, and when. */
class SaveTest {
    private val root: Path = Files.createTempDirectory("save-test")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    /** A document opened from a file holding [text], with a journal. */
    private fun open(text: String): Document {
        val file = root.resolve("user.txt")
        Files.write(file, bytes(text))
        val source = FileChannelByteSource.open(file).also { sources.add(it) }
        val identity = OriginalIdentity(file.toUri().toString(), Files.size(file), Files.getLastModifiedTime(file).toMillis())
        val journal = Journal.create(root.resolve("journal"), identity, PagePool(pageSize, maxPages)) { path ->
            FileChannelByteSource.open(path).also { sources.add(it) }
        }
        return Document(Buffers(OriginalBuffer(PageCache(source, pageSize, maxPages))), journal = journal).also { documents.add(it) }
    }

    private fun write(document: Document, forceStep: Long = Save.FORCE_STEP): Save {
        val save = document.beginSave()
        save.forceStep = forceStep
        assertTrue(save.write())
        document.finishSave(save)
        return save
    }

    @Test
    fun aLargeFileIsForcedInStepsAsItIsWritten() {
        val document = open("")
        val text = ByteArray((3.5 * (1 shl 20)).toInt()) { (it % 26 + 'a'.code).toByte() }
        document.replace(0, 0, text, 0)

        val save = write(document, forceStep = 1L shl 20)

        // After each whole megabyte but the last part, which the force that ends the write covers.
        assertEquals(3, save.timings!!.forcedInSteps)
        assertArrayEquals(text, Files.readAllBytes(save.file))
    }

    @Test
    fun aFileNoLargerThanAStepIsForcedOnlyAtTheEnd() {
        val document = open("start")
        document.replace(5, 0, bytes(" one"), 5)

        val save = write(document)

        assertEquals(0, save.timings!!.forcedInSteps)
        assertEquals("start one", String(Files.readAllBytes(save.file), Charsets.ISO_8859_1))
    }

    @Test
    fun theArchiveIsForcedOnlyWhenTheSaveAppendsToIt() {
        val document = open("start")
        document.replace(5, 0, bytes(" one"), 5)
        val added = write(document)
        assertFalse("nothing of the original was deleted", added.timings!!.archiveForced)

        document.replace(0, 6, ByteArray(0), 9)
        val deleted = write(document)
        assertTrue(deleted.timings!!.archiveForced)
        assertEquals("one", String(Files.readAllBytes(deleted.file), Charsets.ISO_8859_1))
    }
}
