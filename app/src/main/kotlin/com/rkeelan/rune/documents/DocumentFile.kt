package com.rkeelan.rune.documents

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.rkeelan.rune.core.ByteSource
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** A file's size and last-modified time, which tell whether it has changed since it was opened. Either is null if unknown. */
data class FileStamp(val size: Long?, val lastModified: Long?) {
    /** Whether [other] differs in anything both stamps know. */
    fun differsFrom(other: FileStamp): Boolean = (size != null && other.size != null && size != other.size) ||
        (lastModified != null && other.lastModified != null && lastModified != other.lastModified)
}

/**
 * A file Rune can open: one from the Storage Access Framework, or, in the dev flavour, one named by its path. [key] names it in
 * the screens and the recent files: a content URI, or a path.
 *
 * A file from another app is reached through that app's document provider, which can take any time to answer, or never answer
 * at all, as one restarting after Android killed it for not responding does. So nothing that asks the provider runs on the main
 * thread. The calls that take a [CancellationSignal] ask the provider to give up once it is cancelled, which a provider may
 * ignore; they then throw [android.os.OperationCanceledException].
 */
interface DocumentFile {
    val key: String

    /** The file's name, such as "Log.md". A file from a provider has a stand-in, from its URI, until [describe] has asked for it. */
    val name: String

    /** Where the file is, such as "Download/rune-test" or "OneDrive", which never needs the provider. */
    val location: String

    /** The name whose extension gives the file's type, which its highlighting and font follow: its [name], unless it goes by another. */
    val typeName: String get() = name

    /** Asks for the file's [name], so that it gives the name from then on. */
    fun describe(cancel: CancellationSignal? = null)

    /** Opens the file for positional reads. */
    fun open(cancel: CancellationSignal? = null): ByteSource

    /** The file's stamp as it is now, or null if it cannot be found. */
    fun stamp(cancel: CancellationSignal? = null): FileStamp?

    /** Opens the file for writing from its start, truncated, as saving needs. */
    fun openForWriting(cancel: CancellationSignal? = null): Writing

    companion object {
        /** The file that [key], a content URI or a path, names. */
        fun of(context: Context, key: String): DocumentFile = if (key.startsWith("content:")) SafFile(context, key.toUri()) else PathFile(File(key))

        /** The name of the file [key] names as far as the key tells it, which for a content URI is a stand-in until its provider is asked. */
        fun nameOf(key: String): String = if (key.startsWith("content:")) SafFile.nameFrom(key.toUri()) else File(key).name
    }
}

/** A file from another app, through the Storage Access Framework. */
class SafFile(context: Context, val uri: Uri) : DocumentFile {
    private val resolver: ContentResolver = context.contentResolver
    private val packageManager = context.packageManager

    override val key: String = uri.toString()

    @Volatile
    private var displayName: String? = null

    override val name: String get() = displayName ?: nameFrom(uri)

    override val location: String by lazy { folderOf(uri) ?: providerLabel() }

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

    override fun openForWriting(cancel: CancellationSignal?): Writing {
        // "wt" rather than "w": on some providers "w" does not truncate, leaving the end of a longer old file in place.
        val descriptor = resolver.openFileDescriptor(uri, "wt", cancel) ?: throw FileNotFoundException("No file descriptor for $uri")
        return Writing(ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) { why -> descriptor.closeWithError(why) }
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

        /** The folder of a file in shared storage, whose document ids are a volume and a path ("primary:Download/a.md"). */
        private fun folderOf(uri: Uri): String? {
            if (uri.authority != "com.android.externalstorage.documents") return null
            val id = try {
                DocumentsContract.getDocumentId(uri)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return id.substringAfter(':').substringBeforeLast('/', "").ifEmpty { "Internal storage" }
        }
    }
}

/** A file named by its path, which the dev flavour opens from its launch extras and debug commands. */
class PathFile(private val file: File) : DocumentFile {
    override val key: String = file.path
    override val name: String = file.name
    override val location: String = file.parent.orEmpty()

    override fun describe(cancel: CancellationSignal?) = Unit

    override fun open(cancel: CancellationSignal?): ByteSource = DescriptorByteSource(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))

    override fun stamp(cancel: CancellationSignal?): FileStamp? = if (file.exists()) FileStamp(file.length(), file.lastModified()) else null

    override fun openForWriting(cancel: CancellationSignal?): Writing = Writing(file.outputStream())
}

/**
 * A file open for writing, from [DocumentFile.openForWriting]. Closing it keeps what was written; [abandon] closes it with an
 * error instead, which tells a provider that gave a reliable pipe that the write did not finish, so that it need not keep what
 * arrived. Other files are simply closed.
 */
class Writing(private val out: OutputStream, private val closeWithError: (String) -> Unit = {}) : OutputStream() {
    private var closed = false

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
        runCatching { closeWithError(why) }
        runCatching { out.close() }
    }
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
