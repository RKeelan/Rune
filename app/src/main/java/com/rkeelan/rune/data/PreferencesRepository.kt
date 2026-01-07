package com.rkeelan.rune.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "editor_preferences")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val WORD_WRAP = booleanPreferencesKey("word_wrap")
        val FONT_SIZE = intPreferencesKey("font_size")
        val SHOW_LINE_NUMBERS = booleanPreferencesKey("show_line_numbers")
        val TAB_SIZE = intPreferencesKey("tab_size")
        val DARK_THEME = booleanPreferencesKey("dark_theme")
        val USE_SYSTEM_THEME = booleanPreferencesKey("use_system_theme")
        val SYNTAX_HIGHLIGHTING = booleanPreferencesKey("syntax_highlighting")
    }

    val preferences: Flow<EditorPreferences> = context.dataStore.data.map { prefs ->
        EditorPreferences(
            wordWrap = prefs[Keys.WORD_WRAP] ?: true,
            fontSize = prefs[Keys.FONT_SIZE] ?: 14,
            showLineNumbers = prefs[Keys.SHOW_LINE_NUMBERS] ?: true,
            tabSize = prefs[Keys.TAB_SIZE] ?: 4,
            darkTheme = prefs[Keys.DARK_THEME] ?: false,
            useSystemTheme = prefs[Keys.USE_SYSTEM_THEME] ?: true,
            syntaxHighlighting = prefs[Keys.SYNTAX_HIGHLIGHTING] ?: true
        )
    }

    suspend fun setWordWrap(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WORD_WRAP] = enabled
        }
    }

    suspend fun setFontSize(size: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.FONT_SIZE] = size.coerceIn(8, 32)
        }
    }

    suspend fun setShowLineNumbers(show: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SHOW_LINE_NUMBERS] = show
        }
    }

    suspend fun setTabSize(size: Int) {
        context.dataStore.edit { prefs ->
            prefs[Keys.TAB_SIZE] = size.coerceIn(2, 8)
        }
    }

    suspend fun setDarkTheme(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.DARK_THEME] = enabled
        }
    }

    suspend fun setUseSystemTheme(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.USE_SYSTEM_THEME] = enabled
        }
    }

    suspend fun setSyntaxHighlighting(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SYNTAX_HIGHLIGHTING] = enabled
        }
    }
}
