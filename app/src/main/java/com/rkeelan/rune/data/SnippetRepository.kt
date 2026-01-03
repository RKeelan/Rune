package com.rkeelan.rune.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

class SnippetRepository(private val context: Context) {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private val snippetsFile: File
        get() = File(context.filesDir, SNIPPETS_FILENAME)

    private val _snippets = MutableStateFlow<List<Snippet>>(emptyList())
    val snippets: StateFlow<List<Snippet>> = _snippets.asStateFlow()

    suspend fun loadSnippets() {
        withContext(Dispatchers.IO) {
            val config = if (snippetsFile.exists()) {
                try {
                    val content = snippetsFile.readText()
                    json.decodeFromString<SnippetConfig>(content)
                } catch (e: Exception) {
                    createDefaultConfig()
                }
            } else {
                createDefaultConfig()
            }
            _snippets.value = config.snippets
        }
    }

    private fun createDefaultConfig(): SnippetConfig {
        val defaultConfig = SnippetConfig(
            snippets = listOf(
                Snippet(
                    abbreviation = ",,t",
                    expansion = "\t",
                    description = "Tab character"
                )
            )
        )
        saveConfigSync(defaultConfig)
        return defaultConfig
    }

    private fun saveConfigSync(config: SnippetConfig) {
        try {
            val content = json.encodeToString(SnippetConfig.serializer(), config)
            snippetsFile.writeText(content)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    suspend fun saveSnippets(snippetList: List<Snippet>) {
        withContext(Dispatchers.IO) {
            val config = SnippetConfig(snippets = snippetList)
            saveConfigSync(config)
            _snippets.value = snippetList
        }
    }

    suspend fun addSnippet(snippet: Snippet) {
        val currentList = _snippets.value.toMutableList()
        currentList.add(snippet)
        saveSnippets(currentList)
    }

    suspend fun updateSnippet(oldAbbreviation: String, newSnippet: Snippet) {
        val currentList = _snippets.value.toMutableList()
        val index = currentList.indexOfFirst { it.abbreviation == oldAbbreviation }
        if (index >= 0) {
            currentList[index] = newSnippet
            saveSnippets(currentList)
        }
    }

    suspend fun deleteSnippet(abbreviation: String) {
        val currentList = _snippets.value.toMutableList()
        currentList.removeAll { it.abbreviation == abbreviation }
        saveSnippets(currentList)
    }

    fun getSnippetsSync(): List<Snippet> = _snippets.value

    companion object {
        private const val SNIPPETS_FILENAME = "snippets.json"

        @Volatile
        private var INSTANCE: SnippetRepository? = null

        fun getInstance(context: Context): SnippetRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: SnippetRepository(context.applicationContext).also {
                    INSTANCE = it
                }
            }
        }
    }
}
