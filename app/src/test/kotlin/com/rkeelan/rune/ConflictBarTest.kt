package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The bar that asks about a change to the file fits Cancel, Keep mine, Keep theirs, and Resolve side by side at the phone's width,
 * and the bar of a document with overlaps fits its count between its buttons.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w443dp-h987dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConflictBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `all four buttons fit side by side, in order, within the screen`() {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    ConflictBar(onCancel = {}, onKeepMine = {}, onKeepTheirs = {}, onResolve = {})
                }
            }
        }
        var right = 0.dp
        for (tag in listOf("cancel", "keep-mine", "keep-theirs", "resolve")) {
            val bounds = compose.onNodeWithTag(tag).getBoundsInRoot()
            assertTrue("$tag overlaps the button before it", bounds.left >= right)
            right = bounds.right
        }
        assertTrue("The buttons run past the screen's edge", right <= 443.dp)
    }

    @Test
    fun `the count of overlaps left fits between the overlap bar's buttons`() {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    OverlapBar(count = 1234, canUndo = true, canRedo = true, onUndo = {}, onRedo = {}, onPrevious = {}, onNext = {}) {
                        // As wide as the menu's button.
                        Box(Modifier.size(48.dp))
                    }
                }
            }
        }
        compose.onNodeWithText("1,234 overlaps left").assertExists()
        val layouts = ArrayList<TextLayoutResult>()
        compose.onNodeWithTag("overlaps-left").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("The count is cut short", layouts.single().hasVisualOverflow)
    }
}
