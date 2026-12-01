package com.rkeelan.rune.editor

import android.os.Bundle
import android.text.Editable
import android.text.Selection
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute
import com.rkeelan.rune.core.LineBreaks

/** Logs every call the keyboard makes, when enabled with `adb shell setprop log.tag.RuneIC DEBUG`. */
internal const val TAG_IC = "RuneIC"

/**
 * The keyboard's view of the document: [editable] holds the window of text around the cursor, and BaseInputConnection does the
 * composing-span bookkeeping on it. The editor mirrors each change to the window into the document. While the editor shows no
 * document, calls that would change the text are refused, and the window is left as it was.
 */
internal class EditorInputConnection(private val editor: EditorView, private val editable: Editable) : BaseInputConnection(editor, true) {
    private var batchDepth = 0

    // How deep the calls being applied are: BaseInputConnection makes calls of its own, as replaceText does of setSelection, which
    // are part of the keyboard's call.
    private var callDepth = 0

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
        val refused = editor.readOnly
        editor.onKeyboardCall(op, stale, refused)
        if (refused) return false
        if (callDepth++ == 0) editor.onKeyboardCallStarted()
        val result =
            try {
                block()
            } finally {
                if (--callDepth == 0) editor.onKeyboardCallFinished()
            }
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
     * Whether [text] is Enter, as Gboard sends it, and the editor took the snippet chip's first offer, or continued a Markdown list
     * item or quote, for it; or a tab, as a keyboard with a Tab key may send it, and the editor nested a list item for it.
     */
    private fun handledEnterOrTab(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (newCursorPosition != 1 || stale()) return false
        return when (text?.toString()) {
            "\n" -> editor.insertFirstSnippet() || editor.continueList()
            "\t" -> editor.indentList(outdent = false)
            else -> false
        }
    }

    /**
     * [text] with its line breaks, LF or CR LF, taking the document's ending, as Enter and Paste give them. Gboard sends Enter, and a
     * paste from its own clipboard, as text it commits.
     */
    private fun typed(text: CharSequence): CharSequence = if (text.indexOf('\n') < 0) text else editor.withLineBreaks(text.toString()).first

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean = edit("commitText", { "${quote(text)} $newCursorPosition" }) {
        handledEnterOrTab(text, newCursorPosition) || super.commitText(text?.let(::typed), newCursorPosition)
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("commitText", { "${quote(text)} $newCursorPosition" }) {
            handledEnterOrTab(text, newCursorPosition) || super.commitText(typed(text), newCursorPosition, textAttribute)
        }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
        edit("setComposingText", { "${quote(text)} $newCursorPosition" }) { super.setComposingText(text, newCursorPosition) }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("setComposingText", { "${quote(text)} $newCursorPosition" }) { super.setComposingText(text, newCursorPosition, textAttribute) }

    override fun finishComposingText(): Boolean = edit("finishComposingText", { "" }) { super.finishComposingText() }

    // A CR LF is one line break, so the calls below that address the text by position keep each one whole: a deletion or a
    // replacement takes both of its bytes or neither, and the selection and the composing text never start or end between them.

    /**
     * Whether a deletion of [beforeLength] before the cursor and [afterLength] after it is Backspace, as a keyboard may send it, and
     * the editor outdented a Markdown list item or quoted line for it.
     */
    private fun outdentedList(beforeLength: Int, afterLength: Int): Boolean = beforeLength == 1 && afterLength == 0 && !stale() && editor.outdentList()

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = edit("deleteSurroundingText", { "$beforeLength $afterLength" }) {
        if (outdentedList(beforeLength, afterLength)) return@edit true
        val (a, b) = surrounded()
        super.deleteSurroundingText(wholeBefore(a, beforeLength) { it }, wholeAfter(b, afterLength) { it })
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        edit("deleteSurroundingTextInCodePoints", { "$beforeLength $afterLength" }) {
            if (outdentedList(beforeLength, afterLength)) return@edit true
            val (a, b) = surrounded()
            val before = wholeBefore(a, beforeLength) { n -> codePointsBack(a, n) }
            val after = wholeAfter(b, afterLength) { n -> codePointsOn(b, n) }
            super.deleteSurroundingTextInCodePoints(before, after)
        }

    /** What deleteSurroundingText deletes around, as BaseInputConnection finds it: the selection, widened to any composing text. */
    private fun surrounded(): Pair<Int, Int> {
        var a = minOf(Selection.getSelectionStart(editable), Selection.getSelectionEnd(editable))
        var b = maxOf(Selection.getSelectionStart(editable), Selection.getSelectionEnd(editable))
        val ca = getComposingSpanStart(editable)
        val cb = getComposingSpanEnd(editable)
        if (ca != -1 && cb != -1) {
            a = minOf(a, ca, cb)
            b = maxOf(b, ca, cb)
        }
        return a to b
    }

    /** [length], or one more if deleting [length] before [a] would take the LF of a CR LF and leave its CR; [chars] counts [length] in chars. */
    private inline fun wholeBefore(a: Int, length: Int, chars: (Int) -> Int): Int =
        if (length > 0 && a >= 0 && LineBreaks.splits(editable, maxOf(0, a - chars(length)))) length + 1 else length

    /** [length], or one more if deleting [length] after [b] would take the CR of a CR LF and leave its LF; [chars] counts [length] in chars. */
    private inline fun wholeAfter(b: Int, length: Int, chars: (Int) -> Int): Int =
        if (length > 0 && b >= 0 && LineBreaks.splits(editable, minOf(editable.length, b + chars(length)))) length + 1 else length

    /** How many chars the [n] code points before [index] take. */
    private fun codePointsBack(index: Int, n: Int): Int {
        var i = index
        repeat(n) { if (i > 0) i -= if (i >= 2 && editable[i - 1].isLowSurrogate() && editable[i - 2].isHighSurrogate()) 2 else 1 }
        return index - i
    }

    /** How many chars the [n] code points after [index] take. */
    private fun codePointsOn(index: Int, n: Int): Int {
        var i = index
        repeat(n) {
            if (i < editable.length) i += if (i + 1 < editable.length && editable[i].isHighSurrogate() && editable[i + 1].isLowSurrogate()) 2 else 1
        }
        return i - index
    }

    /**
     * Moves the selection. An end that would fall between a CR and its LF goes on past the LF if it came from before it, as a step
     * of Gboard's spacebar swipe to the right does, and otherwise back before the CR.
     */
    override fun setSelection(start: Int, end: Int): Boolean = edit("setSelection", { "$start $end" }) {
        val from = Selection.getSelectionStart(editable)
        val to = Selection.getSelectionEnd(editable)
        super.setSelection(LineBreaks.stepped(editable, start, from), LineBreaks.stepped(editable, end, to))
    }

    override fun setComposingRegion(start: Int, end: Int): Boolean = edit("setComposingRegion", { "$start $end" }) {
        val (from, to) = LineBreaks.widened(editable, start, end)
        super.setComposingRegion(from, to)
    }

    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
        edit("replaceText", { "$start $end ${quote(text)} $newCursorPosition" }) {
            val (from, to) = LineBreaks.widened(editable, start, end)
            super.replaceText(from, to, typed(text), newCursorPosition, textAttribute)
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
