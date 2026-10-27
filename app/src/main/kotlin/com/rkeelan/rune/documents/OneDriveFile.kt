package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.graph.Cancellation
import com.rkeelan.rune.core.graph.DownloadSource
import com.rkeelan.rune.core.graph.DownloadStoppedException
import com.rkeelan.rune.core.graph.Downloaded
import com.rkeelan.rune.core.graph.GraphClient
import com.rkeelan.rune.core.graph.GraphResult
import com.rkeelan.rune.core.graph.ItemRef
import com.rkeelan.rune.core.graph.OneDriveKey
import com.rkeelan.rune.formatSize
import com.rkeelan.rune.onedrive.FolderStep
import com.rkeelan.rune.runeLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A file in OneDrive, which [ref] names with its IDs as Graph gave them, reached through Microsoft Graph with the client [graph]
 * gives when it is asked, which follows the dev flavour's debug receiver when it points the sign-in elsewhere. Its key is
 * `onedrive:<driveId>/<itemId>` (see [OneDriveKey]). It goes by [lastName], the name it was listed or last known by, until opening
 * it or [describe] gives the name it has now. [location] is the way to its folder, such as "OneDrive › Notes".
 *
 * Opening it downloads it, on a thread of its own, into its journal's directory, which [directoryFor] gives for its key, and
 * returns a [OneDriveDownload], which reads the download as it arrives. Once the download is whole, the document makes it its
 * original, as it does a copy made on opening. The download needs room for the whole file, which [freeSpace] says whether there is.
 *
 * Rune cannot save to OneDrive yet, so a save is refused before it begins ([saveRefusal]).
 */
class OneDriveFile(
    val ref: ItemRef,
    private val lastName: String?,
    override val location: String,
    private val graph: () -> GraphClient,
    private val directoryFor: (String) -> File,
    private val freeSpace: (File) -> Long = File::getUsableSpace,
) : DocumentFile {
    override val key: String = ref.key

    // The name Graph last gave, once an open or [describe] has asked.
    @Volatile
    private var currentName: String? = null

    override val name: String get() = currentName ?: lastName ?: STAND_IN_NAME

    override val changedWhere: String get() = "on OneDrive"

    override val saveRefusal: String get() = CANNOT_SAVE

    override fun describe(cancel: CancellationSignal?) {
        if (currentName != null) return
        when (val result = call(cancel) { graph().item(ref, it) }) {
            is GraphResult.Success -> currentName = result.value.name
            GraphResult.Cancelled -> throw OperationCanceledException()
            else -> Unit
        }
    }

    override fun stamp(cancel: CancellationSignal?): FileStamp? = when (val result = call(cancel) { graph().item(ref, it) }) {
        is GraphResult.Success -> result.value.stamp
        GraphResult.Cancelled -> throw OperationCanceledException()
        else -> null
    }

    /**
     * Starts downloading the file, and returns once Graph has given its size, before any of its bytes arrive. Cancelling [cancel]
     * cancels the download, until its document is listed and closing it does instead. A download that ends before it begins, as
     * for a file deleted from OneDrive, or one with no room for it, throws [CannotOpenException], saying why.
     */
    override fun open(cancel: CancellationSignal?): ByteSource {
        val directory = directoryFor(key)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not make the directory for the journal of $name")
        val into = File(directory, "$DOWNLOAD_PREFIX${downloads.incrementAndGet()}").toPath()
        val cancellation = Cancellation()
        val began = CompletableFuture<DownloadSource>()
        val finished = CompletableFuture<GraphResult<Downloaded>>()
        cancel?.setOnCancelListener(cancellation::cancel)
        thread(name = "download-$name", isDaemon = true) {
            // The space the file needs, if there was not enough, and the source that was then never handed on.
            var needed = -1L
            var unused: DownloadSource? = null
            val started = SystemClock.elapsedRealtime()
            val result =
                try {
                    graph().download(ref, into, cancellation) { source ->
                        // Whether Graph gave a cTag, which saving depends on, but not the tag itself.
                        runeLog("download of $name began: ${source.size} bytes, tag ${if (source.opened.tag != null) "present" else "absent"}")
                        if (freeSpace(directory) < source.size) {
                            needed = source.size
                            unused = source
                            cancellation.cancel()
                        } else {
                            began.complete(source)
                        }
                    }
                } catch (e: Exception) {
                    // Whatever the download did not expect, as anything its callback throws, since on this thread it would end the app.
                    // Only the class: a message could quote a URL.
                    GraphResult.Failed(e.javaClass.simpleName)
                }
            val millis = SystemClock.elapsedRealtime() - started
            // A failure's reason never holds a token or a pre-authenticated URL (see GraphResult.Failed).
            runeLog(
                when (result) {
                    is GraphResult.Success -> "download of $name complete: ${result.value.opened.size} bytes in $millis ms"
                    is GraphResult.Failed -> "download of $name failed after $millis ms: ${result.reason}${if (result.offline) " (offline)" else ""}"
                    else -> "download of $name ended after $millis ms: $result"
                },
            )
            finished.complete(result)
            if (!began.isDone) {
                runCatching { unused?.close() }
                deleteQuietly(into)
                // Unless a journal is there, which leaves it.
                directory.delete()
                began.completeExceptionally(failure(result, needed))
            }
        }
        val source =
            try {
                began.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        currentName = source.name
        return OneDriveDownload(source, into, cancellation, finished)
    }

    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress): FileStamp? = throw FileUnchangedException(IOException(CANNOT_SAVE))

    override fun failureMessage(e: Exception): String? = when (e) {
        is DownloadStoppedException -> when (e.reason) {
            DownloadStoppedException.Reason.DELETED -> gone(name)
            DownloadStoppedException.Reason.SIGN_IN_NEEDED -> signInToOpen(name)
            DownloadStoppedException.Reason.STORAGE_FAILED -> noSpace(name, e.expectedSize)
            else -> couldNotOpen(name)
        }

        else -> super.failureMessage(e)
    }

    /** Why the download ended before it began, as what [open] throws: [needed] is the space the file needed, if there was not enough. */
    private fun failure(result: GraphResult<Downloaded>, needed: Long): Exception = when {
        needed >= 0 -> CannotOpenException(noSpace(name, needed))
        result is GraphResult.Cancelled -> OperationCanceledException()
        result is GraphResult.NotFound -> CannotOpenException(gone(name))
        result is GraphResult.SignInNeeded -> CannotOpenException(signInToOpen(name))
        result is GraphResult.Failed && result.offline -> CannotOpenException("$name can't be opened while offline")
        else -> CannotOpenException(couldNotOpen(name))
    }

    /** Calls Graph with a [Cancellation] that [signal], if given, cancels. */
    private inline fun <T> call(signal: CancellationSignal?, block: (Cancellation) -> GraphResult<T>): GraphResult<T> {
        val cancellation = Cancellation()
        signal?.setOnCancelListener(cancellation::cancel)
        try {
            return block(cancellation)
        } finally {
            signal?.setOnCancelListener(null)
        }
    }

    companion object {
        /** What a download's file in a journal's directory is named for, before the number that makes its name its own. */
        const val DOWNLOAD_PREFIX = "download-"

        /** What a file in OneDrive goes by before Graph has given its name, when no recent file remembers it. */
        const val STAND_IN_NAME = "OneDrive file"

        const val CANNOT_SAVE = "Rune can't save to OneDrive yet. Your edits are kept."

        // Numbers the downloads made in this process, so that each has a file of its own.
        private val downloads = AtomicLong()

        /**
         * The file in OneDrive that [key] names, as [recent] remembers it if it was opened before: by the IDs Graph gave, its name,
         * and its folder. Without them it is reached by the IDs its key holds, and goes by a stand-in for its name until opened.
         */
        fun of(key: String, recent: RecentFile?, graph: () -> GraphClient, directoryFor: (String) -> File): OneDriveFile {
            val ref = recent?.ref ?: requireNotNull(OneDriveKey.refOf(key)) { "$key is not a OneDrive file's key" }
            return OneDriveFile(ref, recent?.name, recent?.location ?: FolderStep.ROOT.name, graph, directoryFor)
        }

        private fun gone(name: String) = "$name is no longer in OneDrive"

        private fun signInToOpen(name: String) = "Sign in again to open $name"

        private fun couldNotOpen(name: String) = "OneDrive couldn't open $name"

        private fun noSpace(name: String, bytes: Long) = "Not enough space to open $name: it needs ${formatSize(bytes)} free"

        /**
         * What the line under a document's name says once its file stopped arriving for [reason], after the editor showed it, short
         * enough to fit the line on the phone; or null for a download that was cancelled, as closing its document does.
         */
        fun stoppedMessage(reason: DownloadStoppedException.Reason): String? = when (reason) {
            DownloadStoppedException.Reason.CHANGED -> "Changed on OneDrive; only part arrived. Edits kept."
            DownloadStoppedException.Reason.DELETED -> "Deleted from OneDrive; only part arrived. Edits kept."
            DownloadStoppedException.Reason.SIGN_IN_NEEDED -> "Sign-in expired; only part arrived. Edits kept."
            DownloadStoppedException.Reason.STORAGE_FAILED -> "Phone full; only part arrived. Edits kept."
            DownloadStoppedException.Reason.FAILED -> "OneDrive refused the rest. Edits kept."
            DownloadStoppedException.Reason.CANCELLED -> null
        }

        private fun deleteQuietly(path: Path) {
            try {
                Files.deleteIfExists(path)
            } catch (e: IOException) {
                runeLog("could not delete ${path.fileName}: $e")
            }
        }
    }
}

