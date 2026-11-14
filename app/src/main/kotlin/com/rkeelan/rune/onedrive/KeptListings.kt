package com.rkeelan.rune.onedrive

import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import android.os.Handler
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.graph.GraphItem
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.runeLog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * A step on the way from the drive's root to a folder in OneDrive: the root itself when [itemId] is null, which Graph's root
 * call finds, or else the folder that [driveId] and [itemId] name, as Graph gave them. [name] is what the picker calls it.
 */
@Serializable
data class FolderStep(val name: String, val driveId: String? = null, val itemId: String? = null) : java.io.Serializable {
    /** The folder Graph lists, or null for the root, which Graph's root call finds first. */
    val ref: ItemRef? get() = itemId?.let { ItemRef(checkNotNull(driveId) { "A folder with an item ID names its drive" }, it) }

    /** What its listing is kept under: `root`, or the folder's key (see [OneDriveKey]), so that the same folder always has the same. */
    val key: String get() = ref?.key ?: ROOT_KEY

    companion object {
        const val ROOT_KEY = "root"

        /** The drive's root, which the picker calls OneDrive. */
        val ROOT = FolderStep("OneDrive")
    }
}

/**
 * An item in a folder's listing, with what the picker shows of it: for a file, its [size] and the time it was last [modified], in
 * milliseconds since the epoch; for a folder, how many items it holds, [childCount].
 */
@Serializable
data class ListedItem(
    val name: String,
    val driveId: String,
    val itemId: String,
    val isFolder: Boolean,
    val size: Long = 0,
    val modified: Long? = null,
    val childCount: Int? = null,
) {
    /** The step into this item, if it is a folder. */
    val step: FolderStep get() = FolderStep(name, driveId, itemId)

    /** The item's key (see [OneDriveKey]). */
    val key: String get() = OneDriveKey.of(driveId, itemId)
}

/** A folder's [items] as Graph listed them at [listedAt], in milliseconds since the epoch: its folders, then its files, each by name. */
@Serializable
class Listing(val items: List<ListedItem>, val listedAt: Long) {
    companion object {
        /**
         * [items] as the picker lists them, at [now]: folders, then files, each sorted by name as the phone's language sorts, whatever
         * its case, and with the numbers in names in order, so that "Ch2-Seq1.mdx" comes before "Ch10-Seq1.mdx".
         */
        fun of(items: List<GraphItem>, now: Long): Listing {
            val collator = (Collator.getInstance() as RuleBasedCollator).apply {
                strength = Collator.SECONDARY
                setNumericCollation(true)
            }
            val listed = items.map {
                ListedItem(it.name, it.ref.driveId, it.ref.itemId, it.isFolder, it.stamp.size ?: 0, it.stamp.lastModified, it.childCount)
            }
            val byName = compareBy<ListedItem, String>(collator) { it.name }.thenBy { it.name }
            return Listing(listed.filter { it.isFolder }.sortedWith(byName) + listed.filterNot { it.isFolder }.sortedWith(byName), now)
        }
    }
}

/**
 * The folder listings the picker keeps, so that a folder listed before appears at once and can be shown without a network, and
 * [last], the way to the last folder entered, where Open starts. Each listing is a small JSON file in `listings` in [dir], named by
 * a hash of its folder's key, and the way to the last folder is `picker.json` in [dir]. Only Sign out deletes them, with [clear];
 * a sign-in that ends otherwise, as when it expires, leaves them, so that signing in again shows the folders at once.
 *
 * Its state is read and changed on the main thread. Its files are read and written on [files], a single thread, so that the main
 * thread never waits on storage and a deletion follows every write asked for before it; what they bring is posted to [main].
 * Listings are read only when a folder needs them, not as the app starts.
 */
@Stable
class KeptListings(private val dir: File, private val files: Executor, private val main: Handler) {
    private val listingsDir = File(dir, "listings")
    private val pickerFile = File(dir, "picker.json")

    private val listings = mutableStateMapOf<String, Listing>()

    // The keys of folders whose files have been looked for and are not there, so that they are not looked for again.
    private val absent = HashSet<String>()

    /** The way from the root to the last folder entered, the root first, or null if none has been since the last Sign out. */
    var last: List<FolderStep>? by mutableStateOf(null)
        private set

    /** Whether any listing is kept, which while Rune is not signed in means a sign-in ended other than by Sign out. */
    var holdsListings: Boolean by mutableStateOf(false)
        private set

    /** Counts [clear]s, so that a listing asked for before one is not kept after it. */
    var generation: Int = 0
        private set

    private var loaded = false
    private val onLoaded = ArrayList<() -> Unit>()

    init {
        files.execute {
            val last = read<PickerFile>(pickerFile)?.last?.takeIf { it.isNotEmpty() }
            val holds = listingsDir.list()?.isNotEmpty() == true
            main.post {
                this.last = last
                holdsListings = holdsListings || holds
                loaded = true
                onLoaded.toList().forEach { it() }
                onLoaded.clear()
            }
        }
    }

    /** Runs [action] once [last] has been read, at once if it has. */
    fun whenLoaded(action: () -> Unit) {
        if (loaded) action() else onLoaded += action
    }

