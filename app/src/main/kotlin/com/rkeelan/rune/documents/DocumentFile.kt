package com.rkeelan.rune.documents

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import androidx.core.net.toUri
import com.rkeelan.rune.RuneApplication
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.runeLog
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path

/**
 * A file Rune can open: one from the Storage Access Framework, one in OneDrive, or, in the dev flavour, one named by its path.
 * [key] names it in the screens and the recent files: a content URI, a OneDrive file's key (`onedrive:<driveId>/<itemId>`), or a
 * path.
 *
 * A file from another app is reached through that app's document provider, which can take any time to answer, or never answer
 * at all, as one restarting after Android killed it for not responding does. So nothing that asks the provider runs on the main
 * thread. The calls that take a [CancellationSignal] ask the provider to give up once it is cancelled, which a provider may
 * ignore; they then throw [android.os.OperationCanceledException].
 */
interface DocumentFile {
    val key: String

    /**
     * The file's name, such as "Log.md". A file from a provider goes by the name it was last known by, as the recent files remember
     * it, or else a stand-in from its URI, until [describe] has asked for it.
     */
    val name: String

    /** Where the file is, such as "Download/rune-test" or "OneDrive", which never needs the provider. */
    val location: String

    /** The name whose extension gives the file's type, which its highlighting and font follow: its [name], unless it goes by another. */
    val typeName: String get() = name

    /** Where a change to the file is made, as the line under a document's name says it: "on disk", or "on OneDrive". */
    val changedWhere: String get() = "on disk"

    /**
     * What the screens say when opening the file failed with [e], if the file has words of its own for it: a
     * [CannotOpenException]'s message, which names the file, or null to say what [e] says.
     */
    fun failureMessage(e: Exception): String? = (e as? CannotOpenException)?.message

    /** Asks for the file's [name], so that it gives the name from then on. */
    fun describe(cancel: CancellationSignal? = null)

    /** Opens the file for positional reads. */
    fun open(cancel: CancellationSignal? = null): ByteSource

    /** The file's stamp as it is now, or null if it cannot be found or asked for now, as without access to it. */
    fun stamp(cancel: CancellationSignal? = null): FileStamp?

    /**
     * Whether [write] replaces the file whole or not at all, so that a write that stops part way, failed or cancelled, leaves the
     * file as it was. A file opened for writing with truncation, as a SAF file is, is not written whole: a write that stops part
     * way can leave it empty, or holding part of what was written.
     */
    val writesWhole: Boolean get() = false

    /**
     * Whether [write] itself finds a change made to the file since the stamp it is given, as OneDrive does as an upload creates its
     * session, so that a save need not ask for the file's stamp first. Checking the stamp before writing instead would let a change
     * made in between be overwritten.
     */
    val checksAsItWrites: Boolean get() = false

    /**
     * Writes [from] over the file, as saving does, and returns the file's stamp afterwards, or null if it cannot be found. Tells
     * [progress] how much it has written, and once the file holds the whole of [from], that it is written, before it asks for the
     * stamp. Once [cancel] is cancelled, it makes no further call to the provider and no further write, and throws
     * [OperationCanceledException]; a provider that honours the signal can throw it sooner.
     *
     * A file that [checksAsItWrites] writes only while it is as [recorded], its stamp when it was opened or last saved, says, and
     * otherwise throws [FileChangedException]. Other files ignore it, since a save compares their stamps before it writes.
     *
     * A file on the device is forced to storage before the write says it is written, unless its provider gives a descriptor that
     * cannot be forced, so that a power cut after the write cannot leave it empty or partial.
     *
     * A write that throws [FileUnchangedException] has left the file as it was. One that throws [WriteUnconfirmedException] has left
     * it whole, as it was or as written. Any other that stops part way can leave it partial, unless the file [writesWhole].
     */
    fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?): FileStamp?

    /**
     * Whether the file now holds what its last write sent, for a write whose outcome was unknown: one that threw
     * [WriteUnconfirmedException], or was cancelled once [WriteProgress.committing] had let it go on. Returns the file's stamp if
     * it does, and null if it does not, if it cannot tell, or if no write of its was unconfirmed. Asks the file, so call it off
     * the main thread.
     */
    fun holdsUnconfirmedWrite(cancel: CancellationSignal? = null): FileStamp? = null

    companion object {
        /**
         * The file that [key], a content URI, a OneDrive file's key, or a path, names, which goes by the name [recent] remembers for
         * it, if it was opened before. A file in OneDrive is reached by the IDs [recent] remembers as Graph gave them, or else by those
         * its key holds.
         */
        fun of(context: Context, key: String, recent: RecentFile? = null): DocumentFile = when {
            OneDriveKey.isKey(key) -> (context.applicationContext as RuneApplication).oneDriveFile(key, recent)
            key.startsWith("content:") -> SafFile(context, key.toUri(), recent?.name)
            else -> PathFile(File(key))
        }

        /** The name of the file [key] names as far as the key tells it, which for a content URI is a stand-in until its provider is asked. */
        fun nameOf(key: String): String = when {
            OneDriveKey.isKey(key) -> OneDriveFile.STAND_IN_NAME
            key.startsWith("content:") -> SafFile.nameFrom(key.toUri())
            else -> File(key).name
        }
    }
}

