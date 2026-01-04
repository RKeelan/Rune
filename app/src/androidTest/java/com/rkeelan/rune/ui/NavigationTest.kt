package com.rkeelan.rune.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.data.SnippetRepository
import com.rkeelan.rune.ui.theme.RuneTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class NavigationTest {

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
    fun initialScreen_isList() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // List screen shows "Rune" title
        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
        // FAB should be visible
        composeTestRule.onNodeWithContentDescription("Add snippet").assertIsDisplayed()
    }

    @Test
    fun fabClick_navigatesToAdd() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Click FAB
        composeTestRule.onNodeWithContentDescription("Add snippet").performClick()

        // Should now be on Add screen
        composeTestRule.onNodeWithText("Add Snippet").assertIsDisplayed()
    }

    @Test
    fun addCancel_returnsToList() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Navigate to Add
        composeTestRule.onNodeWithContentDescription("Add snippet").performClick()
        composeTestRule.onNodeWithText("Add Snippet").assertIsDisplayed()

        // Cancel
        composeTestRule.onNodeWithContentDescription("Cancel").performClick()

        // Should be back on List
        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
    }

    @Test
    fun snippetClick_navigatesToEdit() {
        // Pre-populate with a snippet
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,edit", "edit me", "Click to edit")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Wait for list to load and click the snippet
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,edit").performClick()

        // Should be on Edit screen
        composeTestRule.onNodeWithText("Edit Snippet").assertIsDisplayed()
    }

    @Test
    fun editCancel_returnsToList() {
        // Pre-populate with a snippet
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,cancel", "cancel test", "Cancel me")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Navigate to Edit
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,cancel").performClick()
        composeTestRule.onNodeWithText("Edit Snippet").assertIsDisplayed()

        // Cancel
        composeTestRule.onNodeWithContentDescription("Cancel").performClick()

        // Should be back on List
        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
    }

    @Test
    fun editSave_returnsToList() {
        // Pre-populate with a snippet
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,save", "original", "Save me")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        // Navigate to Edit
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,save").performClick()

        // Save without changes
        composeTestRule.onNodeWithContentDescription("Save").performClick()

        // Should be back on List
        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
    }
}
