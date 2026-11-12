package com.rkeelan.rune.core.graph

import com.rkeelan.rune.core.FileStamp
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.format.DateTimeParseException

/** Names an item in OneDrive by its drive's ID and its own, as Graph gave them, which Graph's requests use unchanged. */
data class ItemRef(val driveId: String, val itemId: String) {
    /** The key of the file this names, which finds its journal (see [OneDriveKey]). */
    val key: String get() = OneDriveKey.of(driveId, itemId)
}

/**
 * A file or folder in OneDrive, with what the picker shows of it and what stamps a file. [stamp] holds its size, its last-modified
 * time in milliseconds since the epoch, and its `cTag` as its tag, which changes with a file's content and not with a rename;
 * Graph gives a folder no `cTag`. [quickXorHash] is the only hash Graph gives for every file in a personal OneDrive. [childCount]
 * is how many items a folder holds, and null for a file. [eTag] changes with any change to the item, its name included, and is what
 * a rename sends in `If-Match`.
 */
data class GraphItem(
    val ref: ItemRef,
    val name: String,
    val isFolder: Boolean,
    val parent: ItemRef?,
    val stamp: FileStamp,
    val quickXorHash: String?,
    val childCount: Int? = null,
    val eTag: String? = null,
)

/**
 * The key of a file in OneDrive, `onedrive:<driveId>/<itemId>`, by which its journal is found, so that the same file always
 * gives the same key.
 *
 * Graph does not give a personal drive's ID the same way twice. Its endpoints have given the same drive's ID in upper case and
 * in lower case, with item IDs, which start with the drive's ID, in upper case beside a drive ID in lower case
 * (https://github.com/OneDrive/onedrive-api-docs/issues/1902, June 2025). And they have given 16-digit drive IDs with their
 * leading zeros dropped: abraunegg/onedrive 2.5.4, February 2025, pads them back to 16 digits. So the key holds the IDs in lower
 * case, with the drive's ID, and the one that starts an item's ID before its `!`, zero-padded to 16 digits.
 */
object OneDriveKey {
    private const val DRIVE_ID_DIGITS = 16
    private const val PREFIX = "onedrive:"

    fun of(driveId: String, itemId: String): String = "$PREFIX${driveId(driveId)}/${itemId(itemId)}"

    /** Whether [key] is a OneDrive file's key. */
    fun isKey(key: String): Boolean = key.startsWith(PREFIX)

    /**
     * The drive and item [key] names, with the IDs as the key holds them, in lower case and with the drive's ID padded, rather
     * than as Graph gave them; or null if [key] is not a OneDrive file's key.
     */
    fun refOf(key: String): ItemRef? {
        if (!isKey(key)) return null
        val slash = key.indexOf('/', PREFIX.length)
        if (slash <= PREFIX.length || slash == key.lastIndex) return null
        return ItemRef(key.substring(PREFIX.length, slash), key.substring(slash + 1))
    }

    /** [id] in lower case, and zero-padded to 16 digits if it is a shorter run of hexadecimal digits, as a personal drive's is. */
    internal fun driveId(id: String): String {
        val lower = id.lowercase()
        return if (lower.length < DRIVE_ID_DIGITS && lower.isNotEmpty() && lower.all { it in '0'..'9' || it in 'a'..'f' }) {
            lower.padStart(DRIVE_ID_DIGITS, '0')
        } else {
            lower
        }
    }

    /** [id] in lower case, with the drive's ID that starts a personal item's ID, before its `!`, normalised as [driveId] does. */
    internal fun itemId(id: String): String {
        val bang = id.indexOf('!')
        return if (bang < 0) id.lowercase() else driveId(id.substring(0, bang)) + id.substring(bang).lowercase()
    }
}

@Serializable
internal class WireItem(
    val id: String,
    val name: String = "",
    val size: Long? = null,
    val lastModifiedDateTime: String? = null,
    val cTag: String? = null,
    val eTag: String? = null,
    val folder: WireFolder? = null,
    val file: WireFile? = null,
    val parentReference: WireReference? = null,
    // A credential, like the access token: never logged.
    @SerialName("@microsoft.graph.downloadUrl") val downloadUrl: String? = null,
) {
    /** The item, whose drive is [driveId] if Graph names none. */
    fun toItem(driveId: String): GraphItem {
        val drive = parentReference?.driveId ?: driveId
        return GraphItem(
            ref = ItemRef(drive, id),
            name = name,
            isFolder = folder != null,
            parent = parentReference?.id?.let { ItemRef(drive, it) },
            stamp = FileStamp(size, lastModifiedDateTime?.let(::epochMillis), cTag),
            quickXorHash = file?.hashes?.quickXorHash,
            childCount = folder?.childCount,
            eTag = eTag,
        )
    }
}

@Serializable
internal class WireFolder(val childCount: Int = 0)

@Serializable
internal class WireFile(val hashes: WireHashes? = null)

@Serializable
internal class WireHashes(val quickXorHash: String? = null)

@Serializable
internal class WireReference(val driveId: String? = null, val id: String? = null)

@Serializable
internal class WirePage(val value: List<WireItem> = emptyList(), @SerialName("@odata.nextLink") val nextLink: String? = null)

@Serializable
internal class WireDrive(val id: String)

private fun epochMillis(time: String): Long? = try {
    Instant.parse(time).toEpochMilli()
} catch (_: DateTimeParseException) {
    null
}
