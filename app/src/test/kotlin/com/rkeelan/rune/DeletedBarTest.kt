package com.rkeelan.rune

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The bar that says a file was deleted from OneDrive fits beside Cancel and Save in the file's folder at the phone's width, a long
 * folder name cut short, and its buttons do what they say.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w443dp-h987dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeletedBarTest {
    @get:Rule(order = 0)
    val declaresActivity = ComposeActivityRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val taps = ArrayList<String>()

    private fun show(folderName: String) {
        compose.setContent {
            RuneTheme {
                ClothBar(EDITOR_BAR_HEIGHT, Modifier.fillMaxWidth()) {
                    DeletedBar(folderName, onCancel = { taps += "cancel" }, onSaveIn = { taps += "save in" })
                }
            }
        }
    }

    private fun assertFits() {
        val layouts = ArrayList<TextLayoutResult>()
        val _ = compose.onNodeWithTag("deleted").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        assertFalse("the message is cut short", layouts.single().hasVisualOverflow)
    }

    @Test
    fun `the message fits beside Cancel and Save in, and each button does what it says`() {
        show("Notes")
        assertFits()
        compose.onNodeWithText("Save in Notes").performClick()
        compose.onNodeWithTag("cancel-deleted").performClick()
        assertEquals(listOf("save in", "cancel"), taps)
    }

    @Test
    fun `a long folder name is cut short, and the message still fits`() {
        show("Correspondence with publishers")
        assertFits()
        compose.onNodeWithTag("save-in").assertExists()
        compose.onNodeWithText("Save in Correspondenc…").assertExists()
    }
}
