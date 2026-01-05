package com.rkeelan.rune.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "recent_files")

class RecentFilesRepository(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }

    val recentFiles: Flow<List<RecentFile>> = context.dataStore.data.map { preferences ->
        val jsonString = preferences[RECENT_FILES_KEY] ?: "[]"
        try {
            json.decodeFromString<List<RecentFile>>(jsonString)
                .sortedByDescending { it.lastOpened }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun addRecentFile(uriString: String, name: String) {
        context.dataStore.edit { preferences ->
            val currentList = try {
                val jsonString = preferences[RECENT_FILES_KEY] ?: "[]"
                json.decodeFromString<List<RecentFile>>(jsonString).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }

            // Remove existing entry with same URI
            currentList.removeAll { it.uriString == uriString }

            // Add new entry at the beginning
            currentList.add(0, RecentFile(uriString, name))

            // Keep only the most recent entries
            val trimmedList = currentList.take(MAX_RECENT_FILES)

            preferences[RECENT_FILES_KEY] = json.encodeToString(trimmedList)
        }
    }

    suspend fun removeRecentFile(uriString: String) {
        context.dataStore.edit { preferences ->
            val currentList = try {
                val jsonString = preferences[RECENT_FILES_KEY] ?: "[]"
                json.decodeFromString<List<RecentFile>>(jsonString).toMutableList()
            } catch (e: Exception) {
                mutableListOf()
            }

            currentList.removeAll { it.uriString == uriString }
            preferences[RECENT_FILES_KEY] = json.encodeToString(currentList)
        }
    }

    suspend fun clearRecentFiles() {
        context.dataStore.edit { preferences ->
            preferences[RECENT_FILES_KEY] = "[]"
        }
    }

    companion object {
        private val RECENT_FILES_KEY = stringPreferencesKey("recent_files")
        private const val MAX_RECENT_FILES = 20
    }
}
