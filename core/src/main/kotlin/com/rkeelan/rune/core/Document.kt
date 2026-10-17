package com.rkeelan.rune.core

/**
 * An editable document: the current [PieceTree] version and the undo and redo stacks of earlier and later versions. Undo and redo
 * step between whole versions, which share structure, so neither needs inverse edits. Not thread-safe: edit from one thread.
 */
class Document(val buffers: Buffers) {
    /** A version and the cursor to restore with it. */
    class State(val tree: PieceTree, val cursor: Long)

    var tree: PieceTree = PieceTree(buffers)
        private set

    /** Incremented by every change to [tree], so that views can tell when to redraw. */
    var revision = 0L
        private set

    private val undoStack = ArrayList<State>()
    private val redoStack = ArrayList<State>()

    // The previous edit, for merging a run of typing into one undo step.
    private var lastEditStart = -1L
    private var lastEditEnd = -1L
    private var lastEditTime = 0L

    val length: Long get() = tree.length
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /**
     * Replaces [length] bytes at [offset] with [bytes]. A run of edits, each touching the span of the previous ones, less than
     * [MERGE_MILLIS] apart and inserting no newline, is undone in one step.
     */
    fun replace(offset: Long, length: Long, bytes: ByteArray, cursorBefore: Long, now: Long = System.currentTimeMillis()) {
        val merges =
            undoStack.isNotEmpty() &&
                now - lastEditTime < MERGE_MILLIS &&
                offset <= lastEditEnd &&
                offset + length >= lastEditStart &&
                bytes.none { it == '\n'.code.toByte() }
        if (!merges) undoStack.add(State(tree, cursorBefore))
        redoStack.clear()
        tree = tree.replace(offset, length, bytes)
        revision++
        lastEditStart = if (merges) minOf(lastEditStart, offset) else offset
        lastEditEnd = offset + bytes.size
        lastEditTime = now
    }

    /** Returns to the previous version and returns the cursor to restore, or null if there is nothing to undo. */
    fun undo(cursorNow: Long): Long? = step(undoStack, redoStack, cursorNow)

    fun redo(cursorNow: Long): Long? = step(redoStack, undoStack, cursorNow)

    private fun step(from: ArrayList<State>, to: ArrayList<State>, cursorNow: Long): Long? {
        val state = from.removeLastOrNull() ?: return null
        to.add(State(tree, cursorNow))
        // Versions made before the line index was built lack line counts; filling them in is cheap once it exists.
        tree = state.tree.withLineCounts()
        revision++
        lastEditTime = 0
        return state.cursor
    }

    /** Fills in line counts once the original file's line index is built. */
    fun onLineIndexReady() {
        val filled = tree.withLineCounts()
        if (filled !== tree) {
            tree = filled
            revision++
        }
    }

    companion object {
        const val MERGE_MILLIS = 2000L
    }
}
