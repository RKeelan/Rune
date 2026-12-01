package com.rkeelan.rune.editor

import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** The interaction line is timed from the first keyboard call the editor applies, never from one it leaves unapplied. */
@RunWith(RobolectricTestRunner::class)
class KeystrokeTimingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun EditorView.keyboard(): InputConnection = checkNotNull(onCreateInputConnection(EditorInfo()))

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun `a stale or refused keyboard call starts no timing, and the next applied call does`() {
        val dir = folder.newFolder()
        val documents = testDocuments(dir)
        val first = openFile(documents, dir, "first.md")
        val second = openFile(documents, dir, "second.md")
        val view = EditorView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1600)
        view.show(first)
        idle()

        // A call on the first document's connection, once the editor shows another, is stale.
        val stale = view.keyboard()
        view.show(second)
        idle()
        stale.commitText("x", 1)
        assertNull(view.timedInput)

        // Without a document, the editor is read-only, and refuses the call.
        val refused = view.keyboard()
        view.show(null)
        idle()
        refused.commitText("x", 1)
        assertNull(view.timedInput)

        view.show(first)
        idle()
        view.keyboard().commitText("x", 1)
        assertEquals("commitText", view.timedInput)
    }
}