/** A file that could not be opened, for the reason its message gives in full, naming the file, as the screens show it. */
class CannotOpenException(message: String) : IOException(message)

/** What [DocumentFile.write] tells of how far it has got. */
interface WriteProgress {
    /** [done] of the [total] bytes have been written. */
    fun wrote(done: Long, total: Long)

    /** The file holds the whole of what was written, and the write asks for the file's new stamp next. */
    fun written()

    /** Forcing what was written to storage took [millis], or, if null, the file could not be forced. */
    fun forced(millis: Long?) = Unit

    /**
     * The write of a file written whole is about to send what completes it, which the file may then take at any moment, whatever
     * becomes of the answer. Returns false once the write has been cancelled, when it stops without sending it. From then until
     * the write returns, a Cancel cannot tell whether the file holds what was written.
     */
    fun committing(): Boolean = true
}

/** A write that failed before it changed the file, such as one refused for want of access, and left the file as it was. */
open class FileUnchangedException(message: String?, cause: Throwable?) : IOException(message, cause) {
    constructor(cause: Throwable) : this(cause.message, cause)
}

/** A write refused because the file has changed since the stamp it was given, as OneDrive's 412 says, which left the file as it was. */
class FileChangedException : FileUnchangedException("The file has changed since its stamp was recorded", null)

/** A write refused because the file is no longer there, as OneDrive's 404 says, which changed nothing. */
class FileDeletedException : FileUnchangedException("The file is no longer there", null)

/**
 * A write that failed before it changed the file, for the reason its message gives in full, as the line under a document's name
 * says it.
 */
class CannotSaveException(message: String) : FileUnchangedException(message, null)

/**
 * A write whose outcome is unknown, though the file, written whole, is whole either way: it holds what it held or what was
 * written. Its message says so in full, as the line under a document's name says it.
 */
class WriteUnconfirmedException(message: String) : IOException(message)

/**
 * A file from another app, through the Storage Access Framework, which goes by [lastName], the name it was last known by, if that
 * is known, until [describe] asks its provider.
 */
class SafFile(context: Context, val uri: Uri, private val lastName: String? = null) : DocumentFile {
    private val resolver: ContentResolver = context.contentResolver
    private val packageManager = context.packageManager

    override val key: String = uri.toString()

    @Volatile
    private var displayName: String? = null

    override val name: String get() = displayName ?: lastName ?: nameFrom(uri)

    override val location: String by lazy { pathOf(uri) ?: providerLabel() }

    override fun describe(cancel: CancellationSignal?) {
        if (displayName == null) displayName = query(OpenableColumns.DISPLAY_NAME, cancel)
    }

    override fun open(cancel: CancellationSignal?): ByteSource {
        val descriptor = resolver.openFileDescriptor(uri, "r", cancel) ?: throw FileNotFoundException("No file descriptor for $uri")
        return DescriptorByteSource(descriptor)
    }

