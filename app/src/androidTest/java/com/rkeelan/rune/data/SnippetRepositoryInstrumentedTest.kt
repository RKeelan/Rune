package com.rkeelan.rune.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SnippetRepositoryInstrumentedTest {

    private lateinit var repository: SnippetRepository
    private lateinit var snippetsFile: File

    @Before
    fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        snippetsFile = File(context.filesDir, "snippets.json")

        // Clean up any existing file
        if (snippetsFile.exists()) {
            snippetsFile.delete()
        }

        repository = SnippetRepository(context)
    }

    @After
    fun tearDown() {
        // Clean up test file
        if (snippetsFile.exists()) {
            snippetsFile.delete()
        }
    }

    @Test
    fun loadSnippets_realFileSystem_createsDefaultConfig() = runTest {
        repository.loadSnippets()

        val snippets = repository.getSnippetsSync()
        assertEquals(1, snippets.size)
        assertEquals(",,t", snippets[0].abbreviation)
        assertEquals("\t", snippets[0].expansion)

        // Verify file was actually created on disk
        assertTrue(snippetsFile.exists())
    }

    @Test
    fun saveAndLoad_roundTrip_preservesData() = runTest {
        val testSnippets = listOf(
            Snippet(",,a", "alpha", "First"),
            Snippet(",,b", "beta\twith\ttabs", "Second"),
            Snippet(",,c", "gamma\nwith\nnewlines", "Third")
        )

        repository.saveSnippets(testSnippets)

        // Create a new repository to load from disk
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val newRepository = SnippetRepository(context)
        newRepository.loadSnippets()

        val loadedSnippets = newRepository.getSnippetsSync()
        assertEquals(testSnippets.size, loadedSnippets.size)

        testSnippets.forEachIndexed { index, expected ->
            assertEquals(expected.abbreviation, loadedSnippets[index].abbreviation)
            assertEquals(expected.expansion, loadedSnippets[index].expansion)
            assertEquals(expected.description, loadedSnippets[index].description)
        }
    }

    @Test
    fun addSnippet_persistsAcrossInstances() = runTest {
        repository.loadSnippets()
        val newSnippet = Snippet(",,new", "new expansion", "New snippet")
        repository.addSnippet(newSnippet)

        // Create a new repository instance
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val newRepository = SnippetRepository(context)
        newRepository.loadSnippets()

        val loadedSnippets = newRepository.getSnippetsSync()
        assertTrue(loadedSnippets.any { it.abbreviation == ",,new" })
    }

    @Test
    fun deleteSnippet_persistsAcrossInstances() = runTest {
        val testSnippets = listOf(
            Snippet(",,a", "alpha", "First"),
            Snippet(",,b", "beta", "Second")
        )
        repository.saveSnippets(testSnippets)
        repository.deleteSnippet(",,a")

        // Create a new repository instance
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val newRepository = SnippetRepository(context)
        newRepository.loadSnippets()

        val loadedSnippets = newRepository.getSnippetsSync()
        assertEquals(1, loadedSnippets.size)
        assertEquals(",,b", loadedSnippets[0].abbreviation)
    }

    @Test
    fun filePermissions_canWriteToFilesDir() = runTest {
        val testContent = "test content"

        withContext(Dispatchers.IO) {
            snippetsFile.writeText(testContent)
        }

        assertTrue(snippetsFile.exists())
        assertEquals(testContent, snippetsFile.readText())
    }

    @Test
    fun loadSnippets_withSpecialCharacters_preservesData() = runTest {
        val specialSnippets = listOf(
            Snippet("...", "\u2026", "Ellipsis"),
            Snippet(",,heart", "\u2764\uFE0F", "Heart emoji"),
            Snippet(",,multi", "Line1\n\tIndented\r\nWindows", "Multi-format")
        )
        repository.saveSnippets(specialSnippets)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val newRepository = SnippetRepository(context)
        newRepository.loadSnippets()

        val loaded = newRepository.getSnippetsSync()
        assertEquals(3, loaded.size)
        assertEquals("\u2026", loaded[0].expansion)
        assertEquals("\u2764\uFE0F", loaded[1].expansion)
        assertTrue(loaded[2].expansion.contains("\n"))
        assertTrue(loaded[2].expansion.contains("\t"))
    }
}
