package com.rkeelan.rune.documents

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.runeLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executor

/**
 * A file opened before: its [key] (see [DocumentFile.key]), [name], and [location], and when it was last opened. A file in OneDrive
 * also has its drive's ID and its own, [driveId] and [itemId], as Graph gave them, which Graph's requests use, since its key holds
 * them only in lower case, and those of the folder it was last known to be in, [parentDriveId] and [parentId], if that is known,
 * where saving makes the file again once it has been deleted.
 */
@Serializable
data class RecentFile(
    val key: String,
    val name: String,
    val location: String,
    val openedAt: Long,
    val driveId: String? = null,
    val itemId: String? = null,
    val parentDriveId: String? = null,
    val parentId: String? = null,
) {
    /** The file in OneDrive this names, by its IDs as Graph gave them, if it is one. */
    val ref: ItemRef? get() = if (driveId != null && itemId != null) ItemRef(driveId, itemId) else null

    /** The folder in OneDrive the file was last known to be in, by its IDs as Graph gave them, if that is known. */
    val parent: ItemRef? get() = if (parentDriveId != null && parentId != null) ItemRef(parentDriveId, parentId) else null

    companion object {
        /** [document] as a recent file, opened at [openedAt]. */
        fun of(document: DocumentFile, openedAt: Long): RecentFile {
            val onedrive = document as? OneDriveFile
            val ref = onedrive?.ref
            val parent = onedrive?.parent
            return RecentFile(document.key, document.name, document.location, openedAt, ref?.driveId, ref?.itemId, parent?.driveId, parent?.itemId)
        }
    }
}

/**
 * The files opened most recently, most recent first, kept in a small JSON file. It is read once, when the app starts, and written
 * on [writer] after each change, so that the main thread never waits on storage.
 */
@Stable
class Recents(private val file: File, private val writer: Executor, private val limit: Int = 50) {
    var files: List<RecentFile> by mutableStateOf(read(file))
        private set

    /** Records that [document] was opened at [now], moving it to the top. */
    fun opened(document: DocumentFile, now: Long = System.currentTimeMillis()) {
        update(listOf(RecentFile.of(document, now)) + files.filter { it.key != document.key })
    }

    /**
     * Records [document]'s name as it now is, and for a file in OneDrive the folder it is in, as when its provider has been asked
     * for them, without moving it.
     */
    fun renamed(document: DocumentFile) = update(files.map { if (it.key == document.key) RecentFile.of(document, it.openedAt).withParentOf(it) else it })

    /** Records that the file [key] names is now called [name], without moving it. */
    fun renamed(key: String, name: String) = update(files.map { if (it.key == key) it.copy(name = name) else it })

    /**
     * Records that the file [from] named is now [document], under a key of its own, in [from]'s place and with its time, as when its
     * document has been moved to it. An entry already under [document]'s key is dropped.
     */
    fun moved(from: String, document: DocumentFile) {
        update(files.filter { it.key != document.key }.map { if (it.key == from) RecentFile.of(document, it.openedAt) else it })
    }

    /** Forgets [key], as for a file that can no longer be opened. */
    fun forget(key: String) = update(files.filter { it.key != key })

    private fun update(list: List<RecentFile>) {
        val kept = list.take(limit)
        files = kept
        writer.execute { write(file, kept) }
    }

    private companion object {
        /** This, with [before]'s folder if this knows none. */
        fun RecentFile.withParentOf(before: RecentFile): RecentFile =
            if (parent == null && before.parent != null) copy(parentDriveId = before.parentDriveId, parentId = before.parentId) else this

        val json = Json { ignoreUnknownKeys = true }

        fun read(file: File): List<RecentFile> = try {
            if (file.exists()) json.decodeFromString<List<RecentFile>>(file.readText()) else emptyList()
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        }

        /** Writes [list] to a file beside [file] and renames it into place, so that a crash mid-write never leaves half a list. */
        fun write(file: File, list: List<RecentFile>) {
            val temp = File(file.parentFile, "${file.name}.tmp")
            try {
                temp.writeText(json.encodeToString(list))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                runeLog("could not write the recent files: $e")
            }
        }
    }
}
