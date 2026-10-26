package com.rkeelan.rune.documents

import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.ByteSource
import com.rkeelan.rune.core.FileStamp
import com.rkeelan.rune.core.Journal
import com.rkeelan.rune.core.JournalStatus
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.runeLog
import com.rkeelan.rune.sinceProcessStart
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Where to open a file: at its start, at a byte offset, or at the start of a zero-based line. */
sealed interface OpenAt {
    data object Start : OpenAt

    data class Offset(val offset: Long) : OpenAt

    data class Line(val line: Long) : OpenAt
}

/**
 * The documents open, most recently opened first, and the files opened before ([recents]). Opening reads the file's first screen
 * before the document is listed, so that the editor shows text in its first frame, and restores the unsaved edits an earlier
 * process kept for the file in its journal. The documents an earlier process had open with a journal are listed as [restored]
 * from the start, and each is opened only when asked for. Journals that could not be replayed are listed as [kept], and each
 * opens as the text recovered from it. Called on the main thread.
 *
 * Each open runs on a thread of its own, because a provider can take any time to answer, or never answer at all. Nothing waits
 * for an open, and none is timed out, since a provider still downloading a large file from the cloud is slow but not stuck;
 * instead Home offers to cancel it. A cancelled open is forgotten, and whatever it opens afterwards is closed unseen. An open asks
 * the provider for the file only if the file's journal needs it: a journal that records a copy of the file or a save replays from
 * Rune's own files, so its document opens without the network, and after the file's grant has lapsed.
 *
 * A file has at most one document, open or closing, at a time, because a document's journal is in a directory named for its file.
 * Work on that directory runs in the order it was asked for: removing what earlier processes left and finding the journals they
 * left, then each open's look for a journal and each close's deletion of one. Opening a file just closed therefore never finds the
 * journal its close is deleting, and two opens of a file, one of them cancelled, never replay its journal at once.
 */
@Stable
class Documents(private val host: DocumentHost, val recents: Recents) {
    val open = mutableStateListOf<OpenDocument>()

    /**
     * The documents an earlier process had open, whose journals hold their edits, in the order of the recent files. Home lists
     * them after [open] until each is opened or closed. None holds its file, so no provider is asked anything as the app starts.
     */
    val restored = mutableStateListOf<RestoredDocument>()

    /**
     * The journals that could not be replayed, newest first, each set aside where nothing deletes it but [finishClose]. Home lists
     * them after [restored]. Each opens as its [RecoveredFile], whose document is in [open] while it is open.
     */
    val kept = mutableStateListOf<KeptJournal>()

    /** When the oldest open still waited for was asked for, in [SystemClock.elapsedRealtime] milliseconds, or null if none is. */
    var openingSince: Long? by mutableStateOf(null)
        private set

    /**
     * Why the last file could not be opened, or its unsaved edits not restored, or that opening was cancelled, until another is
     * opened.
     */
    var error: String? by mutableStateOf(null)
        private set

    /** Documents taken off the list by [close], whose files stay open until [finishClose]. */
    private val closing = ArrayList<OpenDocument>()

    /** Restored documents taken off the list by [close], whose journals stay until [finishClose]. */
    private val closingRestored = ArrayList<RestoredDocument>()

    /** Kept journals taken off the list by [close], which stay, with their recovered text, until [finishClose]. */
    private val closingKept = ArrayList<KeptJournal>()

    /** The opens still waited for, by the key of the file each opens. */
    private val opening = HashMap<String, Opening>()

    /** By file key, the last work asked for on the file's journal directory, which the next waits for. Work done is dropped. */
    private val journalWork = HashMap<String, CompletableFuture<*>>()

    /** The journals earlier processes left, and those they kept, found as the app starts, for [restored] and [kept]. */
    private val found = CompletableFuture<Found>()

    /** Whether [restored] has been filled from [found]. */
    private var listedRestored = false