    override fun stamp(cancel: CancellationSignal?): FileStamp? = try {
        val columns = arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        resolver.query(uri, columns, null, null, null, cancel)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                fun long(column: Int) = if (column < 0 || cursor.isNull(column)) null else cursor.getLong(column)
                FileStamp(
                    long(cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)),
                    long(cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)),
                )
            }
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        // A provider that does not know the columns of a document.
        null
    }

    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?): FileStamp? =
        writeThrough(from, cancel, progress, ::openForWriting)

    /**
     * Opens the file for writing from its start, truncated. Android checks Rune's access to the file in the provider's process, in
     * `ContentProvider.Transport`, before the provider's own `openFile` or `openDocument` runs, so the [SecurityException] of a
     * grant that has lapsed comes before the provider has truncated anything.
     */
    private fun openForWriting(cancel: CancellationSignal): Writing {
        val descriptor =
            try {
                // "wt" rather than "w": on some providers "w" does not truncate, leaving the end of a longer old file in place.
                resolver.openFileDescriptor(uri, "wt", cancel)
            } catch (e: SecurityException) {
                throw FileUnchangedException(e)
            } ?: throw FileNotFoundException("No file descriptor for $uri")
        // A provider that writes the file itself, as one for a file in the cloud can, gives a pipe, which has no size and cannot be
        // forced; the provider decides when its file reaches storage.
        val forcible = if (descriptor.statSize >= 0) descriptor.fileDescriptor else null
        return Writing(ParcelFileDescriptor.AutoCloseOutputStream(descriptor), forcible) { why -> descriptor.closeWithError(why) }
    }

    private fun query(column: String, cancel: CancellationSignal?): String? = try {
        resolver.query(uri, arrayOf(column), null, null, null, cancel)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun providerLabel(): String {
        val authority = uri.authority ?: return ""
        return packageManager.resolveContentProvider(authority, 0)?.loadLabel(packageManager)?.toString() ?: authority
    }

    companion object {
        /** A stand-in for the name of the file [uri] names, from the URI alone. */
        internal fun nameFrom(uri: Uri): String = uri.lastPathSegment?.substringAfterLast('/') ?: uri.toString()

        /** The way to the folder of a file in shared storage ("Download/rune-test"), or "Internal storage" for one at its root. */
        private fun pathOf(uri: Uri): String? = folderOf(uri)?.path?.ifEmpty { INTERNAL_STORAGE }

        /**
         * The folder of a file in shared storage, whose document IDs are a volume and a path ("primary:Download/a.md"), as a document
         * URI that Android's picker can be asked to start in, or null for a file of any other provider, whose folder its URI does not
         * tell.
         */
        fun folderOf(uri: Uri): PhoneFolder? {
            val authority = uri.authority
            if (authority != EXTERNAL_STORAGE) return null
            val id = try {
                DocumentsContract.getDocumentId(uri)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (':' !in id) return null
            val volume = id.substringBefore(':')
            val path = id.substringAfter(':').substringBeforeLast('/', "")
            val folder = DocumentsContract.buildDocumentUri(authority, "$volume:$path")
            return PhoneFolder(folder.toString(), path.substringAfterLast('/').ifEmpty { INTERNAL_STORAGE }, path)
        }

        private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
        private const val INTERNAL_STORAGE = "Internal storage"
    }
}

/** A folder in the phone's shared storage: its document [uri], its [name], and [path], the way to it from its volume's root. */
data class PhoneFolder(val uri: String, val name: String, val path: String) : java.io.Serializable

/** A file named by its path, which the dev flavour opens from its launch extras and debug commands. */
class PathFile(private val file: File) : DocumentFile {
    override val key: String = file.path
    override val name: String = file.name
    override val location: String = file.parent.orEmpty()

    override fun describe(cancel: CancellationSignal?) = Unit

    override fun open(cancel: CancellationSignal?): ByteSource = DescriptorByteSource(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))

    override fun stamp(cancel: CancellationSignal?): FileStamp? = if (file.exists()) FileStamp(file.length(), file.lastModified()) else null

    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?): FileStamp? =
        writeThrough(from, cancel, progress) {
            // A file that cannot be opened is not truncated either.
            val out =
                try {
                    file.outputStream()
                } catch (e: IOException) {
                    throw FileUnchangedException(e)
                }
            Writing(out, out.fd)
        }
}

