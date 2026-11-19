package com.rkeelan.rune.documents

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.onedrive.FolderStep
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
 * where saving makes the file again once it has been deleted. [position] is where the editor was in it when Rune last left it, if
 * anywhere but the start, which opening it again returns to.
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
    val position: SavedPosition? = null,
) {
    /** The file in OneDrive this names, by its IDs as Graph gave them, if it is one. */
    val ref: ItemRef? get() = if (driveId != null && itemId != null) ItemRef(driveId, itemId) else null

    /** The folder in OneDrive the file was last known to be in, by its IDs as Graph gave them, if that is known. */
    val parent: ItemRef? get() = if (parentDriveId != null && parentId != null) ItemRef(parentDriveId, parentId) else null

    companion object {
        /** [document] as a recent file, opened at [openedAt], with the editor at [position]. */
        fun of(document: DocumentFile, openedAt: Long, position: SavedPosition? = null): RecentFile {
            val onedrive = document as? OneDriveFile
            val ref = onedrive?.ref
            val parent = onedrive?.parent
            return RecentFile(document.key, document.name, document.location, openedAt, ref?.driveId, ref?.itemId, parent?.driveId, parent?.itemId, position)
        }
    }
}

/**
 * Where the editor was in a document, as the recent files and the record of the tabs keep it: the byte offset of the block at the
 * top, [top], the wrapped [row] within it at the top of the view, [pixel] rows of pixels of that row scrolled above the top, and the
 * selection from [selectionStart] to [selectionEnd] (see [EditorPosition]). The offsets are the document's, which may no longer fit
 * the file if it has changed since.
 */
@Serializable
data class SavedPosition(val top: Long, val row: Int = 0, val pixel: Int = 0, val selectionStart: Long = 0, val selectionEnd: Long = selectionStart) {
    companion object {
        /** [position] as the editor left it, or null for the start of the document with nothing selected, which needs no keeping. */
        fun of(position: EditorPosition): SavedPosition? {
            val jump = position.jump
            val saved =
                if (jump != null) {
                    SavedPosition(jump, selectionStart = position.selectionStart, selectionEnd = position.selectionEnd)
                } else {
                    val anchor = position.anchor
                    SavedPosition(anchor.start, anchor.row, anchor.pixel, position.selectionStart, position.selectionEnd)
                }
            return saved.takeUnless { it == SavedPosition(0) }
        }
    }
}

/**
 * A folder a file was opened or made in: its [key], its [name], [location], the way to it as Home shows it, and when a file was last
 * opened or made there. A folder in OneDrive has [chain], the way to it from the drive's root, the root first, so that Rune's picker
 * can show it with Back going up from it. A folder on the phone has [uri], the folder's document URI, which Android's picker is asked
 * to start in.
 */
@Serializable
data class RecentFolder(
    val key: String,
    val name: String,
    val location: String,
    val usedAt: Long,
    val chain: List<FolderStep>? = null,
    val uri: String? = null,
) {
    /**
     * Whether this names a folder Rune can show: one on the phone, or one in OneDrive whose way from the root has at least the root,
     * and whose steps each name their drive where they name an item, as [FolderStep.ref] needs. A list damaged or edited by hand can
     * hold folders that are not, which reading it leaves out.
     */
    val isWhole: Boolean
        get() = when {
            chain != null -> chain.isNotEmpty() && chain.all { it.itemId == null || it.driveId != null }
            else -> uri != null
        }

    companion object {
        /** The folder in OneDrive at the end of [chain], used at [usedAt]. */
        fun inOneDrive(chain: List<FolderStep>, usedAt: Long): RecentFolder {
            require(chain.isNotEmpty()) { "A folder is at least the root" }
            val folder = chain.last()
            return RecentFolder(ONEDRIVE_PREFIX + folder.key, folder.name, chain.joinToString(" › ") { it.name }, usedAt, chain = chain)
        }

        /** The folder on the phone that [uri] names, called [name], with [path] the way to it, used at [usedAt]. */
        fun onPhone(uri: String, name: String, path: String, usedAt: Long): RecentFolder =
            RecentFolder(uri, name, if (path.isEmpty()) PHONE else "$PHONE · $path", usedAt, uri = uri)

        private const val ONEDRIVE_PREFIX = "onedrive-folder:"
        private const val PHONE = "This phone"
    }
}

/**
 * The files opened most recently, most recent first, kept in a small JSON file, and the folders files were last opened or made in,
 * most recent first, kept in [folderFile]. Each is read once, when the app starts, and written on [writer] after each change, so that
 * the main thread never waits on storage.
 */
