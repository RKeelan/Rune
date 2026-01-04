package com.rkeelan.rune.integration

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.data.SnippetRepository
import com.rkeelan.rune.ui.RuneApp
import com.rkeelan.rune.ui.theme.RuneTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class EndToEndFlowTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var snippetsFile: File

    @Before
    fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        snippetsFile = File(context.filesDir, "snippets.json")

        // Clean up any existing file to start fresh
        if (snippetsFile.exists()) {
            snippetsFile.delete()
        }
    }

    @After
    fun tearDown() {
        if (snippetsFile.exists()) {
            snippetsFile.delete()
        }
    }

    @Test
    fun deleteSnippet_removesFromList() {
        // Pre-populate with a snippet
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,delete", "to delete", "Delete me")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Verify snippet exists
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,delete").assertIsDisplayed()

        // Delete it
        composeTestRule.onNodeWithContentDescription("Delete").performClick()

        // Verify empty state returned
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("No snippets yet", useUnmergedTree = true).assertExists()
    }

    @Test
    fun editSnippet_navigateAndReturn() {
        // Pre-populate with a snippet
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,edit", "original", "Edit me")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Click snippet to edit
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,edit").performClick()

        // Verify on edit screen
        composeTestRule.onNodeWithText("Edit Snippet").assertIsDisplayed()
        composeTestRule.onNodeWithText(",,edit").assertIsDisplayed()
        composeTestRule.onNodeWithText("original").assertIsDisplayed()

        // Save without changes
        composeTestRule.onNodeWithContentDescription("Save").performClick()

        // Verify back on list
        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
        composeTestRule.onNodeWithText(",,edit").assertIsDisplayed()
    }

    @Test
    fun multipleSnippets_allDisplayed() {
        // Pre-populate with multiple snippets
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,first", "alpha", "First"),
                Snippet(",,second", "beta", "Second"),
                Snippet(",,third", "gamma", "Third")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Verify all three are displayed
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,first").assertIsDisplayed()
        composeTestRule.onNodeWithText(",,second").assertIsDisplayed()
        composeTestRule.onNodeWithText(",,third").assertIsDisplayed()
    }

    @Test
    fun escapeSequences_displayedCorrectly() {
        // Pre-populate with snippet containing escape sequences
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,tab", "\t", "Tab character"),
                Snippet(",,nl", "\n", "Newline")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.waitForIdle()
        // Tab should display as \t
        composeTestRule.onNodeWithText("\\t").assertIsDisplayed()
        // Newline should display as \n
        composeTestRule.onNodeWithText("\\n").assertIsDisplayed()
    }

    @Test
    fun validationFlow_showsErrors() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Navigate to Add
        composeTestRule.onNodeWithContentDescription("Add snippet").performClick()

        // Try to save with empty fields
        composeTestRule.onNodeWithContentDescription("Save").performClick()

        // Should still be on Add screen with errors
        composeTestRule.onNodeWithText("Add Snippet").assertIsDisplayed()
        composeTestRule.onNodeWithText("Abbreviation is required").assertIsDisplayed()
        composeTestRule.onNodeWithText("Expansion is required").assertIsDisplayed()
    }
}
