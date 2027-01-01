package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import com.rkeelan.rune.editor.EditorView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The editor's bar never takes focus from the editor, so that tapping it never closes the keyboard. The window is in touch mode,
 * as on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class EditorBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    /** Puts windows in touch mode before the activity's is added. */
    @get:Rule(order = 1)
    val touchMode =
        object : ExternalResource() {
            override fun before() = InstrumentationRegistry.getInstrumentation().setInTouchMode(true)

            override fun after() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        }

    @get:Rule(order = 2)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val tapped = ArrayList<String>()
    private lateinit var editor: EditorView

    private fun show(canUndo: Boolean = true, canCopy: Boolean = true, canInsert: Boolean = true) = show {
        EditorBar(
            canUndo = canUndo,
            canRedo = true,
            canCopy = canCopy,
            canSave = true,
            onUndo = { tapped += "undo" },
            onRedo = { tapped += "redo" },
            onCopy = { tapped += "copy" },
            onPaste = { tapped += "paste" },
            onTab = { tapped += "tab" },
            onOpenLine = { tapped += "open-line" },
            onSave = { tapped += "save" },
            onSelectAll = { tapped += "select-all" },
            onGoToStart = { tapped += "start" },
            onGoToEnd = { tapped += "end" },
            canInsert = canInsert,
        )
    }

    /** Shows an editor with [bar] below it, and gives the editor focus. */
    private fun show(bar: @Composable () -> Unit) {
        compose.setContent {
            MaterialTheme {
                Column {
                    AndroidView(factory = { EditorView(it).also { view -> editor = view } }, modifier = Modifier.fillMaxWidth().height(300.dp))
                    bar()
                }
            }
        }
        compose.runOnUiThread { editor.requestFocus() }
        compose.waitForIdle()
        assertTrue("the editor has focus to start with", editor.hasFocus())
    }

    @Test
    fun `tapping each button leaves focus in the editor`() {
        show()
        for (tag in listOf("undo", "redo", "copy", "paste", "save", "tab", "open-line")) {
            compose.onNodeWithTag(tag).performClick()
            compose.waitForIdle()
            assertTrue("$tag took focus", editor.hasFocus())
        }
        assertEquals(listOf("undo", "redo", "copy", "paste", "save", "tab", "open-line"), tapped)
    }

    @Test
    @Config(qualifiers = "w443dp-h891dp")
    fun `the nine buttons fit side by side on the phone's 443 dp`() {
        show()
        val bar = compose.onNodeWithTag("bar").getUnclippedBoundsInRoot()
        val buttons = listOf("undo", "redo", "copy", "paste", "search", "save", "tab", "open-line", "menu").map {
            compose.onNodeWithTag(it).getUnclippedBoundsInRoot()
        }
        assertTrue("the first starts inside the bar", buttons.first().left >= bar.left)
        assertTrue("the last ends inside the bar", buttons.last().right <= bar.right)
        for ((a, b) in buttons.zipWithNext()) {
            assertTrue("${a.right} overlaps ${b.left}", a.right <= b.left)
        }
        buttons.forEach { assertEquals(48f, (it.right - it.left).value, 0.01f) }
    }

    @Test
    fun `the overflow menu leaves focus in the editor`() {
        show()
        compose.onNodeWithTag("menu").performClick()
        compose.waitForIdle()
        assertTrue(editor.hasFocus())
        compose.onNodeWithTag("menu-end").performClick()
        compose.waitForIdle()
        assertTrue(editor.hasFocus())
        assertEquals(listOf("end"), tapped)
    }

    @Test
    fun `Cancel in place of the bar while a save is slow leaves focus in the editor`() {
        show { SavingBar(fraction = 0.5f, waited = 14_000, onCancel = { tapped += "cancel" }) }
        compose.onNodeWithTag("cancel-save").performClick()
        compose.waitForIdle()
        assertTrue("Cancel took focus", editor.hasFocus())
        assertEquals(listOf("cancel"), tapped)
    }

    @Test
    fun `a button that cannot act is disabled, and Search always can`() {
        show(canUndo = false, canCopy = false)
        compose.onNodeWithTag("undo").assertIsNotEnabled()
        compose.onNodeWithTag("copy").assertIsNotEnabled()
        compose.onNodeWithTag("search").assertIsEnabled()
        compose.onNodeWithTag("paste").assertIsEnabled()
        compose.onNodeWithTag("tab").assertIsEnabled()
        compose.onNodeWithTag("open-line").assertIsEnabled()
    }

    @Test
    fun `Paste, Tab, and Open line are disabled while the document takes no edits`() {
        show(canInsert = false)
        compose.onNodeWithTag("paste").assertIsNotEnabled()
        compose.onNodeWithTag("tab").assertIsNotEnabled()
        compose.onNodeWithTag("open-line").assertIsNotEnabled()
        compose.onNodeWithTag("undo").assertIsEnabled()
    }
}