/**
 * Writes [from] over this file, as [DocumentFile.write] describes, through the stream [open] gives, which is opened for writing
 * from the file's start, truncated, and forces it to storage ([Writing.force]) before closing it. A write cancelled or failed part
 * way closes the stream with an error ([Writing.abandon]).
 */
internal fun DocumentFile.writeThrough(from: Path, cancel: CancellationSignal, progress: WriteProgress, open: (CancellationSignal) -> Writing): FileStamp? {
    val total = Files.size(from)
    cancel.throwIfCanceled()
    open(cancel).use { out ->
        try {
            Files.newInputStream(from).use { input ->
                val buffer = ByteArray(1 shl 20)
                var done = 0L
                while (true) {
                    if (cancel.isCanceled) {
                        out.abandon("Saving was cancelled")
                        throw OperationCanceledException()
                    }
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    done += n
                    progress.wrote(done, total)
                }
            }
            // Before the write says the file is written, which lets the save be marked saved, and so the document be closed and its
            // journal, the only other copy of the edits, deleted.
            val forcing = SystemClock.elapsedRealtime()
            progress.forced(if (out.force()) SystemClock.elapsedRealtime() - forcing else null)
        } catch (e: IOException) {
            out.abandon("Saving failed: $e")
            throw e
        }
    }
    progress.written()
    cancel.throwIfCanceled()
    return stamp(cancel)
}

/**
 * A file open for writing, which [writeThrough] writes. Closing it keeps what was written; [abandon] closes it with an
 * error instead, which tells a provider that gave a reliable pipe that the write did not finish, so that it need not keep what
 * arrived. Other files are simply closed. [descriptor], if given, is the file's own descriptor, which [force] forces to storage.
 */
class Writing(private val out: OutputStream, private val descriptor: FileDescriptor? = null, private val closeWithError: (String) -> Unit = {}) :
    OutputStream() {
    private var closed = false

    /**
     * Forces what was written to storage, so that a power cut once the write has returned cannot leave the file empty or partial.
     * Returns false, having forced nothing, for a file without a [descriptor], or one whose storage cannot be forced, which says so
     * with an error such as EINVAL; the provider then decides when the file reaches storage. Throws [SyncFailedException] if forcing
     * failed otherwise, as an I/O error or a full disk makes it, when the file may not hold what was written.
     */
    fun force(): Boolean {
        val descriptor = descriptor ?: return false
        out.flush()
        try {
            descriptor.sync()
            return true
        } catch (e: SyncFailedException) {
            val errno = (e.cause as? ErrnoException)?.errno
            if (errno == null || !unforcible(errno)) throw e
            runeLog("could not force the file to storage, which its provider keeps: $e")
            return false
        }
    }

    override fun write(b: Int) = out.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

    override fun flush() = out.flush()

    override fun close() {
        if (closed) return
        closed = true
        out.close()
    }

    /** Closes the file, saying why the write did not finish. */
    fun abandon(why: String) {
        if (closed) return
        closed = true
        val _ = runCatching { closeWithError(why) }
        val _ = runCatching { out.close() }
    }

    /** Whether [errno] says that a descriptor's storage cannot be forced at all, rather than that forcing it failed. */
    private fun unforcible(errno: Int) =
        errno == OsConstants.EINVAL || errno == OsConstants.EROFS || errno == OsConstants.ENOTSUP || errno == OsConstants.EOPNOTSUPP ||
            errno == OsConstants.ENOSYS
}

/**
 * A [ByteSource] over a file descriptor, read with positional reads, which neither move a shared file pointer nor need the reads
 * in order, and which are safe from several threads. A descriptor for a pipe, which some providers give for a file in the cloud,
 * cannot be read this way, and is refused.
 */
class DescriptorByteSource(private val descriptor: ParcelFileDescriptor) : ByteSource {
    private val channel: FileChannel = FileInputStream(descriptor.fileDescriptor).channel

    override val size: Long =
        descriptor.statSize.also {
            if (it < 0) {
                descriptor.close()
                throw IOException("The provider gives this file as a stream, which Rune cannot read in place")
            }
        }

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val wanted = minOf(length.toLong(), size - position).toInt()
        return channel.read(ByteBuffer.wrap(dst, offset, wanted), position)
    }

    override fun close() {
        channel.close()
        descriptor.close()
    }
}
