package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.OriginalBuffer
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree

/** A [ByteSource] over an array, for tests. */
class MemorySource(private val bytes: ByteArray) : ByteSource {
    override val size = bytes.size.toLong()

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val n = minOf(length.toLong(), size - position).toInt()
        System.arraycopy(bytes, position.toInt(), dst, offset, n)
        return n
    }

    override fun close() {}
}

fun treeOf(text: String): PieceTree = treeOf(text.toByteArray())

fun treeOf(bytes: ByteArray, pageSize: Int = PageCache.DEFAULT_PAGE_SIZE): PieceTree =
    PieceTree(Buffers(OriginalBuffer(PageCache(MemorySource(bytes), pageSize))))

/** A fixture from `src/test/resources/highlight`, with LF line endings whatever the checkout did to them. */
fun fixture(name: String): String {
    val stream = checkNotNull(MemorySource::class.java.getResourceAsStream("/highlight/$name")) { "No fixture $name" }
    return stream.use { String(it.readBytes(), Charsets.UTF_8) }.replace("\r\n", "\n")
}

/** Every line of [text], highlighted from the start. */
fun highlightAll(text: String, dialect: Dialect): List<HighlightedLine> {
    val tree = treeOf(text)
    return HighlightEngine(dialect, tree).highlight(0, Int.MAX_VALUE - 1)!!.lines
}

/** A line's spans as "TYPE text", in order. */
fun tokens(tree: PieceTree, line: HighlightedLine): List<String> {
    val bytes = tree.bytes(line.start, minOf(line.length, 1L shl 20).toInt())
    return (0 until line.spanCount).map { "${line.spanType(it)} ${String(bytes, line.spanStart(it), line.spanEnd(it) - line.spanStart(it), Charsets.UTF_8)}" }
}

/** Lexes in the background, [budget] bytes at a time, until no work remains. */
fun HighlightEngine.settle(budget: Long = Long.MAX_VALUE) {
    var more = true
    while (more) more = advance(budget)
}

fun tokens(text: String, dialect: Dialect): List<List<String>> {
    val tree = treeOf(text)
    return HighlightEngine(dialect, tree).highlight(0, Int.MAX_VALUE - 1)!!.lines.map { tokens(tree, it) }
}
