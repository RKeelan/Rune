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
import com.rkeelan.rune.core.graph.GraphItem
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
 * it or [describe] gives the name it has now. [location] is the way to its folder, such as "OneDrive › Notes", and [parent] is that
 * folder, as the picker or the recent files know it, until Graph gives the folder it is in now.
 *
 * Opening it downloads it, on a thread of its own, into its journal's directory, which [directoryFor] gives for its key, and
 * returns a [OneDriveDownload], which reads the download as it arrives. Once the download is whole, the document makes it its
 * original, as it does a copy made on opening. The download needs room for the whole file, which [freeSpace] says whether there is.
 *
 * Saving uploads the file whole, with `If-Match` on the `cTag` the document recorded, so that OneDrive itself refuses to replace a
 * file changed since (see [write]). A file deleted from OneDrive refuses the save with
 * [FileDeletedException].
 */
class OneDriveFile(
    val ref: ItemRef,
    private val lastName: String?,
    override val location: String,
    private val graph: () -> GraphClient,
    private val directoryFor: (String) -> File,
    private val lastParent: ItemRef? = null,
    /** Whether [location] is known, rather than a stand-in, as for a file reached by its key alone. */
    private val knownLocation: Boolean = true,
    /** The way from the drive's root to the folder [location] is the way to, the root first, as the picker gave it, if known. */
    val folder: List<FolderStep>? = null,
    private val freeSpace: (File) -> Long = File::getUsableSpace,
) : DocumentFile {
    override val key: String = ref.key

    // The name Graph last gave, once an open or [describe] has asked.
    @Volatile
    private var currentName: String? = null

    // The folder Graph last gave, once a call has given one.
    @Volatile
    private var currentParent: ItemRef? = null

    // The folder [location] is the way to, if known: the one last known, or else the first Graph gives.
    @Volatile
    private var locationParent: ItemRef? = lastParent

    /** The folder the file is in, as Graph last gave it, or as it was last known, if it is known. */
    val parent: ItemRef? get() = currentParent ?: lastParent

    /**
     * Whether [location] is the way to the folder the file is in, as far as Rune knows: it is no stand-in, and Graph has given no
     * folder other than the one it was the way to, as it would for a file moved on another device.
     */
    val locationIsCurrent: Boolean
        get() {
            if (!knownLocation) return false
            val now = parent ?: return true
            return locationParent.let { it == null || it.key == now.key }
        }

    /**
     * The name of the folder the file was in, as Graph gave it once a save found the file deleted ("OneDrive" for the root), or
     * null if that was not learned.
     */
    @Volatile
    var deletedFrom: String? = null
        private set

    /** Hears, on any thread, that Graph gave a folder other than the one known, so that the recent files can follow it. */
    @Volatile
    var onParentChanged: ((OneDriveFile) -> Unit)? = null

    /** Records that Graph gave [found] as the folder the file is in. */
    private fun foundIn(found: ItemRef?) {
        found ?: return
        if (locationParent == null && knownLocation) locationParent = found
        if (parent?.key == found.key) {
            currentParent = found
            return
        }
        currentParent = found
        onParentChanged?.invoke(this)
    }

    override val name: String get() = currentName ?: lastName ?: STAND_IN_NAME

    override val changedWhere: String get() = "on OneDrive"

    override val writesWhole: Boolean get() = true

    override val checksAsItWrites: Boolean get() = true

    /**
     * What a write sent once it had gone on to send what completes the file: the file's `quickXorHash` and size, and the tag it
     * matched, if it matched one.
     */
    private class Sent(val hash: String, val size: Long, val matched: String?)

    /**
     * What the last write sent once it had gone on to send what completes the file, until its outcome is known, so that a later
     * write, or [holdsUnconfirmedWrite], can tell from the file's hash whether it took effect.
     */
    @Volatile
    private var sent: Sent? = null

    override fun describe(cancel: CancellationSignal?) {
        if (currentName != null) return
        when (val result = call(cancel) { graph().item(ref, it) }) {
            is GraphResult.Success -> {
                currentName = result.value.name
                foundIn(result.value.parent)
            }

            GraphResult.Cancelled -> throw OperationCanceledException()

            else -> Unit
        }
    }

    /** Goes by [name] from now on, as once Rune has renamed the file. */
    fun renamed(name: String) {
        currentName = name
    }

    override fun stamp(cancel: CancellationSignal?): FileStamp? = when (val result = call(cancel) { graph().item(ref, it) }) {
        is GraphResult.Success -> {
            foundIn(result.value.parent)
            result.value.stamp
        }

        GraphResult.Cancelled -> throw OperationCanceledException()

        else -> null
    }

    /**
     * The file [item], which Rune made in place of this one once it was deleted from OneDrive, in the folder [folderLocation] gives
     * the way to: reached through the same Graph, with its journal kept the same way.
     */
    fun madeAs(item: GraphItem, folderLocation: String = location): OneDriveFile =
        OneDriveFile(item.ref, item.name, folderLocation, graph, directoryFor, item.parent ?: parent, freeSpace = freeSpace)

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
                val _ = runCatching { unused?.close() }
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
        foundIn(source.parent)
        return OneDriveDownload(source, into, cancellation, finished)
    }

    /**
     * Resumes [download], which stopped before it was whole, from where it stopped, into the same file and through the same source,
     * on a thread of its own. Returns what completes, on that thread, with what the resume came to, or null if [download] cannot
     * be resumed: it is closed, already arriving, stopped for a reason a resume cannot mend (the file changed or deleted, or the
     * download cancelled), or has no tag to check the file against. A download that stopped for want of room is resumed only once
     * there is room for the rest of the file; until then the resume ends without asking Graph anything.
     *
     * [began] is called, on the download's thread, once Graph has shown the file unchanged, and before any more of its bytes
     * arrive. A resume that ends before then leaves the download stopped, and its reason changes only where the new one shows it
     * cannot go on (see [GraphClient.resumeDownload]).
     */
    internal fun resume(download: OneDriveDownload, began: () -> Unit): CompletableFuture<GraphResult<Downloaded>>? {
        val reason = download.stoppedBecause ?: return null
        if (reason !in RESUMABLE || download.opened.tag == null) return null
        val attempt = download.beginAttempt() ?: return null
        thread(name = "download-$name", isDaemon = true) {
            val started = SystemClock.elapsedRealtime()
            val result =
                try {
                    val missing = download.size - download.arrived
                    if (reason == DownloadStoppedException.Reason.STORAGE_FAILED && freeSpace(download.directory) < missing) {
                        GraphResult.Failed("no room for the rest")
                    } else {
                        runeLog("download of $name resuming at ${download.arrived} of ${download.size} bytes, after $reason")
                        graph().resumeDownload(ref, download.source, download.file, attempt.cancellation) {
                            runeLog("download of $name resumed")
                            began()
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
                    is GraphResult.Success -> "download of $name complete, resumed: ${result.value.opened.size} bytes in $millis ms"
                    is GraphResult.Failed -> "resumed download of $name failed after $millis ms: ${result.reason}${if (result.offline) " (offline)" else ""}"
                    else -> "resumed download of $name ended after $millis ms: $result"
                },
            )
            download.attemptEnded()
            attempt.finished.complete(result)
        }
        return attempt.finished
    }

    /**
     * Uploads [from] over the file, replacing it whole or not at all (see [GraphClient.upload]), with `If-Match` on the tag
     * [recorded] holds. A stamp with no tag, and a file whose last write is unconfirmed, have the item fetched
     * first ([tagToMatch]). It never says it is [WriteProgress.written], since the file's stamp comes with the commit; instead it
     * asks [WriteProgress.committing] before sending what completes the file.
     *
     * Every failure is told as an exception whose message the line under the document's name shows: [FileChangedException] for a
     * file changed since [recorded], [CannotSaveException] for one left as it was, and [WriteUnconfirmedException] where whether
     * the file took the upload is unknown, which the file's hash may tell later ([holdsUnconfirmedWrite]).
     */
    override fun write(from: Path, cancel: CancellationSignal, progress: WriteProgress, recorded: FileStamp?): FileStamp? {
        val cancellation = Cancellation()
        cancel.setOnCancelListener(cancellation::cancel)
        // This write's own, once it has gone on to send what completes the file.
        var gone: Sent? = null
        deletedFrom = null
        try {
            val graph = graph()
            val ifMatch = tagToMatch(graph, recorded, cancellation)
            val size = Files.size(from)
            val started = SystemClock.elapsedRealtime()
            val result =
                graph.upload(ref, from, ifMatch, cancellation, progress = progress::wrote, committing = { hash ->
                    progress.committing().also { goOn ->
                        if (goOn) {
                            gone = Sent(hash, size, ifMatch).also { sent = it }
                        }
                    }
                })
            val millis = SystemClock.elapsedRealtime() - started
            // A result holds no token or pre-authenticated URL, and a success is logged without its tag.
            runeLog(
                when (result) {
                    is GraphResult.Success -> {
                        val tag = if (result.value.stamp.tag != null) "present" else "absent"
                        "upload of $name complete: $size bytes in $millis ms, tag $tag"
                    }

                    else -> "upload of $name ended after $millis ms: $result"
                },
            )
            // Cancel has said what became of the file, and an outcome it came too late for stays unknown.
            if (cancel.isCanceled) throw OperationCanceledException()
            val mine = gone
            if (mine != null && result !is GraphResult.Unconfirmed && sent === mine) sent = null
            if (result is GraphResult.Success) {
                currentName = result.value.name
                foundIn(result.value.parent)
                return result.value.stamp
            }
            throw saveFailure(result)
        } catch (e: OperationCanceledException) {
            throw e
        } catch (e: FileDeletedException) {
            deletedFrom = folderName(cancellation)
            throw e
        } catch (e: FileUnchangedException) {
            throw e
        } catch (e: WriteUnconfirmedException) {
            throw e
        } catch (e: Exception) {
            // Whatever else the write threw, as anything Graph's client did not expect. Only the class: a message could quote a URL.
            runeLog("upload of $name failed: ${e.javaClass.simpleName}")
            throw if (gone != null) WriteUnconfirmedException(SAVE_UNCONFIRMED) else CannotSaveException(SAVE_FAILED)
        } finally {
            cancel.setOnCancelListener(null)
        }
    }

    /**
     * The name of the folder the file was last in, as Graph gives it now, "OneDrive" for the root, or null if that folder is not
     * known, is gone too, or cannot be asked for. Throws nothing.
     */
    private fun folderName(cancel: Cancellation): String? {
        val folder = parent ?: return null
        return try {
            when (val result = graph().item(folder, cancel)) {
                is GraphResult.Success -> if (result.value.parent == null) FolderStep.ROOT.name else result.value.name
                else -> null
            }
        } catch (e: Exception) {
            // Only the class: a message could quote a URL.
            runeLog("could not ask for the folder of $name: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * The tag a write sends in `If-Match`: the one [recorded] holds, unless it holds none or the last write is unconfirmed, when
     * the item is fetched first. A last write that the file's hash shows took effect gives the file's own tag, since the file then
     * holds Rune's own text; a stamp with no tag gives the file's, if its size and last-modified time are still those recorded.
     * Otherwise a file that has changed throws [FileChangedException], and one Graph gives no tag throws [CannotSaveException],
     * since a save always sends `If-Match`.
     */
    private fun tagToMatch(graph: GraphClient, recorded: FileStamp?, cancel: Cancellation): String {
        val earlier = sent
        val tag = recorded?.tag
        if (tag != null && earlier == null) return tag
        val item = when (val result = graph.item(ref, cancel)) {
            is GraphResult.Success -> result.value
            else -> throw saveFailure(result)
        }
        val now = item.stamp
        if (earlier != null && tookEffect(earlier, item)) return now.tag ?: throw CannotSaveException(SAVE_FAILED)
        if (tag != null) return tag
        val unchanged = recorded != null && recorded.size == now.size && recorded.lastModified != null && recorded.lastModified == now.lastModified
        if (!unchanged) throw FileChangedException()
        return now.tag ?: throw CannotSaveException(SAVE_FAILED)
    }

    /**
     * Whether [item], the file as it now is, holds what [earlier], an unconfirmed write, sent, as its hash shows. The write is
     * forgotten once its outcome is known: the hash shows it either way, or the file still has the tag it matched, which its
     * commit would have changed.
     */
    private fun tookEffect(earlier: Sent, item: GraphItem): Boolean {
        val hash = item.quickXorHash
        val took = hash != null && hash == earlier.hash && item.stamp.size == earlier.size
        val known = hash != null || (earlier.matched != null && item.stamp.tag == earlier.matched)
        if (known && sent === earlier) sent = null
        return took
    }

    override fun holdsUnconfirmedWrite(cancel: CancellationSignal?): FileStamp? {
        val earlier = sent ?: return null
        val item = when (val result = call(cancel) { graph().item(ref, it) }) {
            is GraphResult.Success -> result.value
            GraphResult.Cancelled -> throw OperationCanceledException()
            else -> return null
        }
        return if (tookEffect(earlier, item)) item.stamp else null
    }

    /** What a write that came to [result], anything but a success, throws. */
    private fun saveFailure(result: GraphResult<*>): Exception = when (result) {
        GraphResult.Cancelled -> OperationCanceledException()
        GraphResult.PreconditionFailed -> FileChangedException()
        GraphResult.NotFound -> FileDeletedException()
        GraphResult.SignInNeeded -> CannotSaveException(SAVE_SIGN_IN)
        GraphResult.Unconfirmed -> WriteUnconfirmedException(SAVE_UNCONFIRMED)
        is GraphResult.Failed -> CannotSaveException(if (result.offline) SAVE_OFFLINE else SAVE_FAILED)
        else -> CannotSaveException(SAVE_FAILED)
    }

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

        const val SAVE_OFFLINE = "Can't save while offline. Edits kept."
        const val SAVE_SIGN_IN = "Sign in again to save. Edits kept."
        const val SAVE_FAILED = "Couldn't save to OneDrive. Edits kept."
        const val SAVE_UNCONFIRMED = "OneDrive didn't confirm the save. Edits kept."

        // Numbers the downloads made in this process, so that each has a file of its own.
        private val downloads = AtomicLong()

        /** Why a download may stop that a resume may mend: the file may be unchanged, and the rest of it can still arrive. */
        private val RESUMABLE =
            setOf(
                DownloadStoppedException.Reason.SIGN_IN_NEEDED,
                DownloadStoppedException.Reason.STORAGE_FAILED,
                DownloadStoppedException.Reason.FAILED,
            )

        /**
         * The file in OneDrive that [key] names, as [recent] remembers it if it was opened before: by the IDs Graph gave, its name,
         * and its folder. Without them it is reached by the IDs its key holds, and goes by a stand-in for its name until opened.
         */
        fun of(key: String, recent: RecentFile?, graph: () -> GraphClient, directoryFor: (String) -> File): OneDriveFile {
            val ref = recent?.ref ?: requireNotNull(OneDriveKey.refOf(key)) { "$key is not a OneDrive file's key" }
            return OneDriveFile(
                ref,
                recent?.name,
                recent?.location ?: FolderStep.ROOT.name,
                graph,
                directoryFor,
                recent?.parent,
                knownLocation = recent != null,
            )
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
 *
 * A download that stopped before it was whole can be resumed ([OneDriveFile.resume]), one attempt at a time, each with a
 * [Cancellation] of its own, which [cancel] and closing cancel, and with [finished] its own.
 */
class OneDriveDownload internal constructor(
    internal val source: DownloadSource,
    internal val file: Path,
    cancellation: Cancellation,
    finished: CompletableFuture<GraphResult<Downloaded>>,
) : ByteSource {
    /** An attempt at the download, the first or a resume: what cancels it, and what completes with what it came to. */
    internal class Attempt(val cancellation: Cancellation, val finished: CompletableFuture<GraphResult<Downloaded>>)

    override val size: Long get() = source.size

    /** The file's stamp as the download began, with its `cTag`. */
    val opened: FileStamp get() = source.opened

    /** How many of the file's bytes have arrived. */
    val arrived: Long get() = source.downloaded

    /** Why the download stopped before every byte arrived, or null if it has not. */
    val stoppedBecause: DownloadStoppedException.Reason? get() = source.stoppedBecause

    /** The journal's directory, which holds [file]. */
    internal val directory: File get() = file.parent.toFile()

    // Guarded by this.
    private var closed = false
    private var taken = false

    // The attempt in progress, or else the last one. Guarded by this.
    private var attempt = Attempt(cancellation, finished)

    // Whether an attempt, the first or a resume, is in progress. Guarded by this.
    private var running = true

    init {
        finished.whenComplete { _, _ -> attemptEnded() }
    }

    override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int = source.read(position, dst, offset, length)

    /** What completes, on the download's thread, with what the latest attempt at the download came to. */
    val finished: CompletableFuture<GraphResult<Downloaded>> get() = synchronized(this) { attempt.finished }

    /** Stops the download, as closing its document does. A read waiting for bytes it never brought then fails. */
    fun cancel() = synchronized(this) { attempt.cancellation }.cancel()

    /**
     * Begins an attempt to resume the download, and returns it, unless this is closed, taken, or already has an attempt in
     * progress, when it returns null, so that two resumes never write the same file.
     */
    @Synchronized
    internal fun beginAttempt(): Attempt? {
        if (closed || taken || running) return null
        running = true
        return Attempt(Cancellation(), CompletableFuture()).also { attempt = it }
    }

    /**
     * The attempt in progress has ended. A resume that ended after this was closed deletes [file], in case closing deleted it while
     * the resume still had it open.
     */
    internal fun attemptEnded() {
        val delete =
            synchronized(this) {
                running = false
                closed && !taken
            }
        if (delete) {
            try {
                Files.deleteIfExists(file)
            } catch (e: IOException) {
                runeLog("could not delete ${file.fileName}: $e")
            }
        }
    }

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
        attempt.cancellation.cancel()
        try {
            source.close()
        } finally {
            if (!taken) Files.deleteIfExists(file)
        }
    }
}
