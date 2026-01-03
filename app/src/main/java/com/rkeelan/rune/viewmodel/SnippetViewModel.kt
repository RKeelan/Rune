package com.rkeelan.rune.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rkeelan.rune.data.Snippet
import com.rkeelan.rune.data.SnippetRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SnippetViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = SnippetRepository.getInstance(application)

    val snippets: StateFlow<List<Snippet>> = repository.snippets
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    init {
        viewModelScope.launch {
            repository.loadSnippets()
        }
    }

    fun addSnippet(snippet: Snippet) {
        viewModelScope.launch {
            repository.addSnippet(snippet)
        }
    }

    fun updateSnippet(oldAbbreviation: String, newSnippet: Snippet) {
        viewModelScope.launch {
            repository.updateSnippet(oldAbbreviation, newSnippet)
        }
    }

    fun deleteSnippet(abbreviation: String) {
        viewModelScope.launch {
            repository.deleteSnippet(abbreviation)
        }
    }
}