    /**
     * Removing the directories earlier processes left without a journal to recover, then finding those they left with one, and
     * reading from each journal whether it holds unsaved edits. Every open, and every close of a restored document, waits for it.
     * Nothing here deletes a journal.
     */
    private val cleaned: CompletableFuture<*> =
        CompletableFuture.runAsync({
            try {
                host.removeUnusedDirectories()
            } catch (e: IOException) {
                runeLog("could not remove unused directories: $e")
            }
            val journals =
                try {
                    host.findJournals()
                } catch (e: IOException) {
                    runeLog("could not find the journals earlier processes left: $e")
                    emptyList()
                }
            val kept =
                try {
                    host.findKept()
                } catch (e: IOException) {
                    runeLog("could not find the journals earlier processes kept: $e")
                    emptyList()
                }
            found.complete(Found(journals, kept))
            host.main.post(::listRestored)
            for (journal in journals) {
                val status =
                    try {
                        Journal.status(journal.directory.toPath())
                    } catch (e: IOException) {
                        runeLog("could not read the journal of ${journal.key}: $e")
                        JournalStatus(modified = true, suspect = false)
                    }
                host.main.post {
                    restoredFor(journal.key)?.let {
                        it.dirty = status.modified
                        it.suspect = status.suspect
                    }
                    keptFor(journal.key)?.journalled = status.modified
                }
            }
        }, host.opens)

    fun find(key: String): OpenDocument? = open.firstOrNull { it.key == key }

    private fun restoredFor(key: String): RestoredDocument? = restored.firstOrNull { it.key == key } ?: closingRestored.firstOrNull { it.key == key }

    private fun keptFor(key: String): KeptJournal? = kept.firstOrNull { it.key == key } ?: closingKept.firstOrNull { it.key == key }

    /** The text recovered from the kept journal whose key is [key], if one is, to open in place of the file the key names. */
    fun recoveredFile(key: String): DocumentFile? = keptFor(key)?.let(::RecoveredFile)

