package com.rkeelan.rune.editor

import androidx.compose.ui.text.input.TextFieldValue

/**
 * Manages undo/redo operations for the text editor.
 * Uses a command stack with batching for efficient operation.
 */
class UndoManager(
    private val maxStackSize: Int = 100,
    private val batchDelayMs: Long = 500
) {
    private val undoStack = ArrayDeque<TextFieldValue>()
    private val redoStack = ArrayDeque<TextFieldValue>()

    private var lastChangeTime = 0L
    private var pendingState: TextFieldValue? = null

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /**
     * Records a state change, batching rapid changes together.
     */
    fun recordChange(oldState: TextFieldValue, newState: TextFieldValue) {
        val currentTime = System.currentTimeMillis()

        // If this is a rapid change (typing), batch it
        if (currentTime - lastChangeTime < batchDelayMs && pendingState != null) {
            // Don't push to stack yet, just update pending
            pendingState = newState
        } else {
            // Flush any pending state first
            flushPending()

            // Start a new batch
            undoStack.addLast(oldState)
            trimStack(undoStack)
            pendingState = newState
        }

        // Clear redo stack on new changes
        redoStack.clear()
        lastChangeTime = currentTime
    }

    /**
     * Force flush any pending batched changes.
     */
    fun flushPending() {
        pendingState = null
    }

    /**
     * Performs an undo operation.
     * @return The state to restore, or null if nothing to undo.
     */
    fun undo(currentState: TextFieldValue): TextFieldValue? {
        flushPending()
        if (undoStack.isEmpty()) return null

        val stateToRestore = undoStack.removeLast()
        redoStack.addLast(currentState)
        trimStack(redoStack)

        return stateToRestore
    }

    /**
     * Performs a redo operation.
     * @return The state to restore, or null if nothing to redo.
     */
    fun redo(currentState: TextFieldValue): TextFieldValue? {
        if (redoStack.isEmpty()) return null

        val stateToRestore = redoStack.removeLast()
        undoStack.addLast(currentState)
        trimStack(undoStack)

        return stateToRestore
    }

    /**
     * Clears all undo/redo history.
     */
    fun clear() {
        undoStack.clear()
        redoStack.clear()
        pendingState = null
        lastChangeTime = 0
    }

    private fun trimStack(stack: ArrayDeque<TextFieldValue>) {
        while (stack.size > maxStackSize) {
            stack.removeFirst()
        }
    }
}