@Stable
class Recents(
    private val file: File,
    private val writer: Executor,
    private val limit: Int = 50,
    private val folderFile: File = File(file.parentFile, "recent-folders.json"),
    private val folderLimit: Int = 20,
) {
    var files: List<RecentFile> by mutableStateOf(readList(file))
        private set

    var folders: List<RecentFolder> by mutableStateOf(readList<RecentFolder>(folderFile).filter { it.isWhole })
        private set

    /** Records that [document] was opened at [now], moving it, and the folder it is in if Rune knows the way there, to the top. */
    fun opened(document: DocumentFile, now: Long = System.currentTimeMillis()) {
        val position = files.firstOrNull { it.key == document.key }?.position
        update(listOf(RecentFile.of(document, now, position)) + files.filter { it.key != document.key })
        folderOf(document, now)?.let(::used)
    }

    /**
     * Records [document]'s name as it now is, and for a file in OneDrive the folder it is in, as when its provider has been asked
     * for them, without moving it.
     */
    fun renamed(document: DocumentFile) =
        update(files.map { if (it.key == document.key) RecentFile.of(document, it.openedAt, it.position).withParentOf(it) else it })

    /** Records that the file [key] names is now called [name], without moving it. */
    fun renamed(key: String, name: String) = update(files.map { if (it.key == key) it.copy(name = name) else it })

    /**
     * Records that the file [from] named is now [document], under a key of its own, in [from]'s place and with its time, as when its
     * document has been moved to it. An entry already under [document]'s key is dropped. The folder [document] is in moves to the top
     * of the folders, as one a file was made in.
     */
    fun moved(from: String, document: DocumentFile, now: Long = System.currentTimeMillis()) {
        update(files.filter { it.key != document.key }.map { if (it.key == from) RecentFile.of(document, it.openedAt, it.position) else it })
        folderOf(document, now)?.let(::used)
    }

    /**
     * Records [positions], where the editor was in each file by its key, without moving any, so that opening the file again returns
     * there. A file not among the recent files is left out.
     */
    fun remember(positions: Map<String, SavedPosition?>) {
        if (files.none { it.key in positions && it.position != positions[it.key] }) return
        update(files.map { if (it.key in positions) it.copy(position = positions[it.key]) else it })
    }

    /** Forgets [key], as for a file that can no longer be opened, or one swiped off Home. */
    fun forget(key: String) = update(files.filter { it.key != key })

    /** Puts [recent] back at [index], as Undo does once it has been swiped off Home, unless the file has been opened since. */
    fun restore(recent: RecentFile, index: Int) {
        if (files.any { it.key == recent.key }) return
        update(files.toMutableList().apply { add(index.coerceIn(0, size), recent) })
    }

    /** Forgets the folder [key] names, as one swiped off Home. */
    fun forgetFolder(key: String) = updateFolders(folders.filter { it.key != key })

    /** Puts [folder] back at [index], as Undo does once it has been swiped off Home, unless a file has been opened in it since. */
    fun restoreFolder(folder: RecentFolder, index: Int) {
        if (folders.any { it.key == folder.key }) return
        updateFolders(folders.toMutableList().apply { add(index.coerceIn(0, size), folder) })
    }

    /**
     * Forgets the folder in OneDrive that [keys] lead to, the keys of the way to it from the root (see [FolderStep.key]), and every
     * folder in it, as when OneDrive no longer holds it.
     */
    fun forgetFoldersWithin(keys: List<String>) {
        val within = folders.filter { folder ->
            folder.chain?.let { chain -> chain.size >= keys.size && keys.indices.all { chain[it].key == keys[it] } } == true
        }
        if (within.isNotEmpty()) updateFolders(folders - within.toSet())
    }

    /** The folder [document] is in, used at [now], if Rune knows the way to it. */
    private fun folderOf(document: DocumentFile, now: Long): RecentFolder? = when (document) {
        is OneDriveFile -> chainOf(document)?.let { RecentFolder.inOneDrive(it, now) }
        is SafFile -> SafFile.folderOf(document.uri)?.let { RecentFolder.onPhone(it.uri, it.name, it.path, now) }
        else -> null
    }

    /**
     * The way to the folder [file] is in: as the picker gave it, while that is still the file's folder, or as a recent folder that is
     * the file's folder gives it, or the root, for a file in the root.
     */
    internal fun chainOf(file: OneDriveFile): List<FolderStep>? {
        file.folder?.takeIf { file.locationIsCurrent }?.let { return it }
        val parent = file.parent
        if (parent != null) folders.firstOrNull { it.chain?.lastOrNull()?.ref?.key == parent.key }?.chain?.let { return it }
        return if (file.locationIsCurrent && file.location == FolderStep.ROOT.name) listOf(FolderStep.ROOT) else null
    }

    private fun used(folder: RecentFolder) = updateFolders(listOf(folder) + folders.filter { it.key != folder.key })

    private fun update(list: List<RecentFile>) {
        val kept = list.take(limit)
        files = kept
        writer.execute { write(file, kept) }
    }

    private fun updateFolders(list: List<RecentFolder>) {
        val kept = list.take(folderLimit)
        folders = kept
        writer.execute { write(folderFile, kept) }
    }

    private companion object {
        /** This, with [before]'s folder if this knows none. */
        fun RecentFile.withParentOf(before: RecentFile): RecentFile =
            if (parent == null && before.parent != null) copy(parentDriveId = before.parentDriveId, parentId = before.parentId) else this

        val json = Json { ignoreUnknownKeys = true }

        inline fun <reified T> readList(file: File): List<T> = try {
            if (file.exists()) json.decodeFromString<List<T>>(file.readText()) else emptyList()
        } catch (_: IOException) {
            emptyList()
        } catch (_: SerializationException) {
            emptyList()
        }

        /** Writes [list] to a file beside [file] and renames it into place, so that a crash mid-write never leaves half a list. */
        inline fun <reified T> write(file: File, list: List<T>) {
            val temp = File(file.parentFile, "${file.name}.tmp")
            try {
                temp.writeText(json.encodeToString(list))
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                runeLog("could not write ${file.name}: $e")
            }
        }
    }
}
