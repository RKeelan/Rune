package com.rkeelan.rune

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

/**
 * The choices made in Settings, kept in a small JSON file. It is read once, when the app starts, and written on [writer] after each
 * change, so that the main thread never waits on storage. A file that is missing or cannot be read leaves each choice at its default.
 */
@Stable
class Preferences(private val file: File, private val writer: Executor) {
    @Serializable
    private data class Stored(val lineNumbers: Boolean = true)

    private var stored: Stored by mutableStateOf(read(file))

    /** Whether the editor numbers the lines in a gutter beside the text, as it does unless this is turned off. */
    var lineNumbers: Boolean
        get() = stored.lineNumbers
        set(value) = update(stored.copy(lineNumbers = value))

    private fun update(choices: Stored) {
        if (choices == stored) return
        stored = choices
        writer.execute { write(file, choices) }
    }

    private companion object {
        // Defaults are written too, so that a choice made stays made if a default changes.
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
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
