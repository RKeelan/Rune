package com.rkeelan.rune.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.ui.screens.SnippetEditScreen
import com.rkeelan.rune.ui.theme.RuneTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SnippetEditScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun addMode_titleShowsAdd() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = null,
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Add Snippet").assertIsDisplayed()
    }

    @Test
    fun editMode_titleShowsEdit() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = Snippet(",,t", "\t", "Tab"),
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Edit Snippet").assertIsDisplayed()
    }

    @Test
    fun editMode_prefillsFields() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = Snippet(",,sig", "Best regards", "Email signature"),
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        composeTestRule.onNodeWithText(",,sig").assertIsDisplayed()
        composeTestRule.onNodeWithText("Best regards").assertIsDisplayed()
        composeTestRule.onNodeWithText("Email signature").assertIsDisplayed()
    }

    @Test
    fun editMode_showsEscapeSequencesFormatted() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = Snippet(",,t", "\t", "Tab"),
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        // Tab character should be shown as \t in the edit field
        composeTestRule.onNodeWithText("\\t").assertIsDisplayed()
    }

    @Test
    fun cancelButton_triggersCancel() {
        var cancelCalled = false

        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = null,
                    onSave = {},
                    onCancel = { cancelCalled = true }
                )
            }
        }

        composeTestRule.onNodeWithContentDescription("Cancel").performClick()

        assert(cancelCalled) { "Cancel should be triggered" }
    }

    @Test
    fun escapeSequenceHint_displayed() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = null,
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Use \\t for tab, \\n for newline").assertIsDisplayed()
    }

    @Test
    fun labels_areDisplayed() {
        composeTestRule.setContent {
            RuneTheme {
                SnippetEditScreen(
                    existingSnippet = null,
                    onSave = {},
                    onCancel = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Abbreviation").assertIsDisplayed()
        composeTestRule.onNodeWithText("Expansion").assertIsDisplayed()
        composeTestRule.onNodeWithText("Description (optional)").assertIsDisplayed()
    }
}
