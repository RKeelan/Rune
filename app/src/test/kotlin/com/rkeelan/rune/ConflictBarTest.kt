package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The bar that asks about a change to the file holds Cancel, then Save as or Reload, then Resolve, side by side at the phone's
 * width, with a disabled button kept in its place, and the bar of a document with conflicts fits its count between its buttons.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w443dp-h987dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConflictBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val tapped = ArrayList<String>()

    private fun show(canResolve: Boolean, canSaveAs: Boolean, reload: Boolean) {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    ConflictBar(
                        onCancel = { tapped += "cancel" },
                        onResolve = { tapped += "resolve" },
                        canResolve = canResolve,
                        onSaveAs = { tapped += "save-as" },
                        canSaveAs = canSaveAs,
                        onReload = if (reload) ({ tapped += "reload" }) else null,
                    )
                }
            }
        }
    }

    private fun assertInOrder(tags: List<String>) {
        var right = 0.dp
        for (tag in tags) {
            val bounds = compose.onNodeWithTag(tag).getBoundsInRoot()
            assertTrue("$tag overlaps the button before it", bounds.left >= right)
            right = bounds.right
        }
        assertTrue("The buttons run past the screen's edge", right <= 443.dp)
    }

    @Test
    fun `Cancel, Save as, and Resolve fit side by side, in order, within the screen, and each does what it says`() {
        show(canResolve = true, canSaveAs = true, reload = false)
        assertInOrder(listOf("cancel", "conflict-save-as", "resolve"))
        compose.onNodeWithTag("reload").assertDoesNotExist()
        for (tag in listOf("cancel", "conflict-save-as", "resolve")) compose.onNodeWithTag(tag).assertIsEnabled().performClick()
        assertEquals(listOf("cancel", "save-as", "resolve"), tapped)
    }

    @Test
    fun `Resolve that cannot run is disabled in its place`() {
        show(canResolve = false, canSaveAs = true, reload = false)
        assertInOrder(listOf("cancel", "conflict-save-as", "resolve"))
        compose.onNodeWithTag("resolve").assertIsNotEnabled().performClick()
        compose.onNodeWithTag("conflict-save-as").assertIsEnabled()
        assertTrue(tapped.isEmpty())
    }

    @Test
    fun `where neither Resolve nor Save as can work, Reload takes Save as's place`() {
        show(canResolve = false, canSaveAs = false, reload = true)
        assertInOrder(listOf("cancel", "reload", "resolve"))
        compose.onNodeWithTag("conflict-save-as").assertDoesNotExist()
        compose.onNodeWithTag("resolve").assertIsNotEnabled()
        compose.onNodeWithTag("reload").assertIsEnabled().performClick()
        assertEquals(listOf("reload"), tapped)
    }

    @Test
    fun `the count of conflicts left fits between the conflicts bar's buttons`() {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    ConflictsBar(count = 1234, canUndo = true, canRedo = true, onUndo = {}, onRedo = {}, onPrevious = {}, onNext = {}) {
                        // As wide as the menu's button.
                        Box(Modifier.size(48.dp))
                    }
                }
            }
        }
        compose.onNodeWithText("1,234 conflicts left").assertExists()
        val layouts = ArrayList<TextLayoutResult>()
        val _ = compose.onNodeWithTag("conflicts-left").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("The count is cut short", layouts.single().hasVisualOverflow)
    }
}
