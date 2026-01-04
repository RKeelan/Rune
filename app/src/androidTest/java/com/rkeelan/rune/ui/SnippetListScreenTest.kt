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
class SnippetListScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var snippetsFile: File

    @Before
    fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        snippetsFile = File(context.filesDir, "snippets.json")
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
    fun emptyState_showsEmptyMessage() {
        // Create empty snippets file to prevent default creation
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(emptyList())
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.waitForIdle()

        // Check for empty state message
        composeTestRule.onNodeWithText("No snippets yet", useUnmergedTree = true).assertExists()
    }

    @Test
    fun fabClick_navigatesToAddScreen() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.onNodeWithContentDescription("Add snippet").performClick()

        composeTestRule.onNodeWithText("Add Snippet").assertIsDisplayed()
    }

    @Test
    fun appBar_showsTitle() {
        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.onNodeWithText("Rune").assertIsDisplayed()
    }

    @Test
    fun withSnippets_displaysList() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,t", "\t", "Tab character"),
                Snippet(",,n", "\n", "Newline")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(",,t").assertIsDisplayed()
        composeTestRule.onNodeWithText(",,n").assertIsDisplayed()
    }

    @Test
    fun snippetCard_showsFormattedExpansion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,t", "\t", "Tab")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.waitForIdle()
        // Tab character should be displayed as \t
        composeTestRule.onNodeWithText("\\t").assertIsDisplayed()
    }

    @Test
    fun snippetCard_showsDescription() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = SnippetRepository(context)
        runBlocking {
            repository.saveSnippets(listOf(
                Snippet(",,sig", "Best regards", "Email signature")
            ))
        }

        composeTestRule.setContent {
            RuneTheme {
                RuneApp()
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Email signature").assertIsDisplayed()
    }
}
