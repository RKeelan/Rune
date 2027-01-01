package com.rkeelan.rune.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.random.Random

/** The changes a document reports for each edit, undo, and redo, and reading versions around the page cache across saves. */
class ChangeTest {
    private val root: Path = Files.createTempDirectory("change-test")
    private val documents = ArrayList<Document>()

    @After
    fun tearDown() {
        documents.forEach { val _ = runCatching { it.close() } }
        root.toFile().deleteRecursively()
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun text(tree: PieceTree) = String(tree.bytes(0, tree.length.toInt()), Charsets.ISO_8859_1)

    private fun textThrough(tree: PieceTree) = String(ByteArray(tree.length.toInt()).also { tree.readThrough(0, it, 0, it.size) }, Charsets.ISO_8859_1)

    private fun identity(path: Path) = OriginalIdentity(path.toUri().toString(), Files.size(path), Files.getLastModifiedTime(path).toMillis())

    /** Checks that [change] turns [before] into [after]: everything outside it is the same, and its lengths add up. */
    private fun assertCovers(before: String, after: String, change: Document.Change?, what: String) {
        checkNotNull(change) { "$what reported no change" }
        val offset = change.offset.toInt()
        assertEquals(what, before.length - change.removed + change.inserted, after.length.toLong())
        assertEquals(what, before.substring(0, offset), after.substring(0, offset))
        assertEquals(what, before.substring(offset + change.removed.toInt()), after.substring(offset + change.inserted.toInt()))
    }

    @Test
    fun editsUndosAndRedosReportWhatTheyChanged() {
        val random = Random(5)
        val file = root.resolve("a.txt")
        Files.write(file, bytes("hello world\n".repeat(50)))
        var clock = 0L
        val document = Document(Buffers(OriginalBuffer(PageCache(FileChannelByteSource.open(file), 64, 4))), { clock })
        documents.add(document)
        repeat(3000) { step ->
            // Short gaps group edits into undo steps of several, whose changes must cover them all.
            clock += random.nextLong(1500)
            val before = text(document.tree)
            when (random.nextInt(10)) {
                in 0..6 -> {
                    val offset = random.nextLong(before.length + 1L)
                    val length = minOf(random.nextLong(5), before.length - offset)
                    val insert = if (random.nextInt(3) == 0) "" else "ab cd\n".substring(0, random.nextInt(1, 6))
                    val change = document.replace(offset, length, bytes(insert), offset)
                    assertEquals(Document.Change(offset, length, insert.length.toLong()), change)
                    assertEquals(change, document.lastChange)
                }

                in 7..8 -> if (document.undo(0) == null) return@repeat

                else -> if (document.redo(0) == null) return@repeat
            }
            assertCovers(before, text(document.tree), document.lastChange, "step $step")
        }
    }

    @Test
    fun readThroughMatchesReadAfterOneAndSeveralSaves() {
        val random = Random(11)
        val file = root.resolve("user.txt")
        Files.write(file, bytes((0 until 400).joinToString("") { "line $it\n" }))
        val pageSize = 64
        val original = OriginalBuffer(PageCache(FileChannelByteSource.open(file), pageSize, 4))
        val journal = Journal.create(root.resolve("journal"), identity(file), PagePool(pageSize, 4))
        var clock = 0L
        val document = Document(Buffers(original), { clock }, journal)
        documents.add(document)
        for (save in 1..4) {
            repeat(30) {
                clock += 2000
                val offset = random.nextLong(document.length + 1)
                val length = minOf(random.nextLong(20), document.length - offset)
                document.replace(offset, length, bytes("edit $save.$it\n"), offset)
            }
            val s = document.beginSave()
            assertTrue(s.write())
            document.finishSave(s)
            assertEquals(Document.Change.SAME, document.lastChange)
            journal.flush()
            // The app copies the saved file over the user's, and then the user's file changes behind the document's back.
            Files.copy(s.file, file, StandardCopyOption.REPLACE_EXISTING)
            Files.write(file, bytes("changed elsewhere"))
            document.markSaved(s, identity(file))
            // Every version, back to the file as opened, reads the same around the cache as through it.
            var undone = 0
            while (true) {
                val tree = document.tree
                assertEquals("save $save, $undone undone", text(tree), textThrough(tree))
                val bytes = ByteArray(minOf(200, tree.length.toInt()))
                val at = random.nextLong(tree.length - bytes.size + 1)
                tree.readThrough(at, bytes, 0, bytes.size)
                assertArrayEquals(tree.bytes(at, bytes.size), bytes)
                if (document.undo(0) == null) break
                undone++
            }
            repeat(undone) { document.redo(0) }
        }
    }
}
