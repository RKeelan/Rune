package com.rkeelan.rune.prototype

import android.os.Bundle
import android.text.Editable
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute

internal const val TAG_IC = "RuneIC"

/**
 * The IME's view of the document: [editable] holds the window of text around the cursor, and BaseInputConnection does the
 * composing-span bookkeeping on it. The editor mirrors each change to the window into the document. Every call is logged, so that
 * what Gboard does can be read from logcat.
 */
internal class EditorInputConnection(private val editor: EditorView, private val editable: Editable) : BaseInputConnection(editor, true) {
    private var batchDepth = 0

    override fun getEditable(): Editable = editable

    private fun log(message: String) = Log.d(TAG_IC, message)

    private fun quote(text: CharSequence?) = text?.toString()?.replace("\n", "\\n")?.let { "\"$it\"" } ?: "null"

    private fun stale() = editable !== editor.imeEditable

    /** Runs a call that may change the window, and tells the editor once no batch edit is open. */
    private inline fun <T> edit(op: String, detail: String, block: () -> T): T {
        val stale = stale()
        log("$op $detail${if (stale) " STALE" else ""}")
        editor.markInput(op)
        val result = block()
        if (batchDepth == 0 && !stale) editor.onImeEditsDone()
        return result
    }

    override fun beginBatchEdit(): Boolean {
        batchDepth++
        log("beginBatchEdit depth=$batchDepth")
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batchDepth > 0) batchDepth--
        log("endBatchEdit depth=$batchDepth")
        if (batchDepth == 0 && !stale()) editor.onImeEditsDone()
        return batchDepth > 0
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
        edit("commitText", "${quote(text)} $newCursorPosition") { super.commitText(text, newCursorPosition) }

    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("commitText", "${quote(text)} $newCursorPosition attr") { super.commitText(text, newCursorPosition, textAttribute) }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        edit("setComposingText", "${quote(text)} $newCursorPosition") { super.setComposingText(text, newCursorPosition) }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("setComposingText", "${quote(text)} $newCursorPosition attr") {
            super.setComposingText(text, newCursorPosition, textAttribute)
        }

    override fun setComposingRegion(start: Int, end: Int): Boolean = edit("setComposingRegion", "$start $end") { super.setComposingRegion(start, end) }

    override fun finishComposingText(): Boolean = edit("finishComposingText", "") { super.finishComposingText() }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        edit("deleteSurroundingText", "$beforeLength $afterLength") { super.deleteSurroundingText(beforeLength, afterLength) }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit("deleteSurroundingTextInCodePoints", "$beforeLength $afterLength") {
            super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

    override fun setSelection(start: Int, end: Int): Boolean = edit("setSelection", "$start $end") { super.setSelection(start, end) }

    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("replaceText", "$start $end ${quote(text)} $newCursorPosition") {
            super.replaceText(start, end, text, newCursorPosition, textAttribute)
        }

    override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean {
        log("commitCorrection $correctionInfo")
        return super.commitCorrection(correctionInfo)
    }

    override fun commitCompletion(text: CompletionInfo?): Boolean {
        log("commitCompletion $text")
        return super.commitCompletion(text)
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        log("sendKeyEvent ${KeyEvent.keyCodeToString(event.keyCode)} action=${event.action} meta=${event.metaState}")
        if (event.action == KeyEvent.ACTION_DOWN) editor.markInput("key ${KeyEvent.keyCodeToString(event.keyCode)}")
        return super.sendKeyEvent(event)
    }

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? =
        super.getTextBeforeCursor(length, flags).also { log("getTextBeforeCursor $length -> ${it?.length} chars") }

    override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? =
        super.getTextAfterCursor(length, flags).also { log("getTextAfterCursor $length -> ${it?.length} chars") }

    override fun getSelectedText(flags: Int): CharSequence? = super.getSelectedText(flags).also { log("getSelectedText -> ${it?.length}") }

    override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? =
        super.getSurroundingText(beforeLength, afterLength, flags).also {
            log("getSurroundingText $beforeLength $afterLength -> ${it?.text?.length} chars offset=${it?.offset}")
        }

    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
        val monitor = flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0
        log("getExtractedText token=${request?.token} monitor=$monitor")
        if (monitor && request != null) editor.extractedTextToken = request.token
        return editor.extractedText()
    }

    override fun getCursorCapsMode(reqModes: Int): Int = super.getCursorCapsMode(reqModes).also { log("getCursorCapsMode $reqModes -> $it") }

    override fun performEditorAction(editorAction: Int): Boolean {
        log("performEditorAction $editorAction")
        return super.performEditorAction(editorAction)
    }

    override fun performContextMenuAction(id: Int): Boolean {
        log("performContextMenuAction $id")
        return editor.performContextMenuAction(id)
    }

    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
        log("requestCursorUpdates $cursorUpdateMode (unsupported)")
        return false
    }

    override fun performPrivateCommand(action: String?, data: Bundle?): Boolean {
        log("performPrivateCommand $action")
        return false
    }

    override fun clearMetaKeyStates(states: Int): Boolean {
        log("clearMetaKeyStates $states")
        return super.clearMetaKeyStates(states)
    }

    override fun closeConnection() {
        log("closeConnection")
        super.closeConnection()
    }
}
