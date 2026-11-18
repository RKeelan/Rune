package com.rkeelan.rune

import android.app.UiModeManager
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executor

/** Rune's theme: light, dark, or whichever the phone is set to, with the [UiModeManager] night mode that gives it. */
enum class Theme(val nightMode: Int) {
    Light(UiModeManager.MODE_NIGHT_NO),
    Dark(UiModeManager.MODE_NIGHT_YES),

    // Android takes automatic to mean no night mode of the app's own, so the phone's applies.
    System(UiModeManager.MODE_NIGHT_AUTO),
}

/**
 * The choices made in Settings, and which of Home's sections are collapsed, kept in a small JSON file. It is read once, when the app starts, and written on [writer] after each
 * change, so that the main thread never waits on storage. A file that is missing or cannot be read leaves each choice at its default.
 *
 * [applyTheme] hands the theme to Android, on [writer]. Android keeps it as well, and applies it from the window's first frame, but
 * has no call that reads it back, so the file holds what Settings shows. The theme is handed over again each time the app starts, so
 * that Android's copy follows the file's should a write have been lost.
 */
@Stable
class Preferences(private val file: File, private val writer: Executor, private val applyTheme: (Theme) -> Unit) {
    @Serializable
    private data class Stored(
        val lineNumbers: Boolean = true,
        val theme: Theme = Theme.System,
        val recentFilesShown: Boolean = true,
        val recentFoldersShown: Boolean = true,
    )

    private var stored: Stored by mutableStateOf(read(file))

    init {
        val theme = stored.theme
        writer.execute { handOver(theme) }
    }

    /** Whether the editor numbers the lines in a gutter beside the text, as it does unless this is turned off. */
    var lineNumbers: Boolean
        get() = stored.lineNumbers
        set(value) = update(stored.copy(lineNumbers = value))

    /** Rune's theme, which follows the phone unless Light or Dark is chosen. Changing it recreates the activity. */
    var theme: Theme
        get() = stored.theme
        set(value) = update(stored.copy(theme = value))

    /** Whether Home lists the recent files, as it does until the section is collapsed to its count. */
    var recentFilesShown: Boolean
        get() = stored.recentFilesShown
        set(value) = update(stored.copy(recentFilesShown = value))

    /** Whether Home lists the recent folders, as it does until the section is collapsed to its count. */
    var recentFoldersShown: Boolean
        get() = stored.recentFoldersShown
        set(value) = update(stored.copy(recentFoldersShown = value))

    private fun update(choices: Stored) {
        if (choices == stored) return
        val themeChanged = choices.theme != stored.theme
        stored = choices
        writer.execute {
            write(file, choices)
            // After the write, so that a choice Android has taken is one the next start reads.
            if (themeChanged) handOver(choices.theme)
        }
    }

    /**
     * Hands [theme] to Android. The call goes to the system server, whose failures come back as runtime exceptions, which would end the
     * app if they left [writer]'s thread. The file still holds the theme, and the next start hands it over again.
     */
    private fun handOver(theme: Theme) {
        try {
            applyTheme(theme)
        } catch (e: RuntimeException) {
            runeLog("could not hand the theme to Android: $e")
        }
    }

    private companion object {
        // Defaults are written too, so that a choice made stays made if a default changes. A value this build does not know, such
        // as a theme added later, leaves that choice at its default and the others as they were.
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }

        fun read(file: File): Stored = try {
            if (file.exists()) json.decodeFromString<Stored>(file.readText()) else Stored()
        } catch (_: IOException) {
            Stored()
        } catch (_: SerializationException) {
            Stored()
        }

        /** Writes [choices] to a file beside [file] and renames it into place, so that a crash mid-write never leaves half of them. */
        fun write(file: File, choices: Stored) {
            val temp = File(file.parentFile, "${file.name}.tmp")
            try {
                temp.writeText(json.encodeToString(choices))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                runeLog("could not write the preferences: $e")
            }
        }
    }
}