    /**
     * Lists the documents whose journals earlier processes left, waiting at most [millis] for them to be found. The activity calls
     * it as it starts, so that Home's first frame lists them; finding them reads only the head of each journal, and lists them
     * itself once done if this has stopped waiting.
     */
    fun awaitRestored(millis: Long) {
        try {
            found.get(millis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            runeLog("the journals earlier processes left were not found within $millis ms")
            return
        }
        listRestored()
    }

    private fun listRestored() {
        if (listedRestored) return
        val found = found.getNow(null) ?: return
        listedRestored = true
        val recent = recents.files.withIndex().associate { (index, file) -> file.key to index }
        // Those not among the recent files come last, as they were found. Text recovered from a kept journal, edited before the
        // process was killed, is listed as its kept journal, which opens it.
        found.journals.filter { find(it.key) == null && !host.isPrivate(it.key) }.sortedBy { recent[it.key] ?: Int.MAX_VALUE }.mapTo(restored) { journal ->
            val file = recent[journal.key]?.let(recents.files::get)
            RestoredDocument(journal.key, file?.name ?: DocumentFile.nameOf(journal.key), file?.location.orEmpty())
        }
        found.kept.mapTo(kept) { journal ->
            val file = recent[journal.key]?.let(recents.files::get)
            KeptJournal(journal.directory, file?.name ?: DocumentFile.nameOf(journal.key), journal.recovered)
        }
        runeLog("restored ${restored.size} documents and ${kept.size} kept journals (+${sinceProcessStart()} ms)")
    }

    /**
     * Opens [file] at [at], and calls [onOpened] once its first screen has been read. A file already open is not opened again; it
     * moves to [at] if that is not its start. A file whose document is closing gets that document back, as [undoClose] does, so
     * that [finishClose] leaves it open. A file already being opened is not opened again, unless that open was cancelled, and this
     * then returns false.
     *
     * Why the file could not be opened goes to [onFailed], if given, as when Rune's picker opened it and says why under its own
     * title, and otherwise to [error], which Home shows.
     */
    fun open(file: DocumentFile, at: OpenAt = OpenAt.Start, onFailed: ((String) -> Unit)? = null, onOpened: (OpenDocument) -> Unit): Boolean {
        // A restored document closed while Undo is offered keeps its journal, for this open to replay, and a kept journal keeps the
        // text recovered from it.
        closingRestored.removeAll { it.key == file.key }
        closingKept.firstOrNull { it.key == file.key }?.let { journal ->
            closingKept.remove(journal)
            kept.add(0, journal)
        }
        closing.firstOrNull { it.key == file.key }?.let { document ->
            closing.remove(document)
            open.add(0, document)
            if (!host.isPrivate(document.key)) recents.opened(document.file)
        }
        find(file.key)?.let { document ->
            if (at is OpenAt.Offset) document.position = document.position.jumpingTo(at.offset)
            onOpened(document)
            return true
        }
        if (file.key in opening) return false
        val attempt = Opening(file, at, onFailed, onOpened, after = journalWork[file.key] ?: cleaned)
        followJournalWork(file.key, attempt.journalDone)
        opening[file.key] = attempt
        openingChanged()
        error = null
        host.opens.execute { load(attempt) }
        return true
    }

    /**
     * Stops waiting for the file [key] names to open, without saying so, since whoever asked for it says what it stopped, as Rune's
     * picker does. A file whose provider answers afterwards is closed unseen.
     */
    fun cancelOpening(key: String) {
        val attempt = opening.remove(key) ?: return
        runeLog("cancelled opening $key after ${attempt.waitedMillis()} ms")
        attempt.cancel()
        openingChanged()
    }

    /** Stops waiting for the files being opened, and says so. A file whose provider answers afterwards is closed unseen. */
    fun cancelOpening() {
        val since = openingSince ?: return
        for (attempt in opening.values) {
            runeLog("cancelled opening ${attempt.file.key} after ${attempt.waitedMillis()} ms")
            attempt.cancel()
        }
        opening.clear()
        openingChanged()
        error = "Opening cancelled after ${formatWait(SystemClock.elapsedRealtime() - since)}"
    }

    /**
     * Opens [attempt]'s file, reads its first screen, and lists it, unless the open is cancelled first. Runs on a thread of its
     * own, which may wait on the file's provider for as long as the provider takes.
     *
     * The open first waits for the work asked for before on the file's journal directory, such as a close deleting its journal, so
     * that the journal it looks at is the one it replays. It asks the provider for the file, its stamp, and its name only if that
     * journal reads the file ([DocumentHost.readsFile]). Otherwise the document, once listed, asks for the name and stamp on its own
     * file thread ([OpenDocument.describeFile]), and failing to get them stops nothing.
     */
    private fun load(attempt: Opening) {
        val file = attempt.file
        var raw: ByteSource? = null
        var readsFile = true
        var waited = 0L
        val document =
            try {
                val waiting = SystemClock.elapsedRealtime()
                attempt.after.join()
                waited = SystemClock.elapsedRealtime() - waiting
                readsFile = host.readsFile(file.key)
                var stamp: FileStamp? = null
                if (readsFile) {
                    raw = file.open(attempt.signal)
                    // A file in OneDrive is stamped as its download began, so that the stamp is of the version the download holds.
                    stamp = (raw as? OneDriveDownload)?.opened ?: file.stamp(attempt.signal)
                    // Here rather than on the main thread, before Home and the recent files show the name.
                    file.describe(attempt.signal)
                }
                if (!attempt.beginJournal()) {
                    runeLog("${file.key} opened ${attempt.waitedMillis()} ms after its open was cancelled, and was closed")
                    return
                }
                try {
                    OpenDocument(file, host, raw, stamp).also { raw = null }
                } finally {
                    attempt.journalDone.complete(Unit)
                }
            } catch (e: JournalSetAsideException) {
                setAside(attempt, e)
                return
            } catch (e: OperationCanceledException) {
                if (attempt.isCancelled) runeLog("opening ${file.key} stopped when it was cancelled") else failed(attempt, e)
                return
            } catch (e: IOException) {
                failed(attempt, e)
                return
            } catch (e: RuntimeException) {
                // A provider can throw anything across Binder: a SecurityException for a grant that has lapsed, as one from another
                // app's "Open with" does when the app restarts, an IllegalArgumentException for a document it no longer knows, or
                // another of its own. Left uncaught on this thread, any of them would end the app.
                failed(attempt, e)
                return
            } finally {
                raw?.let { runCatching { it.close() } }
                // Unless this open looked for a journal, the next work on the directory need not wait for it.
                attempt.skipJournal()
            }
        try {
            document.openedAt = attempt.requested
            // Through the document rather than the file, whose offsets differ from the document's once a journal has been replayed.
            document.position = EditorPosition.at(resolve(document.document.tree, attempt.at, attempt::isCancelled))
            document.loadFirstScreen()
        } catch (e: IOException) {
            document.abandon()
            // Cancelling the open of a file in OneDrive stops its download, which fails the read waiting for the first page.
            if (attempt.isCancelled) runeLog("opening ${file.key} stopped when it was cancelled") else failed(attempt, e)
            return
        } catch (_: OperationCanceledException) {
            runeLog("opening ${file.key} stopped when it was cancelled")
            document.abandon()
            return
        }
        if (attempt.isCancelled) {
            runeLog("${file.key} opened ${attempt.waitedMillis()} ms after its open was cancelled, and was closed")
            document.abandon()
            return
        }
        runeLog(
            "opened ${file.name} in ${file.location} size=${document.document.length} ms=${attempt.waitedMillis()} " +
                "journalWaitMs=$waited readsFile=$readsFile",
        )
        host.main.post {
            if (opening[file.key] !== attempt) {
                // Cancelled since.
                host.opens.execute { document.abandon() }
                return@post
            }
            opening.remove(file.key)
            openingChanged()
            open.add(0, document)
            restored.removeAll { it.key == file.key }
            // Text recovered from a kept journal is reached through the journal, not among the recent files.
            if (!host.isPrivate(file.key)) recents.opened(file)
            keptFor(file.key)?.document = document
            document.keptDirectory?.let { kept.add(0, KeptJournal(it, file.name)) }
            document.startIndex()
            // After the document is listed, so that the editor's first frame never waits for the copy.
            document.startCopy()
            document.recoveryFailure?.let { error = it }
            if (!readsFile) document.describeFile { if (!host.isPrivate(file.key)) recents.renamed(file) }
            attempt.onOpened(document)
        }
    }

    /**
     * Lists the journal [e] set aside, which needed no file but could not be replayed, as one Home offers to recover the edits
     * from, in place of its restored document, and says why the file did not open. The file was not opened, so it opens without the
     * journal when next asked for. The journal is listed even if the open was cancelled, since it has been set aside regardless.
     */
    private fun setAside(attempt: Opening, e: JournalSetAsideException) {
        val file = attempt.file
        runeLog("could not open ${file.key} after ${attempt.waitedMillis()} ms, since its journal was set aside in ${e.directory}: ${e.message}")
        host.main.post {
            restored.removeAll { it.key == file.key }
            kept.add(0, KeptJournal(e.directory, file.name))
            if (opening[file.key] !== attempt) return@post
            opening.remove(file.key)
            openingChanged()
            attempt.fail(e.message.orEmpty())
        }
    }

    /** Says why [attempt]'s file could not be opened. Whatever journal the file has stays, for a later open to replay. */
    private fun failed(attempt: Opening, e: Exception) {
        val file = attempt.file
        runeLog("could not open ${file.key} after ${attempt.waitedMillis()} ms: $e")
        host.main.post {
            // A cancelled open has said so already.
            if (opening[file.key] !== attempt) return@post
            opening.remove(file.key)
            openingChanged()
            // A file that never opened has only a stand-in for its name, unless it has been opened before.
            val name = recents.files.firstOrNull { it.key == file.key }?.name ?: file.name
            // A file with a journal is a restored document, whose edits stay in the journal until it is closed.
            val restored = restoredFor(file.key) != null
            val own = file.failureMessage(e)
            attempt.fail(
                when {
                    own != null -> if (restored) "$own. $EDITS_KEPT" else own
                    e !is SecurityException -> "Could not open $name: ${e.message ?: e::class.java.simpleName}"
                    restored -> noAccessToOpenRestored(name)
                    else -> "No access to $name; open it again from its app or with Open"
                },
            )
        }
    }

    private fun openingChanged() {
        openingSince = opening.values.minOfOrNull { it.requested }?.let { it / 1_000_000 }
    }

    /** Makes [work] the last on [key]'s journal directory, and drops it once done, unless later work has followed it. */
    private fun followJournalWork(key: String, work: CompletableFuture<*>) {
        journalWork[key] = work
        work.whenComplete { _, _ -> host.main.post { journalWork.remove(key, work) } }
    }

    /**
     * Takes [document] off the list, keeping it whole so that [undoClose] can bring it back until [finishClose], and returns where
     * it was in its list, or -1 if it was not closed.
     *
     * A document being saved ([ListedDocument.isSaving]) is not closed, and stays listed, since closing would delete the journal
     * and the private copies that hold the edits the save is writing; Home lets no such document be swiped away. The close is
     * refused rather than put off until the save ends, because a save that then failed or was cancelled would leave the file
     * unchanged or incomplete, with the edits deleted.
     */
    fun close(document: ListedDocument): Int {
        if (document.isSaving) {
            runeLog("${document.name} was not closed, since it is saving")
            return -1
        }
        return when (document) {
            is OpenDocument -> {
                val index = open.indexOf(document)
                if (index >= 0) {
                    open.removeAt(index)
                    closing.add(document)
                }
                index
            }

            is RestoredDocument -> {
                val index = restored.indexOf(document)
                if (index >= 0) {
                    restored.removeAt(index)
                    closingRestored.add(document)
                }
                index
            }

            // With the document of its recovered text, if that is open, so that Undo brings both back.
            is KeptJournal -> {
                val index = kept.indexOf(document)
                if (index >= 0) {
                    kept.removeAt(index)
                    closingKept.add(document)
                    document.document?.let { if (open.remove(it)) closing.add(it) }
                }
                index
            }
        }
    }

    /** Puts [document], closed with [close], back at [index], unless it has been opened again since. */
    fun undoClose(document: ListedDocument, index: Int) {
        when (document) {
            is OpenDocument -> {
                closing.remove(document)
                if (document !in open) open.add(index.coerceIn(0, open.size), document)
            }

            is RestoredDocument -> if (closingRestored.remove(document)) restored.add(index.coerceIn(0, restored.size), document)

            is KeptJournal -> if (closingKept.remove(document)) {
                kept.add(index.coerceIn(0, kept.size), document)
                document.document?.let { if (closing.remove(it)) open.add(0, it) }
            }
        }
    }

    /** Whether [document] has been closed with [close], and neither brought back, opened again, nor closed for good. */
    fun isClosing(document: ListedDocument): Boolean = document in closing || document in closingRestored || document in closingKept

    /**
     * Closes [document] for good, unless it has been brought back or opened again: closes its file, if it has one open, and
     * deletes its journal and private copies. An open document's own open finished with the journal directory before it was
     * listed, so the deletion waits only for the document's own work on its file. An open document being saved, as it can be if
     * the save began after [close], goes back to the top of the list instead, since [close] would have refused it. A restored
     * document's deletion waits for the journals to have been found, and for any open of its file still waited for. A kept journal
     * is deleted with the text recovered from it and that text's own journal, unless that text is being saved, when the two go
     * back on their lists instead.
     */
    fun finishClose(document: ListedDocument) {
        when (document) {
            is OpenDocument -> {
                closing.remove(document)
                if (document in open) return
                if (document.isSaving) {
                    runeLog("${document.name} was not closed, since it is saving")
                    open.add(0, document)
                    return
                }
                runeLog("closed ${document.name}")
                followJournalWork(document.key, document.release())
            }

            is RestoredDocument -> {
                if (!closingRestored.remove(document)) return
                runeLog("closed ${document.name}, restored and never opened")
                val key = document.key
                val after = journalWork[key] ?: cleaned
                followJournalWork(key, after.handle { _, _ -> }.thenRunAsync({ host.deleteJournal(key) }, host.opens))
            }

            // Its recovered text's document, if open, closes first, deleting the journal of its own edits, so that nothing still
            // reads the recovered text when the kept journal's directory, which holds it, is deleted.
            is KeptJournal -> {
                if (!closingKept.remove(document)) return
                if (document.isSaving) {
                    runeLog("the journal of ${document.name} kept in ${document.directory.name} was not discarded, since its text is saving")
                    kept.add(0, document)
                    document.document?.let { if (closing.remove(it)) open.add(0, it) }
                    return
                }
                runeLog("discarded the journal of ${document.name} kept in ${document.directory.name}")
                val key = document.key
                val recovered = document.document?.takeIf { closing.remove(it) }
                document.document = null
                val after = recovered?.release() ?: journalWork[key] ?: cleaned
                val deleted =
                    after.handle { _, _ -> }.thenRunAsync({
                        host.deleteJournal(key)
                        host.deleteKept(document.directory)
                    }, host.opens)
                followJournalWork(key, deleted)
            }
        }
    }

    /** Checks each open document's file for changes made elsewhere, as on returning to the foreground. */
    fun checkForChanges() = open.forEach { it.checkForChanges() }

    /** Writes each open document's journal to storage, as on going to the background, where the app may be killed. */
    fun flushJournals() = open.forEach { it.flushJournal() }

    fun dismissError() {
        error = null
    }

    /**
     * A file being opened. Once [cancel] is called, its thread goes on waiting for the provider, since a call to another process
     * cannot be abandoned, but whatever it opens afterwards it closes again.
     */
    private inner class Opening(
        val file: DocumentFile,
        val at: OpenAt,
        private val onFailed: ((String) -> Unit)?,
        val onOpened: (OpenDocument) -> Unit,
        val after: CompletableFuture<*>,
    ) {
        /** When the open was asked for, in [SystemClock.elapsedRealtimeNanos]. */
        val requested = SystemClock.elapsedRealtimeNanos()

        /** Asks the provider to give up, which it may ignore. */
        val signal = CancellationSignal()

        /** Completes once this open has finished with the file's journal directory, or once it is known never to touch it. */
        val journalDone = CompletableFuture<Unit>()

        // Guarded by this.
        private var cancelled = false
        private var inJournal = false

        val isCancelled: Boolean get() = synchronized(this) { cancelled }

        /** Called before looking for the file's journal: whether to go on, which a cancelled open must not. */
        fun beginJournal(): Boolean = synchronized(this) {
            if (!cancelled) inJournal = true
            inJournal
        }

        fun cancel() {
            val skip =
                synchronized(this) {
                    cancelled = true
                    !inJournal
                }
            signal.cancel()
            if (skip) skipJournal()
        }

        /** Lets the next work on the journal directory go ahead once the work before this open is done, since this one never starts. */
        fun skipJournal() {
            after.whenComplete { _, _ -> journalDone.complete(Unit) }
        }

        fun waitedMillis(): Long = (SystemClock.elapsedRealtimeNanos() - requested) / 1_000_000

        /** Says why the file could not be opened, to whoever asked for it to say, or else to Home. Main thread only. */
        fun fail(message: String) {
            val onFailed = onFailed
            if (onFailed != null) onFailed(message) else error = message
        }
    }

    /** The journals earlier processes left, and those they kept. */
    private class Found(val journals: List<FoundJournal>, val kept: List<FoundJournal>)

    internal companion object {
        /**
         * What Home says when a restored document's file cannot be opened for want of access, as when the grant from another app's
         * "Open in another app" has lapsed. Its edits stay in its journal.
         */
        fun noAccessToOpenRestored(name: String): String = "No access to $name. Its edits are kept: send it to Rune again from its app, or choose it with Open."

        /** What follows why a restored document's file could not be opened, since its edits stay in its journal until it is closed. */
        const val EDITS_KEPT = "Its edits are kept."

        /**
         * The byte offset [at] names in [tree], a document's text. A line is found by counting newlines from the start, off the
         * main thread, keeping none of the pages read, until the line is found or [cancelled].
         */
        private fun resolve(tree: PieceTree, at: OpenAt, cancelled: () -> Boolean): Long = when (at) {
            OpenAt.Start -> 0L

            is OpenAt.Offset -> at.offset.coerceIn(0, tree.length)

            is OpenAt.Line -> {
                var remaining = at.line
                var position = 0L
                val chunk = ByteArray(1 shl 20)
                var found = if (remaining <= 0) 0L else -1L
                while (found < 0 && position < tree.length) {
                    if (cancelled()) throw OperationCanceledException()
                    val n = minOf(chunk.size.toLong(), tree.length - position).toInt()
                    tree.readThrough(position, chunk, 0, n)
                    for (i in 0 until n) {
                        if (chunk[i] == '\n'.code.toByte() && --remaining == 0L) {
                            found = position + i + 1
                            break
                        }
                    }
                    position += n
                }
                if (found < 0) tree.length else found
            }
        }
    }
}

/** How long something has waited, to the second: "14 s", or "3 min 12 s". */
fun formatWait(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1_000
    return if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"
}
