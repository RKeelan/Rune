package com.rkeelan.rune.core

import com.rkeelan.rune.core.highlight.Dialect
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.text.NumberFormat
import java.util.Locale

/**
 * The text typed into a document that the last version its journal holds still has, from [Journal.recoverText], for a journal
 * that cannot be replayed against its original. The rest of that version is the file as the journal last read it, whose
 * bytes are not needed and are not read.
 */
class RecoveredText internal constructor(
    /** The file the journal was made for, as the journal last read it: when it began, or when its edits were last put back on it. */
    val identity: OriginalIdentity,
    private val tree: PieceTree,
    /** Whether every record in the log fitted the version before it, as only damage that its checksum missed could stop. */
    val complete: Boolean,
) {
    /** A run of typed text in the last version, [length] bytes at [offset]. */
    data class Insertion(val offset: Long, val length: Long)

    /** The length of the last version. */
    val length: Long get() = tree.length

    /** The runs of typed text in the last version, in order. Text typed next to text typed earlier is one run with it. */
    val insertions: List<Insertion> =
        ArrayList<Insertion>().apply {
            tree.forEachPiece { piece, offset ->
                if (piece.buffer !== tree.buffers.add) return@forEachPiece
                val last = lastOrNull()
                if (last != null && last.offset + last.length == offset) {
                    set(size - 1, Insertion(last.offset, last.length + piece.length))
                } else {
                    add(Insertion(offset, piece.length))
                }
            }
        }

    /** Writes [insertion]'s bytes to [out]. */
    fun write(insertion: Insertion, out: OutputStream) {
        val chunk = ByteArray(minOf(CHUNK.toLong(), insertion.length).toInt())
        var done = 0L
        while (done < insertion.length) {
            val n = minOf(chunk.size.toLong(), insertion.length - done).toInt()
            tree.read(insertion.offset + done, chunk, 0, n)
            out.write(chunk, 0, n)
            done += n
        }
    }

    /**
     * Writes the text to [file], for the file named [name], laid out for [file]'s type. A Markdown or MDX file gives each run a
     * heading with its byte offset in the last version, and puts the run in a code fence longer than any run of backticks it holds.
     * Any other file puts a line before each run, giving its byte offset between runs of dashes longer than any run of dashes the
     * text holds, so that no line of the text can be taken for one. A run that does not end a line is ended with a newline, in
     * either layout. Writes another file first and moves it into place, so that [file] is never left half written.
     */
    fun write(file: Path, name: String) {
        val markdown = Dialect.forFileName(file.fileName.toString()) != null
        val partial = file.resolveSibling("${file.fileName}.partial")
        BufferedOutputStream(Files.newOutputStream(partial)).use { out ->
            if (markdown) writeMarkdown(out, name) else writePlain(out, name)
        }
        Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun writeMarkdown(out: OutputStream, name: String) {
        out.text("# Edits to $name that could not be put back\n\n")
        out.text(preamble(name, "Each run of text is headed by its byte offset in that document, which held ${count(length)} bytes."))
        for (insertion in insertions) {
            out.text("\n## At byte ${count(insertion.offset)}\n\n")
            val fence = "`".repeat(maxOf(3, longestRun(insertion, '`') + 1))
            out.text("$fence\n")
            writeLine(insertion, out)
            out.text("$fence\n")
        }
    }

    private fun writePlain(out: OutputStream, name: String) {
        out.text("Edits to $name that could not be put back\n\n")
        out.text(preamble(name, "Each run of text follows a line giving its byte offset in that document, which held ${count(length)} bytes."))
        val dashes = "-".repeat(maxOf(3, (insertions.maxOfOrNull { longestRun(it, '-') } ?: 0) + 1))
        if (insertions.isNotEmpty()) out.text("\n")
        for (insertion in insertions) {
            out.text("$dashes At byte ${count(insertion.offset)} of ${count(length)} $dashes\n")
            writeLine(insertion, out)
        }
    }

    /** The paragraphs that say what the text is, where its runs were, and whether any of it is missing. */
    private fun preamble(name: String, runs: String): String = buildString {
        append("Rune could not put back the edits made to $name, so this is the text typed into it that its document still held when ")
        append("Rune last wrote the edits down. $runs The rest of the document was $name as Rune had last read it, which held ")
        append("${count(identity.size)} bytes.\n")
        if (!complete) append("\nPart of the record of the edits was damaged, so the edits made after it are missing.\n")
        if (insertions.isEmpty()) append("\nThe document held no typed text.\n")
    }

    /** Writes [insertion], and a newline after it if it does not end with one. */
    private fun writeLine(insertion: Insertion, out: OutputStream) {
        write(insertion, out)
        if (tree.byteAt(insertion.offset + insertion.length - 1) != '\n'.code.toByte()) out.write('\n'.code)
    }

    private fun longestRun(insertion: Insertion, char: Char): Int {
        val byte = char.code.toByte()
        val chunk = ByteArray(minOf(CHUNK.toLong(), insertion.length).toInt())
        var longest = 0
        var run = 0
        var done = 0L
        while (done < insertion.length) {
            val n = minOf(chunk.size.toLong(), insertion.length - done).toInt()
            tree.read(insertion.offset + done, chunk, 0, n)
            for (i in 0 until n) {
                run = if (chunk[i] == byte) run + 1 else 0
                longest = maxOf(longest, run)
            }
            done += n
        }
        return longest
    }

    private companion object {
        const val CHUNK = 64 * 1024

        fun count(n: Long): String = NumberFormat.getIntegerInstance(Locale.ROOT).format(n)

        fun OutputStream.text(s: String) = write(s.toByteArray(Charsets.UTF_8))
    }
}
