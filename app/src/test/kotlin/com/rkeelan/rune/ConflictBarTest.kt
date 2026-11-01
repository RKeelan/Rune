package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The bar that asks about a change to the file fits its message beside Cancel, Keep mine, and Keep theirs at the phone's width. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w443dp-h987dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConflictBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun assertFits(message: String, keepMine: Boolean) {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    ConflictBar(message, onCancel = {}, onKeepMine = if (keepMine) ({}) else null, onKeepTheirs = {})
                }
            }
        }
        val layouts = ArrayList<TextLayoutResult>()
        compose.onNodeWithTag("conflict").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("\"$message\" is cut short", layouts.single().hasVisualOverflow)
    }

    @Test
    fun `the longest message fits beside all three buttons`() = assertFits("Changed on OneDrive", keepMine = true)

    @Test
    fun `the message for a file that stopped arriving fits beside Cancel and Keep theirs`() = assertFits("Only part of it arrived", keepMine = false)
}
