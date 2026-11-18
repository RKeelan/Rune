package com.rkeelan.rune.documents

import com.rkeelan.rune.runeLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * A tab as [TabsRecord] keeps it: its file, by the identity a recent file has (see [RecentFile]), so that the tab comes back with its
 * name, its folder, and for a file in OneDrive the IDs Graph gave, whether or not the file is still among the recent files; and the
 * file its document was being moved to, [movingTo], while a move was under way, since the journal may be under either key once the
 * process has gone.
 */
@Serializable
data class RecordedTab(val file: RecentFile, val movingTo: RecentFile? = null)

/** The editor's tabs, in their order, and the key of the one it showed last, [shown], as [TabsRecord] keeps them. */
@Serializable
data class RecordedTabs(val tabs: List<RecordedTab>, val shown: String? = null)

/**
 * The editor's tabs, kept in a small JSON file, [file], so that every tab comes back after Android kills Rune, not only those whose
 * documents were edited, whose journals bring them back regardless. It is read once, as the app starts, off the main thread, and
 * written on [writer] after each change, the newest write last, so that the main thread never waits on storage.
 */
class TabsRecord(private val file: File, private val writer: Executor) {
    /** The tabs as an earlier process left them, or null if it left none, or none that can be read. Read off the main thread. */
    fun read(): RecordedTabs? = try {
        if (file.exists()) json.decodeFromString<RecordedTabs>(file.readText()) else null
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    /** Keeps [tabs], in place of what was kept before, and completes once they are kept, or could not be. */
    fun write(tabs: RecordedTabs): CompletableFuture<Void> = CompletableFuture.runAsync({
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            // Forced to storage before it takes the old record's place, so that a power cut leaves one record or the other.
            FileOutputStream(temp).use { out ->
                out.write(json.encodeToString(tabs).toByteArray())
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            runeLog("could not write ${file.name}: $e")
        }
    }, writer)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
