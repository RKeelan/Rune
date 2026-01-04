package com.rkeelan.rune.data

import android.content.Context
import app.cash.turbine.test
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class SnippetRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var filesDir: File
    private lateinit var repository: SnippetRepository

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        filesDir = tempFolder.newFolder("files")
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context

        repository = SnippetRepository(context)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `loadSnippets with existing file parses correctly`() = runTest {
        val jsonContent = """
            {
                "snippets": [
                    {"abbreviation": ",,t", "expansion": "\t", "description": "Tab"},
                    {"abbreviation": ",,n", "expansion": "\n", "description": "Newline"}
                ]
            }
        """.trimIndent()
        File(filesDir, "snippets.json").writeText(jsonContent)

        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(2, snippets.size)
        assertEquals(",,t", snippets[0].abbreviation)
        assertEquals(",,n", snippets[1].abbreviation)
    }

    @Test
    fun `loadSnippets with no file creates default config`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(1, snippets.size)
        assertEquals(",,t", snippets[0].abbreviation)
        assertEquals("\t", snippets[0].expansion)
        assertEquals("Tab character", snippets[0].description)

        // Verify file was created
        assertTrue(File(filesDir, "snippets.json").exists())
    }

    @Test
    fun `loadSnippets with malformed JSON creates default config`() = runTest {
        File(filesDir, "snippets.json").writeText("{ invalid json }")

        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(1, snippets.size)
        assertEquals(",,t", snippets[0].abbreviation)
    }

    @Test
    fun `loadSnippets with empty file creates default config`() = runTest {
        File(filesDir, "snippets.json").writeText("")

        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(1, snippets.size)
    }

    @Test
    fun `saveSnippets writes to file`() = runTest {
        val snippetList = listOf(
            Snippet(",,a", "alpha", "First"),
            Snippet(",,b", "beta", "Second")
        )

        repository.saveSnippets(snippetList)
        testDispatcher.scheduler.advanceUntilIdle()

        val file = File(filesDir, "snippets.json")
        assertTrue(file.exists())
        val content = file.readText()
        assertTrue(content.contains(",,a"))
        assertTrue(content.contains("alpha"))
        assertTrue(content.contains(",,b"))
        assertTrue(content.contains("beta"))
    }

    @Test
    fun `saveSnippets updates StateFlow`() = runTest {
        val snippetList = listOf(Snippet(",,test", "test expansion", "Test"))

        repository.snippets.test {
            assertEquals(emptyList<Snippet>(), awaitItem()) // Initial empty state

            repository.saveSnippets(snippetList)
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(snippetList, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `addSnippet appends to list`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val initialSize = repository.getSnippetsSync().size
        val newSnippet = Snippet(",,new", "new expansion", "New snippet")

        repository.addSnippet(newSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(initialSize + 1, snippets.size)
        assertTrue(snippets.any { it.abbreviation == ",,new" })
    }

    @Test
    fun `addSnippet persists to file`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val newSnippet = Snippet(",,persisted", "persisted expansion", "Should be saved")
        repository.addSnippet(newSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        val content = File(filesDir, "snippets.json").readText()
        assertTrue(content.contains(",,persisted"))
        assertTrue(content.contains("persisted expansion"))
    }

    @Test
    fun `updateSnippet with existing abbreviation updates correctly`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val updatedSnippet = Snippet(",,t", "updated expansion", "Updated description")
        repository.updateSnippet(",,t", updatedSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        val found = snippets.find { it.abbreviation == ",,t" }
        assertEquals("updated expansion", found?.expansion)
        assertEquals("Updated description", found?.description)
    }

    @Test
    fun `updateSnippet with non-existent abbreviation does nothing`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val initialSnippets = repository.getSnippetsSync().toList()
        val updatedSnippet = Snippet(",,nonexistent", "expansion", "description")

        repository.updateSnippet(",,nonexistent", updatedSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        val afterSnippets = repository.getSnippetsSync()
        assertEquals(initialSnippets, afterSnippets)
    }

    @Test
    fun `deleteSnippet with existing abbreviation removes it`() = runTest {
        val jsonContent = """
            {
                "snippets": [
                    {"abbreviation": ",,a", "expansion": "alpha", "description": "First"},
                    {"abbreviation": ",,b", "expansion": "beta", "description": "Second"}
                ]
            }
        """.trimIndent()
        File(filesDir, "snippets.json").writeText(jsonContent)

        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, repository.getSnippetsSync().size)

        repository.deleteSnippet(",,a")
        testDispatcher.scheduler.advanceUntilIdle()

        val snippets = repository.getSnippetsSync()
        assertEquals(1, snippets.size)
        assertEquals(",,b", snippets[0].abbreviation)
    }

    @Test
    fun `deleteSnippet with non-existent abbreviation does nothing`() = runTest {
        repository.loadSnippets()
        testDispatcher.scheduler.advanceUntilIdle()

        val initialSize = repository.getSnippetsSync().size

        repository.deleteSnippet(",,nonexistent")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(initialSize, repository.getSnippetsSync().size)
    }

    @Test
    fun `getSnippetsSync returns current state`() = runTest {
        val snippetList = listOf(Snippet(",,sync", "sync test", "Sync"))
        repository.saveSnippets(snippetList)
        testDispatcher.scheduler.advanceUntilIdle()

        val result = repository.getSnippetsSync()
        assertEquals(snippetList, result)
    }

    @Test
    fun `getInstance returns singleton`() {
        val instance1 = SnippetRepository.getInstance(context)
        val instance2 = SnippetRepository.getInstance(context)

        assertTrue(instance1 === instance2)
    }
}
