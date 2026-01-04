package com.rkeelan.rune.viewmodel

import android.app.Application
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import app.cash.turbine.test
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.data.SnippetRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SnippetViewModelTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var application: Application
    private lateinit var mockRepository: SnippetRepository
    private lateinit var snippetsFlow: MutableStateFlow<List<Snippet>>

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        application = mockk(relaxed = true)
        every { application.applicationContext } returns application

        snippetsFlow = MutableStateFlow(emptyList())
        mockRepository = mockk(relaxed = true)
        every { mockRepository.snippets } returns snippetsFlow
        coEvery { mockRepository.loadSnippets() } just Runs

        mockkObject(SnippetRepository.Companion)
        every { SnippetRepository.getInstance(any()) } returns mockRepository
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkObject(SnippetRepository.Companion)
    }

    @Test
    fun `snippets initial value is empty list`() = runTest {
        val viewModel = SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.snippets.test {
            assertEquals(emptyList<Snippet>(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `snippets emits values from repository`() = runTest {
        val testSnippets = listOf(
            Snippet(",,t", "\t", "Tab"),
            Snippet(",,n", "\n", "Newline")
        )

        val viewModel = SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.snippets.test {
            assertEquals(emptyList<Snippet>(), awaitItem())

            snippetsFlow.value = testSnippets
            assertEquals(testSnippets, awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `addSnippet delegates to repository`() = runTest {
        val viewModel = SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        val newSnippet = Snippet(",,new", "new expansion", "New")
        viewModel.addSnippet(newSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { mockRepository.addSnippet(newSnippet) }
    }

    @Test
    fun `updateSnippet delegates to repository`() = runTest {
        val viewModel = SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        val updatedSnippet = Snippet(",,t", "updated", "Updated")
        viewModel.updateSnippet(",,t", updatedSnippet)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { mockRepository.updateSnippet(",,t", updatedSnippet) }
    }

    @Test
    fun `deleteSnippet delegates to repository`() = runTest {
        val viewModel = SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.deleteSnippet(",,t")
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { mockRepository.deleteSnippet(",,t") }
    }

    @Test
    fun `init calls loadSnippets on repository`() = runTest {
        SnippetViewModel(application)
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { mockRepository.loadSnippets() }
    }
}