/**
 * A file in OneDrive as it downloads into [file], in its journal's directory, read as it arrives through [source] (see
 * [DownloadSource]): a read waits for the bytes it asks for. [finished] completes, on the download's thread, with what the download
 * came to. Closing it cancels the download, and deletes [file] unless the document has taken it to make its original ([take]).
 */
class OneDriveDownload internal constructor(
    private val source: DownloadSource,
    private val file: Path,
    private val cancellation: Cancellation,
    val finished: CompletableFuture<GraphResult<Downloaded>>,
) : ByteSource {
    override val size: Long get() = source.size

    /** The file's stamp as the download began, with its `cTag`. */
    val opened: FileStamp get() = source.opened

    /** How many of the file's bytes have arrived. */
    val arrived: Long get() = source.downloaded

    /** Why the download stopped before every byte arrived, or null if it has not. */
    val stoppedBecause: DownloadStoppedException.Reason? get() = source.stoppedBecause

    // Guarded by this.
    private var closed = false
    private var taken = false

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int = source.read(position, dst, offset, length)

    /** Stops the download, as closing its document does. A read waiting for bytes it never brought then fails. */
    fun cancel() = cancellation.cancel()

    /**
     * Moves the whole download to [to], for the document to make its original, unless this has been closed, when it returns false.
     * Reads of [source] go on reading the same file where it now is.
     */
    @Synchronized
    fun take(to: Path): Boolean {
        if (closed) return false
        Files.move(file, to, StandardCopyOption.ATOMIC_MOVE)
        taken = true
        return true
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        cancellation.cancel()
        try {
            source.close()
        } finally {
            if (!taken) Files.deleteIfExists(file)
        }
    }
}
