package com.rkeelan.rune.editor

import android.os.Bundle
import android.text.Editable
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute

/** Logs every call the keyboard makes, when enabled with `adb shell setprop log.tag.RuneIC DEBUG`. */
internal const val TAG_IC = "RuneIC"

/**
 * The keyboard's view of the document: [editable] holds the window of text around the cursor, and BaseInputConnection does the
 * composing-span bookkeeping on it. The editor mirrors each change to the window into the document. While the editor shows no
 * document, calls that would change the text are refused, and the window is left as it was.
 */
internal class EditorInputConnection(private val editor: EditorView, private val editable: Editable) : BaseInputConnection(editor, true) {
    private var batchDepth = 0

    override fun getEditable(): Editable = editable

    private inline fun log(message: () -> String) {
        if (Log.isLoggable(TAG_IC, Log.DEBUG)) Log.d(TAG_IC, message())
    }

    private fun quote(text: CharSequence?) = text?.toString()?.replace("\n", "\\n")?.let { "\"$it\"" } ?: "null"

    /** Whether this connection's window has been replaced by a newer one, which a call still in flight may reach. */
    private fun stale() = editable !== editor.imeEditable

    /** Runs a call that may change the window, and tells the editor once no batch edit is open. */
    private inline fun edit(op: String, crossinline detail: () -> String, block: () -> Boolean): Boolean {
        val stale = stale()
        log { "$op ${detail()}${if (stale) " STALE" else ""}" }
        editor.onKeyboardCall(op)
        if (editor.readOnly) return false
        val result = block()
        if (batchDepth == 0 && !stale) editor.onImeEditsDone()
        return result
    }

    override fun beginBatchEdit(): Boolean {
        batchDepth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batchDepth > 0) batchDepth--
        if (batchDepth == 0 && !stale()) editor.onImeEditsDone()
        return batchDepth > 0
    }

    /**
     * Whether [text] is Enter, as Gboard sends it, and the editor continued a Markdown list item or quote for it, or a tab, as a
     * keyboard with a Tab key may send it, and the editor nested a list item for it.
     */
    private fun continuedList(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (newCursorPosition != 1 || stale()) return false
        return when (text?.toString()) {
            "\n" -> editor.continueList()
            "\t" -> editor.indentList(outdent = false)
            else -> false
        }
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean = edit("commitText", { "${quote(text)} $newCursorPosition" }) {
        continuedList(text, newCursorPosition) || super.commitText(text, newCursorPosition)
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("commitText", { "${quote(text)} $newCursorPosition" }) {
            continuedList(text, newCursorPosition) || super.commitText(text, newCursorPosition, textAttribute)
        }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        edit("setComposingText", { "${quote(text)} $newCursorPosition" }) { super.setComposingText(text, newCursorPosition) }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("setComposingText", { "${quote(text)} $newCursorPosition" }) { super.setComposingText(text, newCursorPosition, textAttribute) }

    override fun setComposingRegion(start: Int, end: Int): Boolean = edit("setComposingRegion", { "$start $end" }) { super.setComposingRegion(start, end) }

    override fun finishComposingText(): Boolean = edit("finishComposingText", { "" }) { super.finishComposingText() }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        edit("deleteSurroundingText", { "$beforeLength $afterLength" }) { super.deleteSurroundingText(beforeLength, afterLength) }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit("deleteSurroundingTextInCodePoints", { "$beforeLength $afterLength" }) {
            super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

    override fun setSelection(start: Int, end: Int): Boolean = edit("setSelection", { "$start $end" }) { super.setSelection(start, end) }

    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("replaceText", { "$start $end ${quote(text)} $newCursorPosition" }) {
            super.replaceText(start, end, text, newCursorPosition, textAttribute)
        }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        log { "sendKeyEvent ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action}" }
        if (event.action == KeyEvent.ACTION_DOWN) editor.onKeyboardCall("key ${KeyEvent.keyCodeToString(event.keyCode)}")
        return super.sendKeyEvent(event)
    }

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
        if (flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0 && request != null) editor.extractedTextToken = request.token
        return editor.extractedText()
    }

    override fun performContextMenuAction(id: Int): Boolean = editor.performContextMenuAction(id)

    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = editor.requestCursorUpdates(cursorUpdateMode)

    override fun requestCursorUpdates(cursorUpdateMode: Int, cursorUpdateFilter: Int): Boolean = editor.requestCursorUpdates(cursorUpdateMode)

    override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false
}
