package com.rkeelan.rune.editor

import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.rkeelan.rune.documents.OpenDocument
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** Undo of the keyboard's edits returns the cursor to where it was before each, in the version that edit changed. */
@RunWith(RobolectricTestRunner::class)
class KeyboardUndoTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun editor(text: String): Pair<EditorView, OpenDocument> {
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, "test.txt", text)
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(document)
        shadowOf(Looper.getMainLooper()).idle()
        return view to document
    }

    private fun OpenDocument.text() = String(document.tree.bytes(0, document.length.toInt()), Charsets.UTF_8)

    private fun EditorView.cursor() = position().selectionEnd

    private fun EditorView.keyboard(): InputConnection = checkNotNull(onCreateInputConnection(EditorInfo()))

    @Test
    fun `undoing the second edit of a deletion either side of the cursor puts the cursor where that edit began`() {
        for (inCodePoints in listOf(false, true)) {
            // "one é" and the cursor, then "ab€cd": deleting two characters either side deletes " é", and then "ab", which is an undo
            // step of its own, since it starts a word after the space deleted before it.
            val (view, document) = editor("one éab€cd\n")
            view.moveCursorTo(6)
            if (inCodePoints) view.keyboard().deleteSurroundingTextInCodePoints(2, 2) else view.keyboard().deleteSurroundingText(2, 2)
            assertEquals("one€cd\n", document.text())
            view.undo()
            assertEquals("oneab€cd\n", document.text())
            // Byte 6 was the cursor before the call, and is in the middle of the € in this version.
            assertEquals("in code points: $inCodePoints", 3L, view.cursor())
            view.undo()
            assertEquals("one éab€cd\n", document.text())
            assertEquals(6L, view.cursor())
        }
    }

    @Test
    fun `undoing the keyboard's replacement puts the cursor where it was before the call, not at the end of what it replaced`() {
        val (view, document) = editor("hello wrold \n")
        view.moveCursorTo(12)
        view.keyboard().replaceText(6, 11, "world", 1, null)
        assertEquals("hello world \n", document.text())
        view.undo()
        assertEquals("hello wrold \n", document.text())
        assertEquals(12L, view.cursor())
    }
}
