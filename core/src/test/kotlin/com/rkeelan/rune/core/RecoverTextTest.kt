package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random

/**
 * Recovering the text typed into a document from its journal alone, without the file or the journal's originals: through undos,
 * redos, deletions, saves, and a copy of the file, from a log with a torn tail, and with an add buffer shorter than the log needs.
 */
class RecoverTextTest {
    private val root: Path = Files.createTempDirectory("recover-text-test")
    private val file: Path = root.resolve("user.txt")
    private val directory: Path = root.resolve("journal")
    private val documents = ArrayList<Document>()
    private val sources = ArrayList<ByteSource>()
    private var clock = 0L

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.abandon() } }
        sources.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private val pageSize = 64
    private val maxPages = 4

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun identity(path: Path) = OriginalIdentity(path.toUri().toString(), Files.size(path), Files.getLastModifiedTime(path).toMillis())

    private fun open(initial: String): Document {
        Files.write(file, bytes(initial))
        val journal = Journal.create(directory, identity(file), PagePool(pageSize, maxPages))
        val source = FileChannelByteSource.open(file).also(sources::add)
        return Document(Buffers(OriginalBuffer(PageCache(source, pageSize, maxPages))), { clock }, journal).also(documents::add)
    }

    /**
     * A version of the document as text, and for each byte whether it was typed, as against read from the file. The runs of typed
     * bytes are what recovering the text should find.
     */
    private class Version(val text: String, val typed: List<Boolean>) {
        fun replace(offset: Int, length: Int, insert: String) = Version(
            text.substring(0, offset) + insert + text.substring(offset + length),
            typed.subList(0, offset) + List(insert.length) { true } + typed.subList(offset + length, typed.size),
        )

        /** The runs of typed text, each its offset and text. */
        fun insertions(): List<Pair<Long, String>> {
            val runs = ArrayList<Pair<Long, String>>()
            var i = 0
            while (i < text.length) {
                if (!typed[i]) {
                    i++
                    continue
                }
                val start = i
                while (i < text.length && typed[i]) i++
                runs += start.toLong() to text.substring(start, i)
            }
            return runs
        }
    }

    /** The document's versions as its undo and redo stacks hold them. */
    private class Model(initial: String) {
        val undo = ArrayList<Version>()
        val redo = ArrayList<Version>()
        var current = Version(initial, List(initial.length) { false })
    }

    private fun undoDepth(document: Document): Int {
        val field = Document::class.java.getDeclaredField("undoStack")
        field.isAccessible = true
        return (field.get(document) as List<*>).size
    }

    private fun randomStep(random: Random, document: Document, model: Model) {
        clock += random.nextLong(1500)
        when (random.nextInt(10)) {
            in 0..6 -> {
                val offset = random.nextInt(model.current.text.length + 1)
                val length = minOf(random.nextInt(6), model.current.text.length - offset)
                val insert = if (random.nextInt(3) == 0) "" else String(CharArray(random.nextInt(1, 8)) { "abc `\n"[random.nextInt(6)] })
                val depth = undoDepth(document)
                val before = model.current
                document.replace(offset.toLong(), length.toLong(), bytes(insert), offset.toLong(), clock)
                model.current = before.replace(offset, length, insert)
                if (undoDepth(document) > depth) model.undo.add(before)
                model.redo.clear()
            }

            in 7..8 -> if (document.undo(0) != null) {
                model.redo.add(model.current)
                model.current = model.undo.removeAt(model.undo.size - 1)
            }

            else -> if (document.redo(0) != null) {
                model.undo.add(model.current)
                model.current = model.redo.removeAt(model.redo.size - 1)
            }
        }
    }

    /** The text found, run by run. */
    private fun found(text: RecoveredText): List<Pair<Long, String>> = text.insertions.map { insertion ->
        val out = ByteArrayOutputStream()
        text.write(insertion, out)
        insertion.offset to out.toString(Charsets.ISO_8859_1)
    }

    /** Recovers the text from a copy of [directory], with every original in it gone. */
    private fun recoverWithoutOriginals(): RecoveredText {
        val copy = Files.createTempDirectory(root, "copy")
        Files.list(directory).use { it.toList() }
            .filterNot { it.fileName.toString().startsWith("original-") }
            .forEach { Files.copy(it, copy.resolve(it.fileName)) }
        return Journal.recoverText(copy)
    }

    @Test
    fun theTextTypedSurvivesUndoRedoDeletionsSavesAndACopyWithoutTheFile() {
        val random = Random(23)
        val initial = String(CharArray(400) { "xyz \n"[random.nextInt(5)] })
        val document = open(initial)
        val journal = document.journal!!
        val model = Model(initial)
        repeat(60) { randomStep(random, document, model) }
        // A copy of the file becomes the original, as opening one does, with edits recorded before and after it.
        val copy = journal.newCopyFile()
        Files.copy(file, copy)
        document.adoptCopy(copy)
        repeat(300) { step ->
            if (step % 75 == 74) {
                val save = document.beginSave()
                assertTrue(save.write())
                document.finishSave(save)
                journal.flush()
                document.markSaved(save, identity(file))
            } else {
                randomStep(random, document, model)
            }
        }
        journal.flush()
        // The file no longer holds what the journal began with.
        Files.write(file, bytes("changed"))

        val text = recoverWithoutOriginals()
        assertTrue(text.complete)
        assertEquals(model.current.text.length.toLong(), text.length)
        assertEquals(initial.length.toLong(), text.identity.size)
        assertTrue("the test types text", model.current.insertions().isNotEmpty())
        assertEquals(model.current.insertions(), found(text))
        assertTrue("the journal is unchanged", Journal.exists(directory))
    }

    @Test
    fun aTornLogGivesTheTextAsItWasAtTheLastWholeRecord() {
        val random = Random(41)
        val document = open("start\n")
        val journal = document.journal!!
        val model = Model("start\n")
        journal.flush()
        val flushed = ArrayList<Pair<Long, Version>>()
        flushed += Files.size(directory.resolve("log")) to model.current
        repeat(40) {
            randomStep(random, document, model)
            journal.flush()
            flushed += Files.size(directory.resolve("log")) to model.current
        }
        repeat(30) {
            val cut = random.nextLong(flushed.first().first, flushed.last().first + 1)
            val torn = Files.createTempDirectory(root, "torn")
            Files.list(directory).use { it.toList() }.forEach { Files.copy(it, torn.resolve(it.fileName)) }
            FileChannel.open(torn.resolve("log"), StandardOpenOption.WRITE).use { it.truncate(cut) }
            val expected = flushed.last { it.first <= cut }.second
            assertEquals("cut at $cut", expected.insertions(), found(Journal.recoverText(torn)))
        }
    }

    @Test
    fun anAddBufferShorterThanTheLogNeedsDropsTheEditsThatNeedIt() {
        val document = open("start")
        clock += 5000
        document.replace(5, 0, bytes(" one"), 5, clock)
        clock += 5000
        document.replace(9, 0, bytes(" two"), 9, clock)
        clock += 5000
        document.replace(0, 1, bytes(""), 1, clock)
        document.journal!!.flush()
        FileChannel.open(directory.resolve("add"), StandardOpenOption.WRITE).use { it.truncate(6) }

        val text = Journal.recoverText(directory)
        assertEquals(listOf(5L to " one"), found(text))
        assertEquals(9L, text.length)
    }

    @Test
    fun aLogThatIsNotAJournalIsRefused() {
        open("start").journal!!.flush()
        FileChannel.open(directory.resolve("log"), StandardOpenOption.WRITE).use { it.truncate(10) }
        assertThrows(JournalException::class.java) { Journal.recoverText(directory) }
    }

    @Test
    fun aMarkdownFileHeadsEachRunWithItsOffsetAndFencesItBeyondAnyBackticksItHolds() {
        val document = open("hello world\n")
        clock += 5000
        document.replace(5, 0, bytes(" ```big```"), 5, clock)
        clock += 5000
        document.replace(document.length, 0, bytes("end"), document.length, clock)
        document.journal!!.flush()

        for (name in listOf("recovered.md", "recovered.mdx")) {
            val markdown = root.resolve(name)
            Journal.recoverText(directory).write(markdown, "notes.md")
            val written = String(Files.readAllBytes(markdown), Charsets.UTF_8)
            assertTrue(written, written.startsWith("# Edits to notes.md that could not be put back\n"))
            assertTrue(written, written.contains("which held 25 bytes."))
            assertTrue(written, written.contains("\n## At byte 5\n\n````\n ```big```\n````\n"))
            assertTrue(written, written.contains("\n## At byte 22\n\n```\nend\n```\n"))
            assertFalse("no partial file is left", Files.exists(root.resolve("$name.partial")))
        }
    }

    @Test
    fun anyOtherFilePutsALineBeforeEachRunWithMoreDashesThanTheTextHolds() {
        val document = open("hello world\n")
        clock += 5000
        document.replace(0, 0, bytes("AB"), 0, clock)
        clock += 5000
        document.replace(document.length, 0, bytes("x-----y"), document.length, clock)
        document.journal!!.flush()

        val plain = root.resolve("recovered.log")
        Journal.recoverText(directory).write(plain, "app.log")
        assertEquals(
            "Edits to app.log that could not be put back\n\n" +
                "Rune could not put back the edits made to app.log, so this is the text typed into it that its document still held when " +
                "Rune last wrote the edits down. Each run of text follows a line giving its byte offset in that document, which held 21 " +
                "bytes. The rest of the document was app.log as Rune had last read it, which held 12 bytes.\n\n" +
                "------ At byte 0 of 21 ------\nAB\n" +
                "------ At byte 14 of 21 ------\nx-----y\n",
            String(Files.readAllBytes(plain), Charsets.UTF_8),
        )
    }

    @Test
    fun anEditThatDoesNotFitEndsTheReplayAndTheTextSaysLaterEditsAreMissing() {
        val document = open("hello\n")
        clock += 5000
        document.replace(0, 0, bytes("A"), 0, clock)
        // A record that names an offset beyond the document's end, which only damage its checksum missed could leave.
        document.journal!!.recordEdit(1000, 0, 0, 1, 0, true)
        clock += 5000
        document.replace(1, 0, bytes("B"), 1, clock)
        document.journal!!.flush()

        val text = Journal.recoverText(directory)
        assertFalse(text.complete)
        assertEquals(listOf(0L to "A"), found(text))
        val plain = root.resolve("recovered.txt")
        text.write(plain, "notes")
        val written = String(Files.readAllBytes(plain), Charsets.UTF_8)
        val note = "bytes.\n\nPart of the record of the edits was damaged, so the edits made after it are missing.\n\n--- At byte 0 of 7 ---\nA\n"
        assertTrue(written, written.contains(note))
    }
}
