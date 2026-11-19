package com.rkeelan.rune.documents

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.TextCount
import com.rkeelan.rune.core.WordCount

/**
 * A count of the words and characters in a version of a document, in the selection and before and after it, as the word count box
 * shows them. Each count is null until it has been made, and set on the main thread as it is. The selection is counted first, then
 * the text after it, then the text before it, each read once, and the whole document is joined from the three.
 */
@Stable
class WordCounting internal constructor(
    /** Whether anything is selected; with nothing, the text before and after the cursor are counted. */
    val hasSelection: Boolean,
) {
    var selection: TextCount? by mutableStateOf(null)
        internal set
    var before: TextCount? by mutableStateOf(null)
        internal set
    var after: TextCount? by mutableStateOf(null)
        internal set
    var file: TextCount? by mutableStateOf(null)
        internal set

    /** How much of the document has been read, from 0 to 1. */
    var fraction: Float by mutableFloatStateOf(0f)
        internal set

    /** Why the count stopped short, if it did. */
    var failed: String? by mutableStateOf(null)
        internal set

    val done: Boolean get() = file != null || failed != null

    @Volatile
    internal var cancelled = false
        private set

    /** Stops the count, which reports nothing more. */
    fun cancel() {
        cancelled = true
    }

    internal companion object {
        /** How much is read at a time, around the page cache, as saving reads. */
        const val CHUNK = 64 * 1024

        /**
         * Counts [from] until [to] of [version] in chunks, calling [progress] with the bytes read after each, and returns its count, or
         * null if [counting] has been cancelled.
         */
        fun count(version: PieceTree, from: Long, to: Long, counting: WordCounting, buffer: ByteArray, progress: (Long) -> Unit): TextCount? {
            val counter = WordCount()
            var at = from
            while (at < to) {
                if (counting.cancelled) return null
                val n = minOf(buffer.size.toLong(), to - at).toInt()
                version.readThrough(at, buffer, 0, n)
                counter.feed(buffer, 0, n)
                at += n
                progress(n.toLong())
            }
            return counter.count()
        }
    }
}
