package com.rkeelan.rune

import android.app.UiModeManager
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.Snippet
import com.rkeelan.rune.core.search.SearchOptions
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.Executor

/** Rune's theme: light, dark, or whichever the phone is set to, with the [UiModeManager] night mode that gives it. */
enum class Theme(val nightMode: Int) {
    Light(UiModeManager.MODE_NIGHT_NO),
    Dark(UiModeManager.MODE_NIGHT_YES),

    // Android takes automatic to mean no night mode of the app's own, so the phone's applies.
    System(UiModeManager.MODE_NIGHT_AUTO),
}

/**
 * The choices made in Settings, the snippets among them, and which of Home's sections are collapsed, kept in a small JSON file. It is read once, when the app starts, and written on [writer] after each
 * change, so that the main thread never waits on storage. A file that is missing or cannot be read leaves each choice at its default.
 *
 * [applyTheme] hands the theme to Android, on [writer]. Android keeps it as well, and applies it from the window's first frame, but
 * has no call that reads it back, so the file holds what Settings shows. The theme is handed over again each time the app starts, so
 * that Android's copy follows the file's should a write have been lost.
 */
@Stable
class Preferences(private val file: File, private val writer: Executor, private val applyTheme: (Theme) -> Unit) : SearchSettings {
    @Serializable
    private data class Stored(
        val lineNumbers: Boolean = true,
        val theme: Theme = Theme.System,
        val recentFilesShown: Boolean = true,
        val recentFoldersShown: Boolean = true,
        @Serializable(with = KeptSnippets::class) val snippets: KeptSnippetList = KeptSnippetList(Snippet.DEFAULTS),
        val searchMatchCase: Boolean = false,
        val searchWholeWord: Boolean = false,
        val searchRegex: Boolean = false,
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

    /**
     * The snippets the editor offers, in the order Settings lists them. A file without them, as on the first run, has the defaults
     * ([Snippet.DEFAULTS]), which are kept as any other snippet is, so that deleting one deletes it for good. Snippets this build
     * cannot read are not among them, and are kept as they were.
     */
    var snippets: List<Snippet>
        get() = stored.snippets.readable
        set(value) = update(stored.copy(snippets = stored.snippets.copy(readable = value)))

    /** How the editor's search matches its pattern: its three toggles, all off until changed, as they were last left. */
    override var searchOptions: SearchOptions
        get() = SearchOptions(stored.searchMatchCase, stored.searchWholeWord, stored.searchRegex)
        set(value) = update(stored.copy(searchMatchCase = value.matchCase, searchWholeWord = value.wholeWord, searchRegex = value.regex))

    /**
     * Whether the editor's search bar is open, which it stays as the tabs are switched, and the pattern last searched for, which the
     * field holds when it opens without a selection. Both last while Rune runs, for every tab, and are not written, as the
     * snippet's offer to undo is not.
     */
    override var searchOpen: Boolean by mutableStateOf(false)
    override var lastSearch: String by mutableStateOf("")

    /** [snippet], deleted from [index] in the list, which Undo puts back there. */
    class DeletedSnippet(val snippet: Snippet, val index: Int) {
        val message: String get() = "Deleted ${snippet.trigger}"
    }

    /**
     * The snippet deleted last, while Undo is offered for it, until the offer expires, another is deleted, or Rune leaves the screen. The deletion is kept at
     * once, so that the editor stops offering the snippet at once, and Undo keeps the list with the snippet put back. The offer is
     * held here, beside the snippets, so that it outlives the activity being made again, as for a change of theme.
     */
    var deletedSnippet: DeletedSnippet? by mutableStateOf(null)
        private set

    /** Deletes the snippet at [index], offering Undo. */
    fun deleteSnippet(index: Int) {
        val list = snippets
        if (index !in list.indices) return
        deletedSnippet = DeletedSnippet(list[index], index)
        snippets = list.filterIndexed { at, _ -> at != index }
    }

    /** Puts the snippet deleted last back where it was, or at the end if the list has since grown shorter, and ends the offer. */
    fun undoDeleteSnippet() {
        val deleted = deletedSnippet ?: return
        deletedSnippet = null
        val list = snippets.toMutableList()
        list.add(deleted.index.coerceAtMost(list.size), deleted.snippet)
        snippets = list
    }

    /** Ends [offer] if it is still the one offered. */
    fun expire(offer: DeletedSnippet) {
        if (deletedSnippet === offer) deletedSnippet = null
    }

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

    /**
     * The snippets kept: those this build can read, [readable], with their file types in lower case, so that one edited by hand to
     * `MD` still matches; and those it cannot, [unreadable], such as one with a part added by a later build, as they were written, so
     * that writing the preferences again keeps them for a build that can read them.
     */
    private data class KeptSnippetList(val readable: List<Snippet>, val unreadable: List<JsonElement> = emptyList())

    /** The snippets as one JSON array: those [KeptSnippetList] can read, then those it cannot, each read on its own. */
    private object KeptSnippets : KSerializer<KeptSnippetList> {
        private val list = ListSerializer(JsonElement.serializer())
        override val descriptor = list.descriptor

        override fun serialize(encoder: Encoder, value: KeptSnippetList) {
            val json = (encoder as JsonEncoder).json
            list.serialize(encoder, value.readable.map { json.encodeToJsonElement(Snippet.serializer(), it) } + value.unreadable)
        }

        override fun deserialize(decoder: Decoder): KeptSnippetList {
            val json = (decoder as JsonDecoder).json
            val array = decoder.decodeJsonElement() as? JsonArray ?: return KeptSnippetList(Snippet.DEFAULTS)
            val readable = ArrayList<Snippet>()
            val unreadable = ArrayList<JsonElement>()
            for (element in array) {
                val snippet =
                    try {
                        json.decodeFromJsonElement(Snippet.serializer(), element)
                    } catch (_: SerializationException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                if (snippet == null) unreadable += element else readable += snippet.copy(types = snippet.types.map { it.lowercase(Locale.ROOT) })
            }
            return KeptSnippetList(readable, unreadable)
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
