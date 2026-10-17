package com.rkeelan.rune.editor

/**
 * Where the editor is in a document, kept with the document so that the editor returns there: the scroll [anchor], the selection
 * from [selectionStart] to [selectionEnd] (the end that moves, and the cursor when the two are equal), and [jump], an offset to
 * show at the top whose line the editor has yet to find, as for a file opened at an offset.
 */
data class EditorPosition(val anchor: ScrollAnchor, val selectionStart: Long, val selectionEnd: Long, val jump: Long? = null) {
    /** This position moved to show [offset], with the cursor there. */
    fun jumpingTo(offset: Long) = copy(selectionStart = offset, selectionEnd = offset, jump = offset)

    companion object {
        /** The start of the document, or [offset] with the cursor there. */
        fun at(offset: Long) = EditorPosition(ScrollAnchor(0), offset, offset, jump = offset.takeIf { it > 0 })
    }
}