    /** The listing kept for [folder], if it is kept and has been read (see [load]). */
    operator fun get(folder: FolderStep): Listing? = listings[folder.key]

    /** A listing that has been read and holds the item [key] names, if one has, which is that of the folder the item is in. */
    fun holding(key: String): Listing? = listings.values.firstOrNull { listing -> listing.items.any { it.key == key } }

    /**
     * The folder whose listing, among those read, holds the item [key] names, if one does and its IDs as Graph gave them are known:
     * the root, or a folder that another listing read holds.
     */
    fun folderHolding(key: String): FolderStep? {
        val folder = listings.entries.firstOrNull { (_, listing) -> listing.items.any { it.key == key } }?.key ?: return null
        if (folder == FolderStep.ROOT_KEY) return FolderStep.ROOT
        return listings.values.firstNotNullOfOrNull { listing -> listing.items.firstOrNull { it.isFolder && it.key == folder } }?.step
    }

    /**
     * The way from the root to the folder [key] names, as the listings read give it, each folder found in its parent's listing, or
     * null if one on the way is in none of them.
     */
    fun chainTo(key: String): List<FolderStep>? {
        val steps = ArrayList<FolderStep>()
        var at = key
        while (at != FolderStep.ROOT_KEY) {
            if (steps.size > MAX_DEPTH) return null
            val parent = listings.entries.firstOrNull { (_, listing) -> listing.items.any { it.isFolder && it.key == at } } ?: return null
            steps += parent.value.items.first { it.isFolder && it.key == at }.step
            at = parent.key
        }
        return listOf(FolderStep.ROOT) + steps.reversed()
    }

    /** Reads the listings kept for [folders] that have not been read, and then runs [then], at once if there are none to read. */
    fun load(folders: List<FolderStep>, then: () -> Unit = {}) {
        val unread = folders.map { it.key }.distinct().filter { it !in listings && it !in absent }
        if (unread.isEmpty()) return then()
        val generation = generation
        files.execute {
            val read = unread.associateWith { key -> read<ListingFile>(fileFor(key))?.takeIf { it.key == key }?.listing }
            main.post {
                if (this.generation == generation) {
                    for ((key, listing) in read) {
                        if (listing == null) {
                            absent += key
                        } else if (key !in listings) {
                            listings[key] = listing
                        }
                    }
                }
                then()
            }
        }
    }

    /** Keeps [listing] as [folder]'s, in place of any it had. */
    fun keep(folder: FolderStep, listing: Listing) {
        val key = folder.key
        listings[key] = listing
        absent -= key
        holdsListings = true
        val file = fileFor(key)
        files.execute { write(file, ListingFile(key, listing)) }
    }

    /** Forgets [folder]'s listing, as for a folder no longer in OneDrive. */
    fun drop(folder: FolderStep) {
        val key = folder.key
        listings -= key
        absent += key
        val file = fileFor(key)
        files.execute { file.delete() }
    }

    /** Remembers [chain], the way from the root to a folder just entered, as the last folder entered, or forgets it if it is empty. */
    fun remember(chain: List<FolderStep>) {
        val kept = chain.takeIf { it.isNotEmpty() }
        if (kept == last) return
        last = kept
        files.execute { if (kept == null) pickerFile.delete() else write(pickerFile, PickerFile(kept)) }
    }

    /** Deletes every listing and the last folder entered, as Sign out does, and completes once their files are gone. */
    fun clear(): CompletableFuture<Void> {
        generation++
        listings.clear()
        absent.clear()
        last = null
        holdsListings = false
        return CompletableFuture.runAsync({
            try {
                listingsDir.deleteRecursively()
                pickerFile.delete()
            } catch (e: Exception) {
                runeLog("could not delete the kept listings: ${e.javaClass.simpleName}")
            }
        }, files)
    }

    private fun fileFor(key: String): File = File(listingsDir, "${hash(key)}.json")

    private inline fun <reified T> read(file: File): T? = try {
        if (file.exists()) json.decodeFromString<T>(file.readText()) else null
    } catch (e: Exception) {
        // A damaged file is as good as none: the folder is listed again.
        runeLog("could not read ${file.name}: ${e.javaClass.simpleName}")
        null
    }

    /** Writes [value] beside [file] and renames it into place, so that a crash mid-write never leaves half a file. */
    private inline fun <reified T> write(file: File, value: T) {
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(json.encodeToString(value))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            runeLog("could not write ${file.name}: ${e.javaClass.simpleName}")
        }
    }

    @Serializable
    private class ListingFile(val key: String, val listing: Listing)

    @Serializable
    private class PickerFile(val last: List<FolderStep>)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        /** How many folders deep [chainTo] goes before giving up, in case the listings read make a loop. */
        const val MAX_DEPTH = 64

        /** The first 128 bits of [key]'s SHA-256, in hexadecimal, which a file's name can hold, as a key's `:` and `!` may not be. */
        fun hash(key: String): String = buildString {
            for (byte in MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).take(16)) {
                val b = byte.toInt() and 0xff
                append("0123456789abcdef"[b shr 4]).append("0123456789abcdef"[b and 0xf])
            }
        }
    }
}
