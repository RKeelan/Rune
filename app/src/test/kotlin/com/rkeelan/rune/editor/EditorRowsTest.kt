package com.rkeelan.rune.editor

import android.os.Looper
import android.util.TypedValue
import android.view.View
import com.rkeelan.rune.bundledEditorFaces
import com.rkeelan.rune.openFile
import com.rkeelan.rune.testDocuments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/** Every row the editor draws is the same height, whatever its spans and faces hold, in the fonts the app bundles. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorRowsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val main get() = shadowOf(Looper.getMainLooper())

    // Headings, emphasis, code spans and fences, an empty line, a line long enough to wrap, CJK, and emoji, each of which can make
    // a row taller or shorter than the text's own.
    private val text =
        "# A heading\n\nSome *emphasis*, **strong**, and `code` in a line.\n\n```kotlin\nval x = 1\n```\n" +
            "A long line, ".repeat(40) + "\n日本語のテキスト and an emoji 🎉\n\nLast\n"

    private fun rows(name: String): Pair<EditorView, Int> {
        val context = RuntimeEnvironment.getApplication()
        val dir = folder.newFolder()
        val document = openFile(testDocuments(dir), dir, name, text)
        val view = EditorView(context, bundledEditorFaces(context.assets, EDITOR_TEXT_SP))
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 2400)
        view.show(document)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (document.highlighted && document.highlights()?.exact != true) {
            main.idle()
            check(System.nanoTime() < deadline) { "No highlighting within 10 seconds" }
            Thread.sleep(1)
        }
        main.idle()
        val metrics = context.resources.displayMetrics
        return view to TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, if (name.endsWith(".md")) 24f else 22f, metrics).roundToInt()
    }

    @Test
    fun `Markdown's rows are 24 sp high`() {
        val (view, height) = rows("test.md")
        val heights = view.rowHeightsOnScreen
        assertTrue("the long line wraps: $heights", heights.size > text.count { it == '\n' } + 1)
        assertEquals(height, view.rowHeight)
        assertEquals(heights.map { height }, heights)
    }

    @Test
    fun `every other file's rows are 22 sp high`() {
        val (view, height) = rows("test.txt")
        val heights = view.rowHeightsOnScreen
        assertEquals(height, view.rowHeight)
        assertEquals(heights.map { height }, heights)
    }
}
