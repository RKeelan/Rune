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
import com.rkeelan.rune.core.Merge
import com.rkeelan.rune.core.MergeBase
import com.rkeelan.rune.core.MergeOutcome
import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8
import com.rkeelan.rune.editor.Blocks
import com.rkeelan.rune.editor.EditorPosition
import com.rkeelan.rune.editor.ScrollAnchor
import com.rkeelan.rune.runeLog
import com.rkeelan.rune.sinceProcessStart
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Where to open a file: at its start, at a byte offset, at the start of a zero-based line, at a [SavedPosition], or where the editor
 * was when Rune last left the file, as its tab or the recent files remember it, if they do, and otherwise at its start.
 */
sealed interface OpenAt {
    data object Start : OpenAt

    data class Offset(val offset: Long) : OpenAt

    data class Line(val line: Long) : OpenAt

    data class Position(val position: SavedPosition) : OpenAt

    data object Remembered : OpenAt
}

/**
 * The documents open, in no order that means anything, the editor's [tabs], which order them, and the files opened before
 * ([recents]). Opening reads the file's first screen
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
class Documents(private val host: DocumentHost, val recents: Recents, private val record: TabsRecord? = null) {
    val open = mutableStateListOf<OpenDocument>()

    /**
     * The documents an earlier process had open, whose journals hold their edits, in the order of the recent files. Home lists
     * them after [open] until each is opened or closed. None holds its file, so no provider is asked anything as the app starts.
     */
    val restored = mutableStateListOf<RestoredDocument>()

    /**
     * The tabs of the editor, in their order: each document in [open] and in [restored], one tab each. A document opened is added at
     * the end, and one put back, as Undo puts back one closed, returns to the place it had. Opening a restored document, reloading a
     * document, and moving it to another key put the new document in the old one's place.
     */
    val tabs = mutableStateListOf<ListedDocument>()

    /** Where each document taken off [tabs] by [close] was, for [undoClose] and [finishClose] to put it back there. */
    private val tabPlaces = HashMap<ListedDocument, Int>()

    /**
     * The journals that could not be replayed, newest first, each set aside where nothing deletes it but [finishClose]. Home lists
     * them above the recent files. Each opens as its [RecoveredFile], whose document is in [open] while it is open.
     */
    val kept = mutableStateListOf<KeptJournal>()

    /** When the oldest open still waited for was asked for, in [SystemClock.elapsedRealtime] milliseconds, or null if none is. */
    var openingSince: Long? by mutableStateOf(null)
        private set

    /** The keys of the files whose opens are still waited for, as a restored document's tab shows while it opens. */
    var openingKeys: Set<String> by mutableStateOf(emptySet())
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

    /**
     * Whether [restored] has been filled from [found]. Until then a recent file may be one whose restored document is still to be
     * listed, which takes its name and its IDs in OneDrive from the recent file.
     */
    var listedRestored: Boolean by mutableStateOf(false)
        private set

    /**
     * Removing the directories earlier processes left without a journal to recover, then finding those they left with one, and
     * reading from each journal whether it holds unsaved edits. Every open, and every close of a restored document, waits for it.
     * Nothing here deletes a journal.
     */
    private val cleaned: CompletableFuture<*> =
        CompletableFuture.runAsync({
            // Whatever any of these throws is caught, not only a failure of storage: left uncaught, it would fail this work, and
            // with it every open that waits for it.
            try {
                host.removeUnusedDirectories()
            } catch (e: Exception) {
                runeLog("could not remove unused directories: $e")
            }
            val journals =
                try {
                    host.findJournals()
                } catch (e: Exception) {
                    runeLog("could not find the journals earlier processes left: $e")
                    emptyList()
                }
            val kept =
                try {
                    host.findKept()
                } catch (e: Exception) {
                    runeLog("could not find the journals earlier processes kept: $e")
                    emptyList()
                }
            val recorded =
                try {
                    record?.read()
                } catch (e: Exception) {
                    runeLog("could not read the tabs an earlier process had open: $e")
                    null
                }
            found.complete(Found(journals, kept, recorded))
            host.main.post(::listRestored)
            for (journal in journals) {
                val status =
                    try {
                        Journal.status(journal.directory.toPath())
                    } catch (e: Exception) {
                        runeLog("could not read the journal of ${journal.key}: $e")
                        JournalStatus(modified = true, suspect = false)
                    }
                host.main.post {
                    restoredFor(journal.key)?.let {
                        it.dirty = status.modified
                        it.suspect = status.suspect
                        it.overlapsOpen = status.overlaps
                    }
                    keptFor(journal.key)?.journalled = status.modified
                }
            }
        }, host.opens)

    fun find(key: String): OpenDocument? = open.firstOrNull { it.key == key }

    /** Whether [key] names a file in Rune's own storage, as the text recovered from a kept journal is, rather than a file of the user's. */
    fun isPrivate(key: String): Boolean = host.isPrivate(key)

    /**
     * Records that Rune renamed the file [key] names to [name], in the recent files, the open document of it, which [before] and
     * [after] restamp (see [OpenDocument.renamed]), and the restored document of it, whether listed or closing while Undo is offered.
     */
    fun renamed(key: String, name: String, before: FileStamp, after: FileStamp) {
        recents.renamed(key, name)
        (open.firstOrNull { it.key == key } ?: closing.firstOrNull { it.key == key })?.renamed(name, before, after)
        restoredFor(key)?.name = name
    }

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
        val journalled = found.journals.mapTo(HashSet()) { it.key }

        // Lists a restored document of the file [identity] names, unless it is listed or open already. Text recovered from a kept
        // journal, edited before the process was killed, is listed as its kept journal, which opens it.
        fun list(identity: RecentFile) {
            val key = identity.key
            if (find(key) != null || restoredFor(key) != null || host.isPrivate(key)) return
            val file = recent[key]?.let(recents.files::get)
            restored += RestoredDocument(key, file?.name ?: identity.name, file?.location ?: identity.location, identity, journalled = key in journalled)
        }
        // The tabs the record kept, in their order. One whose document was being moved is under whichever key its journal is now
        // under, since the move renames the journal's directory before the record learns that it is done.
        // The key each recorded tab comes back under, by the key it was recorded under, for the tab shown last to follow it.
        val cameBackAs = HashMap<String, String>()
        found.recorded?.tabs?.forEach { tab ->
            val moved = tab.movingTo?.takeIf { it.key in journalled || tab.file.key !in journalled }
            val identity = moved ?: tab.file
            cameBackAs[tab.file.key] = identity.key
            tab.movingTo?.let { cameBackAs[it.key] = identity.key }
            list(identity)
        }
        // The tab shown last, unless this process has shown one already, under the key it came back under.
        if (shown == null) found.recorded?.shown?.let { shownBefore = cameBackAs[it] ?: it }
        // Then any journal the record did not have, as for a document closed while Undo was offered, in the order of the recent files;
        // those not among them come last, as they were found.
        found.journals.sortedBy { recent[it.key] ?: Int.MAX_VALUE }.forEach { journal ->
            val file = recent[journal.key]?.let(recents.files::get)
            list(file ?: RecentFile(journal.key, DocumentFile.nameOf(journal.key), "", openedAt = 0))
        }
        // Ahead of any opened before they were listed.
        tabs.addAll(0, restored.filter { it !in tabs })
        found.kept.mapTo(kept) { journal ->
            val file = recent[journal.key]?.let(recents.files::get)
            KeptJournal(journal.directory, file?.name ?: DocumentFile.nameOf(journal.key), journal.recovered)
        }
        tabsChanged()
        runeLog("restored ${restored.size} documents and ${kept.size} kept journals (+${sinceProcessStart()} ms)")
    }

    /**
     * Opens [file] at [at], and calls [onOpened] once its first screen has been read. A file already open is not opened again; it
     * moves to [at] if that is a byte offset. A file whose document is closing gets that document back, as [undoClose] does, so
     * that [finishClose] leaves it open. A file already being opened is not opened again, unless that open was cancelled, and this
     * then returns false.
     *
     * Why the file could not be opened goes to [onFailed], if given, as when Rune's picker opened it and says why under its own
     * title, and otherwise to [error], which Home shows.
     *
     * A file whose key a document is being moved to ([move]) is not opened, and this returns false, since the move is about to list
     * the document of its journal.
     */
    fun open(file: DocumentFile, at: OpenAt = OpenAt.Start, onFailed: ((String) -> Unit)? = null, onOpened: (OpenDocument) -> Unit): Boolean {
        if (moves[file.key]?.to?.key == file.key) return false
        val from = if (at == OpenAt.Remembered) remembered(file.key)?.let(OpenAt::Position) ?: OpenAt.Start else at
        reclaim(file.key)
        closing.firstOrNull { it.key == file.key }?.let { document ->
            closing.remove(document)
            open.add(document)
            putBackTab(document)
            if (!host.isPrivate(document.key)) recents.opened(document.file)
        }
        find(file.key)?.let { document ->
            if (from is OpenAt.Offset) document.position = document.position.jumpingTo(from.offset)
            onOpened(document)
            return true
        }
        if (file.key in opening) return false
        val attempt = Opening(file, from, onFailed, onOpened, after = journalWork[file.key] ?: cleaned)
        followJournalWork(file.key, attempt.journalDone)
        opening[file.key] = attempt
        openingChanged()
        error = null
        host.opens.execute { load(attempt) }
        return true
    }

    /**
     * Puts the restored document or the kept journal of [key] back on its list, if [close] took it off and Undo is still offered,
     * so that [finishClose] leaves it: an open of the file replays the restored document's journal, and reads the text recovered
     * from the kept one, so neither may be deleted under it. An open that succeeds takes the restored document off the list as it
     * lists the document, and one that fails leaves it there, with its journal.
     */
    private fun reclaim(key: String) {
        closingRestored.firstOrNull { it.key == key }?.let { document ->
            closingRestored.remove(document)
            restored.add(document)
            putBackTab(document)
        }
        closingKept.firstOrNull { it.key == key }?.let { journal ->
            closingKept.remove(journal)
            kept.add(0, journal)
        }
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
                val _ = raw?.let { runCatching { it.close() } }
                // Unless this open looked for a journal, the next work on the directory need not wait for it.
                attempt.skipJournal()
            }
        try {
            document.openedAt = attempt.requested
            // Through the document rather than the file, whose offsets differ from the document's once a journal has been replayed.
            val at = attempt.at
            document.position =
                if (at is OpenAt.Position) {
                    restoredPosition(document.document.tree, at.position)
                } else {
                    EditorPosition.at(resolve(document.document.tree, at, attempt::isCancelled))
                }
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
            open.add(document)
            // One closed since this open was asked for, while Undo is still offered, would otherwise have its journal deleted
            // under the document.
            reclaim(file.key)
            // In its restored document's place among the tabs, if it had one, or else at the end.
            replaceTab(restored.firstOrNull { it.key == file.key }, document)
            restored.removeAll { it.key == file.key }
            // Text recovered from a kept journal is reached through the journal, not among the recent files.
            if (!host.isPrivate(file.key)) recents.opened(file)
            followFolder(file)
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
            tabs.removeAll { it is RestoredDocument && it.key == file.key }
            tabsChanged()
            // One closed since the open was asked for has no journal left to delete, or to bring back with Undo.
            closingRestored.filter { it.key == file.key }.forEach { tabPlaces.remove(it) }
            closingRestored.removeAll { it.key == file.key }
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
            // A restored document closed since this open was asked for stays listed, with its journal, as one never closed does.
            reclaim(file.key)
            // A file that never opened has only a stand-in for its name, unless it has been opened before.
            val name = identityOf(file.key)?.name ?: file.name
            // A file with a journal is a restored document, whose edits stay in the journal until it is closed. A restored document
            // without one, of a tab that was never edited, has nothing to keep.
            val restoredDocument = restoredFor(file.key)
            val restored = restoredDocument?.journalled == true
            val own = file.failureMessage(e)
            attempt.fail(
                when {
                    own != null -> if (restored) "$own. $EDITS_KEPT" else own
                    e !is SecurityException -> "Could not open $name: ${e.message ?: e::class.java.simpleName}"
                    restored -> noAccessToOpenRestored(name)
                    restoredDocument != null -> noAccessToOpenTab(name)
                    else -> "No access to $name; open it again from its app or with Open"
                },
            )
        }
    }

    private fun openingChanged() {
        openingSince = opening.values.minOfOrNull { it.requested }?.let { it / 1_000_000 }
        openingKeys = opening.keys.toSet()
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
     * unchanged or incomplete, with the edits deleted. Nor is a document being reloaded ([ListedDocument.isReloading]), which the
     * reload may already have closed itself, to replace it with the new version.
     */
    fun close(document: ListedDocument): Int {
        if (document.isSaving) {
            runeLog("${document.name} was not closed, since it is saving")
            return -1
        }
        if (document.isReloading) {
            runeLog("${document.name} was not closed, since it is reloading")
            return -1
        }
        // So that opening the file again from the recent files returns to where the editor was.
        when (document) {
            is OpenDocument -> if (!host.isPrivate(document.key)) recents.remember(mapOf(document.key to SavedPosition.of(positionOf(document))))
            is RestoredDocument -> document.identity?.position?.let { recents.remember(mapOf(document.key to it)) }
            is KeptJournal -> {}
        }
        return when (document) {
            is OpenDocument -> {
                val index = open.indexOf(document)
                if (index >= 0) {
                    open.removeAt(index)
                    closing.add(document)
                    takeTab(document)
                }
                index
            }

            is RestoredDocument -> {
                val index = restored.indexOf(document)
                if (index >= 0) {
                    restored.removeAt(index)
                    closingRestored.add(document)
                    takeTab(document)
                }
                index
            }

            // With the document of its recovered text, if that is open, so that Undo brings both back.
            is KeptJournal -> {
                val index = kept.indexOf(document)
                if (index >= 0) {
                    kept.removeAt(index)
                    closingKept.add(document)
                    document.document?.let {
                        if (open.remove(it)) {
                            closing.add(it)
                            takeTab(it)
                        }
                    }
                }
                index
            }
        }
    }

    /** Puts [document], closed with [close], back at [index], unless it has been opened again since. */
    fun undoClose(document: ListedDocument, index: Int) {
        when (document) {
            // A document whose close was refused, as one being moved is, was never taken off the list.
            is OpenDocument -> if (closing.remove(document) && document !in open) {
                open.add(index.coerceIn(0, open.size), document)
                putBackTab(document)
            }

            is RestoredDocument -> if (closingRestored.remove(document)) {
                restored.add(index.coerceIn(0, restored.size), document)
                putBackTab(document)
            }

            is KeptJournal -> if (closingKept.remove(document)) {
                kept.add(index.coerceIn(0, kept.size), document)
                document.document?.let { if (closing.remove(it)) putBack(it) }
            }
        }
    }

    /** Whether [document] has been closed with [close], and neither brought back, opened again, nor closed for good. */
    fun isClosing(document: ListedDocument): Boolean = document in closing || document in closingRestored || document in closingKept

    /**
     * Closes [document] for good, unless it has been brought back or opened again: closes its file, if it has one open, and
     * deletes its journal and private copies. A restored document or a kept journal whose file is being opened goes back on its
     * list instead ([reclaim]). An open document's own open finished with the journal directory before it was
     * listed, so the deletion waits only for the document's own work on its file. An open document being saved, as it can be if
     * the save began after [close], goes back to the top of the list instead, since [close] would have refused it. A restored
     * document's deletion waits for the journals to have been found, and for any open of its file still waited for. A kept journal
     * is deleted with the text recovered from it and that text's own journal, unless that text is being saved, when the two go
     * back on their lists instead.
     */
    fun finishClose(document: ListedDocument) {
        when (document) {
            is OpenDocument -> {
                // A document whose close was refused, as one being moved is, was never taken off the list, and a move may since have
                // replaced it.
                if (!closing.remove(document) || document in open) return
                if (document.isSaving || document.isReloading) {
                    runeLog("${document.name} was not closed, since it is saving or reloading")
                    putBack(document)
                    return
                }
                tabPlaces.remove(document)
                runeLog("closed ${document.name}")
                // The row of the kept journal whose recovered text it showed, if it did, no longer reads it, and the text's own
                // edits go with their journal.
                keptFor(document.key)?.let { journal ->
                    if (journal.document === document) {
                        journal.document = null
                        journal.journalled = false
                    }
                }
                followJournalWork(document.key, document.release())
            }

            is RestoredDocument -> {
                // An open of its file still waited for replays its journal, so the document goes back on its list instead, where
                // the open takes it off as it lists its document, or leaves it, with its journal, if it fails.
                if (document.key in opening) return reclaim(document.key)
                if (!closingRestored.remove(document)) return
                tabPlaces.remove(document)
                runeLog("closed ${document.name}, restored and never opened")
                val key = document.key
                val after = journalWork[key] ?: cleaned
                followJournalWork(key, after.handle { _, _ -> }.thenRunAsync({ host.deleteJournal(key) }, host.opens))
            }

            // Its recovered text's document, if open, closes first, deleting the journal of its own edits, so that nothing still
            // reads the recovered text when the kept journal's directory, which holds it, is deleted.
            is KeptJournal -> {
                // An open of its recovered text still waited for reads the text, so the journal goes back on its list instead.
                if (document.key in opening) return reclaim(document.key)
                if (!closingKept.remove(document)) return
                if (document.isSaving) {
                    runeLog("the journal of ${document.name} kept in ${document.directory.name} was not discarded, since its text is saving")
                    kept.add(0, document)
                    document.document?.let { if (closing.remove(it)) putBack(it) }
                    return
                }
                runeLog("discarded the journal of ${document.name} kept in ${document.directory.name}")
                val key = document.key
                val recovered = document.document?.takeIf { closing.remove(it) }
                recovered?.let { tabPlaces.remove(it) }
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

    /** The reloads in progress, by the key of the file each opens again. */
    private val reloads = HashMap<String, Reloading>()

    /**
     * Reload, from the editor's menu: picks up a new version of [document]'s file, if there is one. The file is asked whether it
     * has changed since it was opened or last saved. If it has not, the document stays as it is, unsaved edits included, and the
     * line under its name says so. If it has, a document without unsaved edits opens the new version in its place, at [at], a byte
     * offset, or where it was. One with unsaved edits opens it with the edits put back on it, if none of them touches a line that
     * changed ([Merge]); otherwise, or if they cannot be put back at all, it asks, as a save that finds the change does
     * ([OpenDocument.askAboutChange]). A document that has stopped reading its file counts as changed without asking.
     */
    fun reload(document: OpenDocument, at: Long? = null) {
        if (!canReload(document)) return
        document.clearNotice()
        document.checkForReload { changed ->
            if (!canReload(document)) return@checkForReload
            when {
                changed == null -> document.announce("Couldn't check whether ${document.name} has changed")
                !changed -> document.announce("${document.name} hasn't changed")
                document.dirty && !document.canMerge -> document.askAboutChange()
                else -> reopen(document, at, Settling.ASK)
            }
        }
    }

    /**
     * Reload, in the bar that asks about a change to the file, for a document that can neither put its edits back nor be saved as a
     * new file: opens the new version of [document]'s file in its place, at [at] or where it was, with its unsaved edits put back on
     * it if none of them touches a line that changed, and otherwise sets them aside as a kept journal, which Home lists for them to
     * be recovered from.
     */
    fun reloadSettingAside(document: OpenDocument, at: Long? = null) {
        if (!canReload(document)) return
        // Leaves the question the bar asked.
        document.cancelSave()
        reopen(document, at, Settling.SET_ASIDE)
    }

    /**
     * Resolve, in the bar that asks about a change to the file, for a document that can put its edits back
     * ([OpenDocument.canResolve]): opens the new version of [document]'s file in its place, at [at] or where it was, with the edits
     * put back on it, and where they conflict with the file's changes, the user's lines in the text and the new version's beside
     * them, for the editor to settle one at a time. Edits that cannot be put back leave the document as it was, and the bar asks
     * again, with Resolve disabled. Nothing is saved, whether Save or Reload found the change.
     */
    fun resolve(document: OpenDocument, at: Long? = null) {
        if (!canReload(document)) return
        document.cancelSave()
        reopen(document, at, Settling.OPEN)
    }

    /**
     * Stops waiting for [document]'s file to open again, unless the reload has already begun to close the document, and says so.
     * The document goes on as it was, with its edits; a file its provider gives afterwards is closed unseen.
     */
    fun cancelReload(document: OpenDocument) {
        val attempt = reloads[document.key]?.takeIf { it.document === document } ?: return
        if (attempt.committed) return
        attempt.cancelled = true
        reloads.remove(document.key)
        attempt.signal.cancel()
        val waited = formatWait(SystemClock.elapsedRealtime() - attempt.requested)
        runeLog("cancelled reloading ${document.name} after $waited")
        document.endReload()
        document.announce("Stopped reloading after $waited")
    }

    private fun canReload(document: OpenDocument): Boolean = document in open && !document.isSaving && !document.isReloading && !document.overlapsOpen

    /**
     * Opens [document]'s file again, to replace it with the new version. The steps run in turn, each on the main thread or on a
     * thread of its own, and every one that waits on the provider or storage is off the main thread:
     *
     * 1. The document stops taking edits, and keeps its text on screen ([OpenDocument.beginReload]).
     * 2. The file is opened, and the bytes of its first screen read, which is all that waits on the provider ([fetch]). Until then
     *    Cancel leaves the document as it was, as does a failure, which the line under the name gives the reason for.
     * 3. If the document has unsaved edits, and its original can be compared with the new version ([OpenDocument.canMerge]), the
     *    edits are fitted to the new version ([merge]), which reads both in full. Cancel still leaves the document as it was. If an
     *    edit touches a line that changed, a reload from the menu stops, and the bar asks about the change; Resolve goes on, leaving
     *    the conflicts to settle. Edits that cannot be put back at all stop a reload from the menu, and Resolve, and the bar asks
     *    again; the bar's Reload sets them aside.
     * 4. The journal is flushed, and if the document has unsaved edits, their text is copied aside as a kept journal ([setAside]),
     *    even if they fit the new version.
     * 5. The document is closed with its journal as it was ([commit]); from here the reload cannot be cancelled.
     * 6. The journal is discarded, after the work asked for before on its directory, and the new version opened with a journal of
     *    its own ([replace]), so that nothing replays the old journal. Edits that fit are made in it and forced to its journal, and
     *    only then is the kept copy of them deleted.
     * 7. The new version takes the document's place in [open], under the same key, so the editor shows it in the same view
     *    ([replaced]).
     *
     * At every step the journal, the kept copy of its text, or the new version's journal holds the edits, so the app being killed
     * loses none of them; between steps 4 and 6 more than one does, and Home may then list both.
     */
    private fun reopen(document: OpenDocument, at: Long?, settle: Settling) {
        val attempt = Reloading(document, (at ?: document.position.let { it.jump ?: it.anchor.start }).coerceAtLeast(0), settle)
        reloads[document.key] = attempt
        document.beginReload(attempt.requested)
        runeLog("reloading ${document.name}")
        host.opens.execute { fetch(attempt) }
    }

    /** Step 2 of [reopen]: opens the file again, on a thread of its own, which may wait on the provider for as long as it takes. */
    private fun fetch(attempt: Reloading) {
        val file = attempt.document.file
        var raw: ByteSource? = null
        try {
            val opened = file.open(attempt.signal)
            raw = opened
            // A file in OneDrive is stamped as its download began, so that the stamp is of the version the download holds.
            val stamp = (opened as? OneDriveDownload)?.opened ?: file.stamp(attempt.signal)
            file.describe(attempt.signal)
            readFirstScreen(opened, attempt.at)
            raw = null
            host.main.post { fetched(attempt, opened, stamp) }
        } catch (e: Exception) {
            // A provider can throw anything across Binder, and an exception left uncaught on this thread would end the app. Cancel
            // stops a download, which fails the read of its first screen.
            host.main.post { reloadFailed(attempt, e) }
        } finally {
            val _ = raw?.let { runCatching { it.close() } }
        }
    }

    /** After step 2 of [reopen], on the main thread: fits the edits to the new version, or sets them aside, if the reload goes on. */
    private fun fetched(attempt: Reloading, raw: ByteSource, stamp: FileStamp?) {
        if (attempt.cancelled) {
            host.opens.execute { val _ = runCatching { raw.close() } }
            return
        }
        // The document takes no edits while it reloads, so whether it has any is settled, and so is its version.
        val document = attempt.document
        // The original the file held when it was opened or last saved, which a save whose write failed does not change.
        val base = if (document.canMerge) document.document.mergeBase() else null
        when {
            !document.dirty -> host.opens.execute { setAside(attempt, raw, stamp, edited = false, merged = null) }
            base != null -> host.opens.execute { merge(attempt, raw, stamp, base) }
            else -> notMerged(attempt, raw, stamp)
        }
    }

    /**
     * Step 3 of [reopen], on a thread of its own: fits the edits that make the document's version from [base]'s original, the file as
     * it was opened or last saved, to the new version, [raw], which may take as long as reading both does.
     */
    private fun merge(attempt: Reloading, raw: ByteSource, stamp: FileStamp?, base: MergeBase) {
        val started = SystemClock.elapsedRealtime()
        // A read that failed, as a provider or the network can, which trying again may get past, unlike the merge giving up.
        var failure: Exception? = null
        val outcome =
            try {
                Merge.onto(raw, base, cancelled = { attempt.signal.isCanceled }, limits = host.mergeLimits)
            } catch (e: Exception) {
                // A provider can throw anything across Binder, and Cancel stops the merge with an exception; either left uncaught on
                // this thread would end the app.
                failure = e
                MergeOutcome.NotMerged("$e")
            } catch (e: OutOfMemoryError) {
                // Too much to hold, as the merge's limits are meant to catch, which trying again would meet again.
                MergeOutcome.NotMerged("$e")
            }
        val why = (outcome as? MergeOutcome.NotMerged)?.why
        val ms = SystemClock.elapsedRealtime() - started
        runeLog("merging the edits to ${attempt.document.name} ${if (why == null) "succeeded" else "failed: $why"} ms=$ms")
        val failed = failure
        host.main.post {
            // The new version is a save never marked saved, so the file holds that save, and later merges start from it.
            if (!attempt.cancelled) (outcome as? MergeOutcome.Merged)?.heldSave?.let(attempt.document.document::fileHoldsSave)
            when {
                attempt.cancelled -> host.opens.execute { val _ = runCatching { raw.close() } }

                // Whatever was asked for, the bar asks again, as it did, so that trying again does what was meant.
                // The bar's Reload sets the edits aside whatever the merge came to.
                failed != null && attempt.settle != Settling.SET_ASIDE -> {
                    stopToAsk(attempt, raw, null, refused = false)
                    val document = attempt.document
                    val why = document.file.failureMessage(failed) ?: "Couldn't read ${document.name}"
                    document.announce("$why. Edits kept; try again.", wholeLine = true)
                }

                outcome is MergeOutcome.Merged && (outcome.overlaps.isEmpty() || attempt.settle.opensOverlaps) ->
                    host.opens.execute { setAside(attempt, raw, stamp, edited = true, merged = outcome) }

                // Edits that overlap the file's changes are asked about, with how many there are.
                outcome is MergeOutcome.Merged && attempt.settle == Settling.ASK -> stopToAsk(attempt, raw, outcome.overlaps.size, refused = false)

                outcome is MergeOutcome.Merged -> host.opens.execute { setAside(attempt, raw, stamp, edited = true, merged = null) }

                else -> notMerged(attempt, raw, stamp, refused = true)
            }
        }
    }

    /**
     * After step 3 of [reopen], on the main thread, when the edits cannot be put back on the new version, as [refused] says, or
     * cannot be compared with it: the bar's Reload goes on to set the edits aside, and any other reload stops, leaving the document
     * as it was, and the bar asks about the change.
     */
    private fun notMerged(attempt: Reloading, raw: ByteSource, stamp: FileStamp?, refused: Boolean = false) {
        if (attempt.settle == Settling.SET_ASIDE) {
            host.opens.execute { setAside(attempt, raw, stamp, edited = true, merged = null) }
        } else {
            stopToAsk(attempt, raw, null, refused)
        }
    }

    /**
     * Stops [attempt], leaving the document as it was, and has the bar ask about the change, saying how many edits [overlap] the
     * file's changes if that is known, or that putting them back was [refused].
     */
    private fun stopToAsk(attempt: Reloading, raw: ByteSource, overlap: Int?, refused: Boolean) {
        val document = attempt.document
        reloads.remove(document.key)
        host.opens.execute { val _ = runCatching { raw.close() } }
        document.endReload()
        document.askAboutChange(overlap, refused)
    }

    /**
     * Step 4 of [reopen], on a thread of its own: flushes the journal, and copies the text of its edits aside, if [edited], whether
     * or not they were [merged] onto the new version.
     */
    private fun setAside(attempt: Reloading, raw: ByteSource, stamp: FileStamp?, edited: Boolean, merged: MergeOutcome.Merged?) {
        val document = attempt.document
        val kept =
            try {
                document.document.journal?.flush()
                if (edited) host.keepText(document.key) else null
            } catch (e: Exception) {
                runeLog("could not set aside the edits to ${document.name} to reload it: $e")
                val _ = runCatching { raw.close() }
                host.main.post { reloadFailed(attempt, e) }
                return
            }
        host.main.post { commit(attempt, raw, stamp, kept, merged) }
    }

    /**
     * Step 5 of [reopen], on the main thread: closes the document, leaving its journal, and then replaces it, after the work asked
     * for before on its journal's directory. A reload cancelled meanwhile deletes the copy of the edits it made instead.
     */
    private fun commit(attempt: Reloading, raw: ByteSource, stamp: FileStamp?, kept: File?, merged: MergeOutcome.Merged?) {
        if (attempt.cancelled) {
            host.opens.execute {
                val _ = runCatching { raw.close() }
                kept?.let(host::deleteKept)
            }
            return
        }
        val document = attempt.document
        attempt.committed = true
        document.reloadCommitted()
        val closed = document.releaseForReload()
        val key = document.key
        val after = journalWork[key] ?: cleaned
        val replaced =
            CompletableFuture.allOf(closed, after.handle { _, _ -> }).handleAsync({ _, _ ->
                replace(attempt, raw, stamp, kept, merged)
            }, host.opens)
        followJournalWork(key, replaced)
    }

    /**
     * Step 6 of [reopen], on a thread of its own: discards the document's journal, so that the new version starts one of its own
     * rather than replaying it, and opens the new version, with the [merged] edits made in it, reading its first screen. Once its
     * journal holds the edits, the copy of them [kept] is deleted. The file is read again to open it, so the edits are made only if
     * it still holds the bytes they were placed by, and are otherwise left set aside in [kept].
     */
    private fun replace(attempt: Reloading, raw: ByteSource, stamp: FileStamp?, kept: File?, merged: MergeOutcome.Merged?) {
        val document = attempt.document
        val directory = host.journalDirectory(document.key).toPath()
        val fresh =
            try {
                Journal.discard(directory)
                if (Journal.exists(directory)) throw IOException("its journal could not be deleted")
                OpenDocument(document.file, host, raw, stamp)
            } catch (e: Throwable) {
                // Anything left uncaught here would be lost in the future that runs this, leaving the document reloading for good.
                val _ = runCatching { raw.close() }
                host.main.post { replaceFailed(attempt, kept, e.asException()) }
                return
            }
        var putBack = false
        try {
            fresh.openedAt = SystemClock.elapsedRealtimeNanos()
            val tree = fresh.document.tree
            val fitting = merged?.takeIf { it.fits(tree.length) { p, d, o, n -> tree.readThrough(p, d, o, n) } }
            if (merged != null && fitting == null) runeLog("${fresh.name} changed again while its edits were fitted to it, so they are set aside")
            val at = fitting?.map(attempt.at) ?: attempt.at
            if (fitting != null) {
                putBack = true
                fresh.putBack(fitting.replacements, fitting.overlaps, fitting.fromTheirs)
            }
            fresh.position = EditorPosition.at(at.coerceIn(0, fresh.document.length))
            fresh.loadFirstScreen()
        } catch (e: Throwable) {
            val _ = runCatching { fresh.abandon() }
            // Edits made in part, or not forced to storage, must never be replayed; the copy of them in [kept] holds them all.
            if (putBack) {
                val _ = runCatching { Journal.discard(directory) }
            }
            host.main.post { replaceFailed(attempt, kept, e.asException()) }
            return
        }
        // The new version's journal holds the edits now, so the copy of them is no longer needed, unless the merge found none.
        val keeping = !putBack || merged?.let(::keepsSetAside) == true
        if (!keeping) kept?.let(host::deleteKept)
        if (putBack && keeping) runeLog("${fresh.name} had unsaved edits, but none were found to put back, so they stay set aside")
        host.main.post { replaced(attempt, fresh, if (keeping) kept else null, putBack) }
    }

    /**
     * Whether the copy of a document's edits set aside for a reload is kept, listed on Home, although [merged] put the edits back
     * on the new version. A document with unsaved edits whose merge finds none to put back may have lost track of them, as it would
     * by merging from an original the file never held, so the copy is kept rather than trusted to be empty. Text typed and then
     * deleted again also leaves unsaved edits with none to find, and its copy is kept too. A new version that is a save never marked
     * saved holds every edit up to it, so finding none after it is no sign of any lost.
     */
    private fun keepsSetAside(merged: MergeOutcome.Merged): Boolean = merged.editCount == 0 && merged.heldSave == null

    private fun Throwable.asException(): Exception = this as? Exception ?: IOException(toString(), this)

    /**
     * Step 7 of [reopen], on the main thread: puts [fresh] in the document's place, and lists the edits set aside in [kept], or says
     * they were put back on it, if [merged].
     */
    private fun replaced(attempt: Reloading, fresh: OpenDocument, kept: File?, merged: Boolean) {
        val document = attempt.document
        reloads.remove(document.key)
        val index = open.indexOf(document)
        if (index < 0) {
            runeLog("${document.name} was reloaded after it was closed, and the new version was closed")
            host.opens.execute { fresh.abandon() }
            kept?.let { this.kept.add(0, KeptJournal(it, document.name)) }
            forgetRecovered(document)
            return
        }
        open[index] = fresh
        replaceTab(document, fresh)
        // Text recovered from a kept journal is listed as the journal, whose row reads the document open on the text.
        keptFor(fresh.key)?.let { if (it.document === document) it.document = fresh }
        kept?.let { this.kept.add(0, KeptJournal(it, fresh.name)) }
        fresh.startIndex()
        fresh.startCopy()
        if (merged) fresh.onEdited(hasSelection = false)
        // Conflicts to settle, or settled, say so in the line under the name themselves.
        if (!fresh.overlapsOpen && !fresh.overlapsResolved) {
            fresh.announce(
                when {
                    kept != null -> RELOADED_SETTING_ASIDE
                    merged -> "Reloaded ${fresh.name} with your edits"
                    else -> "Reloaded ${fresh.name}"
                },
                wholeLine = kept != null,
            )
        }
        runeLog(
            "reloaded ${fresh.name} size=${fresh.document.length} ms=${SystemClock.elapsedRealtime() - attempt.requested} " +
                "setAside=${kept != null} merged=$merged",
        )
    }

    /**
     * After a failure in step 6 of [reopen]: the document is closed, and its journal discarded, so it leaves the list, with Home
     * saying why. Edits it had are in [kept], which Home lists.
     */
    private fun replaceFailed(attempt: Reloading, kept: File?, e: Exception) {
        val document = attempt.document
        reloads.remove(document.key)
        runeLog("could not reload ${document.key} after it was closed: $e")
        open.remove(document)
        tabs.remove(document)
        tabsChanged()
        kept?.let { this.kept.add(0, KeptJournal(it, document.name)) }
        forgetRecovered(document)
        val why = document.file.failureMessage(e) ?: e.message ?: e::class.java.simpleName
        val edits = if (kept != null) ". Its edits are kept, listed as Edits not put back." else ""
        error = "Could not reload ${document.name}: $why$edits"
    }

    /**
     * Unlinks [document], which a reload or a move has closed without putting another in its place, from the kept journal whose
     * recovered text it showed, if it did, so that the journal's row no longer reads it, and opening the journal opens the text
     * again.
     */
    private fun forgetRecovered(document: OpenDocument) {
        keptFor(document.key)?.let { if (it.document === document) it.document = null }
    }

    /**
     * After a failure in steps 2 to 4 of [reopen], or after it was cancelled: the document goes on as it was, with its edits, and
     * the line under its name says why, unless it was cancelled.
     */
    private fun reloadFailed(attempt: Reloading, e: Exception) {
        val document = attempt.document
        // A cancelled reload has said so already.
        if (reloads[document.key] !== attempt) return
        reloads.remove(document.key)
        runeLog("could not reload ${document.key} after ${SystemClock.elapsedRealtime() - attempt.requested} ms: $e")
        document.endReload()
        val why =
            document.file.failureMessage(e) ?: when (e) {
                is SecurityException -> "No access to ${document.name}"
                else -> "Couldn't reload ${document.name}: ${e.message ?: e::class.java.simpleName}"
            }
        document.announce(if (document.dirty) "$why. Edits kept." else why, wholeLine = true)
    }

    /** The moves in progress, by the keys each moves from and to. */
    private val moves = HashMap<String, Moving>()

    /** The key each file moved in this process has now, by the key it had, so that a screen saved under the old key finds it. */
    private val movedKeys = HashMap<String, String>()

    /** Hears, on the main thread, that the document of the key first given has moved to the second, as the screens must. */
    var onKeyMoved: ((from: String, to: String) -> Unit)? = null

    /** The key the file [key] named has now, which differs from [key] once its document has been moved in this process. */
    fun currentKey(key: String): String = movedKeys[key] ?: key

    /**
     * Moves [document] to [to], a file of another key, with its unsaved edits, undo history, and journal, as when a file is
     * recreated with a new item ID, or renamed to a new URI. Returns false, and does nothing, if the document cannot be moved
     * ([OpenDocument.canMove]), or if [to]'s key is in use: by an open document, closing or not, one being opened or moved, or a
     * restored document. Otherwise [onMoved] hears of the document that takes its place under [to]'s key, or [onFailed] why it
     * could not be moved, on the main thread. The steps run in turn, and only the first and last on the main thread:
     *
     * 1. The document stops taking edits, as during a reload, and its journal is flushed, so that every edit is in storage. A
     *    flush that fails leaves the document as it was.
     * 2. The document is closed with its journal as it was, keeping the file it reads, if it still reads the one it was opened from.
     * 3. After the work asked for before on both keys' journal directories, the journal is moved to [to]'s ([Journal.move]),
     *    unless that directory already holds a journal, and replayed under [to], reading the file kept in step 2 if it needs it,
     *    and the pages of the editor's place are read. Nothing in it asks a provider anything.
     * 4. The new document takes the old one's place in [open], and the recent files, the screens ([onKeyMoved]), and its editor's
     *    place follow it.
     *
     * A move that fails in step 3 leaves the journal under the key it had, and the document replayed from it there. The app being
     * killed at any point leaves one journal, under one key or the other (see [DocumentHost.findJournals]).
     *
     * [stamp], if given, is the stamp of [to]'s file, which is not the file the document recorded, as for a file made in place of
     * one deleted. The journal records it as it moves ([Journal.move]), and the moved document takes it, rather than the stamp the
     * document had, so that its next save matches the new file's tag, whenever the app is killed.
     *
     * With [savingAs], the document moves to a new file it is to be saved as, which it can whenever [OpenDocument.canSaveAs] says,
     * and the file it was opened from stays among the recent files, below the new one, rather than giving the new one its place.
     */
    fun move(
        document: OpenDocument,
        to: DocumentFile,
        stamp: FileStamp? = null,
        savingAs: Boolean = false,
        onFailed: (String) -> Unit = {},
        onMoved: (OpenDocument) -> Unit = {},
    ): Boolean {
        val from = document.key
        val key = to.key
        val inUse =
            key == from || host.isPrivate(key) || find(key) != null || closing.any { it.key == key } || key in opening || key in moves ||
                restoredFor(key) != null
        if (document !in open || !(if (savingAs) document.canSaveAs else document.canMove) || inUse) {
            runeLog("${document.name} was not moved to $key, since it cannot be moved now or the key is in use")
            return false
        }
        val attempt = Moving(document, to, stamp, savingAs, onMoved, onFailed)
        moves[from] = attempt
        moves[key] = attempt
        // So that the record has both keys while the journal may be under either: the journal moves only once this is written.
        attempt.recorded = tabsChanged()
        document.beginMove()
        runeLog("moving ${document.name} from $from to $key")
        host.opens.execute {
            try {
                document.document.journal?.flush()
            } catch (e: Exception) {
                host.main.post { moveFailed(attempt, e) }
                return@execute
            }
            host.main.post { releaseForMove(attempt) }
        }
        return true
    }

    /** After step 1 of [move] failed: the document goes on as it was, with its edits, and the line under its name says why. */
    private fun moveFailed(attempt: Moving, e: Exception) {
        val document = attempt.document
        runeLog("could not move ${document.name}: $e")
        moves.remove(document.key)
        moves.remove(attempt.to.key)
        tabsChanged()
        document.endReload()
        val why = "Couldn't move ${document.name}: ${e.message ?: e::class.java.simpleName}. Edits kept."
        document.announce(why, wholeLine = true)
        attempt.onFailed(why)
    }

    /** Step 2 of [move], on the main thread: closes the document, and moves its journal once the work on both keys is done. */
    private fun releaseForMove(attempt: Moving) {
        val document = attempt.document
        val from = document.key
        val key = attempt.to.key
        // The editor's view, if it shows the document, knows where it is better than the document does.
        val at = document.listener?.position() ?: document.position
        val (closed, file) = document.releaseForMove()
        val before =
            listOf(
                closed,
                (journalWork[from] ?: cleaned).handle { _, _ ->
                },
                (journalWork[key] ?: cleaned).handle { _, _ -> },
                attempt.recorded.handle { _, _ -> },
            )
        val relocated =
            CompletableFuture.allOf(*before.toTypedArray()).handleAsync({ _, _ ->
                try {
                    relocate(attempt, file, at)
                } catch (e: Throwable) {
                    // Whatever escapes, the move must end, or the document would stay unable to take edits or be closed.
                    runeLog("moving ${document.name} failed: $e")
                    val _ = file?.let { runCatching { it.close() } }
                    val where = runCatching { journalKey(attempt) }.getOrDefault(from)
                    host.main.post { relocateFailed(attempt, where, e as? Exception ?: RuntimeException(e)) }
                }
            }, host.opens)
        followJournalWork(from, relocated)
        followJournalWork(key, relocated)
    }

    /**
     * Step 3 of [move], on a thread of its own: moves the journal to [Moving.to]'s directory, and replays it there, or where it is
     * if it could not be moved, reading [file] if it needs the file. Returns once the replayed document is posted to the main thread.
     */
    private fun relocate(attempt: Moving, file: ByteSource?, at: EditorPosition) {
        val document = attempt.document
        val from = host.journalDirectory(document.key)
        val to = host.journalDirectory(attempt.to.key)
        val failure =
            try {
                if (Journal.exists(to.toPath())) throw IOException("${attempt.to.name} already has a journal")
                // A directory without a journal holds nothing a later open would keep.
                if (to.exists() && !to.deleteRecursively()) throw IOException("could not clear $to")
                Journal.move(from.toPath(), to.toPath(), attempt.to.key, attempt.stamp)
                null
            } catch (e: Exception) {
                e
            }
        val moved = failure == null || settleMove(from, to, attempt.to.key, document.key, unstamp = attempt.stamp != null)
        val reopened = if (moved) attempt.to else document.file
        val restamped = moved && attempt.stamp != null
        val fresh =
            try {
                OpenDocument(reopened, host, file, if (restamped) attempt.stamp else document.recordedStamp)
            } catch (e: IOException) {
                // Anything else ends the move as [releaseForMove] ends it.
                runeLog("could not open ${reopened.key} again after moving its journal: $e")
                val _ = file?.let { runCatching { it.close() } }
                host.main.post { relocateFailed(attempt, reopened.key, e) }
                return
            }
        try {
            fresh.openedAt = SystemClock.elapsedRealtimeNanos()
            fresh.loadFirstScreen((at.jump ?: at.anchor.start).coerceIn(0, fresh.document.length))
        } catch (e: Exception) {
            runeLog("could not read ${reopened.key} again after moving its journal: $e")
            // Closes its journal and its file, so that nothing holds the journal that Home then lists.
            val _ = runCatching { fresh.abandon() }
            host.main.post { relocateFailed(attempt, reopened.key, e) }
            return
        }
        host.main.post { relocated(attempt, fresh, at, failure.takeUnless { moved }, restamped) }
    }

    /** The key whose directory holds [attempt]'s journal now: the one it moves to once the journal is there, or else the one it had. */
    private fun journalKey(attempt: Moving): String {
        val to = host.journalDirectory(attempt.to.key).toPath()
        return if (Journal.exists(to) && Journal.peek(to).uri == attempt.to.key) attempt.to.key else attempt.document.key
    }

    /**
     * After [Journal.move] from [from] to [to] failed: deletes what it left, puts the journal back under [old], the key it had, if
     * its log already names [key], without the stamp the move recorded if [unstamp], and returns whether the journal is under [key]
     * after all, as when only the last force failed.
     */
    private fun settleMove(from: File, to: File, key: String, old: String, unstamp: Boolean): Boolean {
        if (!Journal.exists(from.toPath())) return Journal.exists(to.toPath()) && runCatching { Journal.peek(to.toPath()).uri }.getOrNull() == key
        try {
            Files.deleteIfExists(from.toPath().resolve(Journal.MOVED_LOG))
            if (Journal.peek(from.toPath()).uri != key) return false
        } catch (e: Exception) {
            runeLog("could not tidy the journal in $from after its move failed: $e")
            return false
        }
        // The log names [key], so the journal goes on to [to], as a later start would take it, or else back under [old].
        try {
            Journal.moveDirectory(from.toPath(), to.toPath())
            return true
        } catch (e: Exception) {
            runeLog("could not finish moving the journal in $from to $to: $e")
        }
        try {
            Journal.writeMoved(from.toPath(), old, unstamp = unstamp)
            Journal.replaceWithMoved(from.toPath())
        } catch (e: Exception) {
            runeLog("could not put the journal in $from back under $old: $e")
        }
        return false
    }

    /** Step 4 of [move], on the main thread: puts [fresh] in the document's place, under its new key unless [failure] kept it from it. */
    private fun relocated(attempt: Moving, fresh: OpenDocument, at: EditorPosition, failure: Exception?, restamped: Boolean) {
        val document = attempt.document
        val from = document.key
        moves.remove(from)
        moves.remove(attempt.to.key)
        val index = open.indexOf(document)
        if (index < 0) {
            // Nothing closes a document that is being moved, so this is only for safety.
            runeLog("${document.name} was moved after it was closed, and the moved document was closed")
            host.opens.execute { fresh.abandon() }
            return
        }
        fresh.takeOver(document, at, restamped)
        open[index] = fresh
        replaceTab(document, fresh)
        // Text recovered from a kept journal is listed as the journal, whose row reads the document open on the text. Saved as a
        // new file, the document has left the text, and taken the journal of its edits with it.
        keptFor(from)?.let { journal ->
            if (journal.document === document) journal.document = fresh.takeIf { it.key == from }
            if (fresh.key != from) journal.journalled = false
        }
        if (fresh.key != from) rekeyed(from, attempt.to, attempt.savingAs)
        followFolder(fresh.file)
        fresh.keptDirectory?.let { kept.add(0, KeptJournal(it, fresh.name)) }
        fresh.recoveryFailure?.let { error = it }
        fresh.startIndex()
        fresh.startCopy()
        if (failure != null) {
            runeLog("could not move ${document.name} to ${attempt.to.key}, and reopened it where it was: $failure")
            val why = "Couldn't move ${document.name}: ${failure.message ?: failure::class.java.simpleName}. Edits kept."
            fresh.announce(why, wholeLine = true)
            attempt.onFailed(why)
            return
        }
        runeLog("moved ${document.name} from $from to ${fresh.key}")
        attempt.onMoved(fresh)
    }

    /** Has the recent files follow the folder Graph gives for [file], if it is in OneDrive, so that they keep the one saving needs. */
    private fun followFolder(file: DocumentFile) {
        (file as? OneDriveFile)?.onParentChanged = { changed -> host.main.post { recents.renamed(changed) } }
    }

    /**
     * Has the recent files and the screens follow the file [from] named to [to], whose key its journal now has. A document saved
     * as a new file ([savingAs]) leaves the file it was opened from among the recent files, below the new one, and since [from]
     * still names that file, which may be opened again, a screen saved under it is not sent to [to] ([currentKey]).
     */
    private fun rekeyed(from: String, to: DocumentFile, savingAs: Boolean = false) {
        if (!savingAs) {
            movedKeys.entries.forEach { if (it.value == from) it.setValue(to.key) }
            movedKeys[from] = to.key
        }
        movedKeys.remove(to.key)
        when {
            !savingAs -> recents.moved(from, to)
            !host.isPrivate(to.key) -> recents.opened(to)
        }
        onKeyMoved?.invoke(from, to.key)
    }

    /**
     * After the document could not be replayed again under [key] in step 3 of [move]: it leaves the open documents, with Home saying
     * why, and its journal is listed as a restored document of [key], or as a kept journal if replaying it set it aside.
     */
    private fun relocateFailed(attempt: Moving, key: String, e: Exception) {
        val document = attempt.document
        moves.remove(document.key)
        moves.remove(attempt.to.key)
        open.remove(document)
        // Its tab goes to the restored document of its journal, if that is listed in its place.
        val tab = tabs.indexOf(document)
        tabs.remove(document)
        tabsChanged()
        forgetRecovered(document)
        val name = if (key == document.key) document.name else attempt.to.name
        if (key != document.key) rekeyed(document.key, attempt.to, attempt.savingAs)
        val why =
            if (e is JournalSetAsideException) {
                kept.add(0, KeptJournal(e.directory, name))
                e.message.orEmpty()
            } else {
                if (restoredFor(key) == null) {
                    val file = if (key == attempt.to.key) attempt.to else document.file
                    val listed = RestoredDocument(key, name, file.location, RecentFile.of(file, 0, SavedPosition.of(positionOf(document))))
                    restored.add(0, listed)
                    tabs.add(if (tab < 0) tabs.size else tab.coerceAtMost(tabs.size), listed)
                    tabsChanged()
                }
                "Couldn't move ${document.name}: ${e.message ?: e::class.java.simpleName}. $EDITS_KEPT"
            }
        error = why
        attempt.onFailed(why)
    }

    /**
     * The key of the document the editor showed last, which the record keeps, so that Home's Tabs shows it again once Android has
     * killed Rune.
     */
    var shown: String?
        get() = shownByThis ?: shownBefore
        set(value) {
            // Not unknown in place of one known, as before an earlier process's record has been read.
            if (value == null || value == shownByThis) return
            shownByThis = value
            tabsChanged()
        }

    /** The tab the editor showed last in this process, if it has shown one. */
    private var shownByThis: String? = null

    /** The tab the editor showed last in an earlier process, as its record keeps it, under the key it came back under. */
    private var shownBefore: String? = null

    /**
     * The file [key] names, as the recent files remember it, or else as its tab does, as for a tab whose file has left the recent
     * files, or null if neither knows it.
     */
    fun identityOf(key: String): RecentFile? =
        recents.files.firstOrNull { it.key == key } ?: restoredFor(key)?.identity ?: find(key)?.let { RecentFile.of(it.file, 0) }

    /**
     * Writes the tabs to the record, with each file's identity, and the file a document is being moved to, if it is. Text recovered
     * from a kept journal is left out, as its kept journal brings it back. Nothing is written until the tabs an earlier process left
     * have been listed, so that the record never loses them.
     */
    private fun tabsChanged(): CompletableFuture<*> {
        val record = record ?: return cleaned
        if (!listedRestored) return cleaned
        // A tab being moved is recorded as shown under the key it moves to, as start-up resolves it to whichever its journal is under.
        val shownKey = shown?.let { key -> moves[key]?.to?.key ?: key }
        return record.write(RecordedTabs(tabs.mapNotNull(::recordOf), shownKey))
    }

    private fun recordOf(tab: ListedDocument): RecordedTab? {
        if (host.isPrivate(tab.key)) return null
        return when (tab) {
            is OpenDocument -> {
                val position = SavedPosition.of(positionOf(tab))
                RecordedTab(RecentFile.of(tab.file, 0, position), moves[tab.key]?.to?.takeIf { it.key != tab.key }?.let { RecentFile.of(it, 0, position) })
            }

            is RestoredDocument -> RecordedTab(tab.identity?.copy(name = tab.name) ?: RecentFile(tab.key, tab.name, tab.location, 0))

            is KeptJournal -> null
        }
    }

    /** Takes [document] off [tabs], remembering its place there for [putBackTab]. */
    private fun takeTab(document: ListedDocument) {
        val index = tabs.indexOf(document)
        if (index < 0) return
        tabs.removeAt(index)
        tabPlaces[document] = index
        tabsChanged()
    }

    /** Puts [document] back among [tabs] where [takeTab] found it, or at the end if it never had a place, unless it is there already. */
    private fun putBackTab(document: ListedDocument) {
        val place = tabPlaces.remove(document)
        if (document in tabs) return
        tabs.add(place?.coerceIn(0, tabs.size) ?: tabs.size, document)
        tabsChanged()
    }

    /** Puts [document], an open document closed with [close], back among the open documents and in its place among [tabs]. */
    private fun putBack(document: OpenDocument) {
        if (document !in open) open.add(document)
        putBackTab(document)
    }

    /** Puts [new] in [old]'s place among [tabs], or at the end if [old] is not among them. */
    private fun replaceTab(old: ListedDocument?, new: ListedDocument) {
        if (new in tabs) {
            old?.let(tabs::remove)
        } else {
            val index = old?.let(tabs::indexOf) ?: -1
            if (index >= 0) tabs[index] = new else tabs.add(new)
        }
        tabsChanged()
    }

    /** Checks each open document's file for changes made elsewhere, as on returning to the foreground. */
    fun checkForChanges() = open.forEach { it.checkForChanges() }

    /**
     * Resumes each open document's file in OneDrive that stopped arriving for a reason a resume may mend, as on returning to the
     * foreground and once signed in (see [OpenDocument.resumeArrival]).
     */
    fun resumeArrivals() = open.forEach { it.resumeArrival() }

    /** Writes each open document's journal to storage, as on going to the background, where the app may be killed. */
    fun flushJournals() = open.forEach { it.flushJournal() }

    /**
     * Records where the editor is in each document, in the record of the tabs and among the recent files, as when Rune leaves the
     * screen, after which Android may kill it without warning.
     */
    fun rememberPositions() {
        tabsChanged()
        val positions = HashMap<String, SavedPosition?>()
        for (document in open) if (!host.isPrivate(document.key)) positions[document.key] = SavedPosition.of(positionOf(document))
        for (document in restored) document.identity?.position?.let { positions[document.key] = it }
        recents.remember(positions)
    }

    /** Where the editor is in [document]: where its view is now, if one shows it, or where the last view to show it left it. */
    private fun positionOf(document: OpenDocument): EditorPosition = document.listener?.position() ?: document.position

    /**
     * Where the editor was in the file [key] names when Rune last left it: as its restored document's tab recorded it, if it
     * recorded one, which is more recent than the recent files, or else as the recent files do. A restored document's tab without a
     * position, as one recorded before positions were kept, leaves the recent files' in place.
     */
    private fun remembered(key: String): SavedPosition? = restoredFor(key)?.identity?.position ?: recents.files.firstOrNull { it.key == key }?.position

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

    /** What a reload does with edits that overlap the file's changes, or that cannot be put back at all. */
    private enum class Settling(val opensOverlaps: Boolean) {
        /** Reload, in the menu: stops to ask about either. */
        ASK(false),

        /** The bar's Reload, for a document that can neither put its edits back nor be saved as a new file: sets them aside. */
        SET_ASIDE(false),

        /** Resolve: leaves the conflicts open, and stops to ask about edits that cannot be put back. */
        OPEN(true),
    }

    /**
     * A reload of [document]'s file, to open at [at], a byte offset, from asking its provider for it until the new version replaces
     * the document, or the reload fails or is cancelled.
     */
    private class Reloading(val document: OpenDocument, val at: Long, val settle: Settling) {
        /** When the reload was asked for, in [SystemClock.elapsedRealtime] milliseconds. */
        val requested = SystemClock.elapsedRealtime()

        /** Asks the provider to give up, which it may ignore. */
        val signal = CancellationSignal()

        /** Whether Cancel stopped the reload. Main thread only. */
        var cancelled = false

        /** Whether the reload has begun to close the document, after which it cannot be cancelled. Main thread only. */
        var committed = false
    }

    /** A move of [document] to [to] ([move]), with the stamp of [to]'s file if it is to be recorded, and whom to tell how it ended. */
    private class Moving(
        val document: OpenDocument,
        val to: DocumentFile,
        val stamp: FileStamp?,
        val savingAs: Boolean,
        val onMoved: (OpenDocument) -> Unit,
        val onFailed: (String) -> Unit,
    ) {
        /** The record of the tabs with both keys, written as the move began, which the journal waits for before it moves. */
        var recorded: CompletableFuture<*> = CompletableFuture.completedFuture(null)
    }

    /** The journals earlier processes left, and those they kept. */
    private class Found(val journals: List<FoundJournal>, val kept: List<FoundJournal>, val recorded: RecordedTabs?)

    internal companion object {
        /**
         * What Home says when a restored document's file cannot be opened for want of access, as when the grant from another app's
         * "Open in another app" has lapsed. Its edits stay in its journal.
         */
        fun noAccessToOpenRestored(name: String): String = "No access to $name. Its edits are kept: send it to Rune again from its app, or choose it with Open."

        /** What a tab not yet opened again says when its file cannot be opened for want of access, though it has no edits to keep. */
        fun noAccessToOpenTab(name: String): String = "No access to $name: send it to Rune again from its app, or choose it with Open."

        /** What follows why a restored document's file could not be opened, since its edits stay in its journal until it is closed. */
        const val EDITS_KEPT = "Its edits are kept."

        /** What the line under the name says once a reload has set the edits aside, which Home lists as it lists a kept journal. */
        const val RELOADED_SETTING_ASIDE = "Reloaded; your edits are on Home as Edits not put back"

        /**
         * Reads, through [source], the pages the new version's first screen needs at [at], as [OpenDocument.loadFirstScreen] reads
         * them, so that the provider, or a download, has given them before the document is closed. Keeps nothing.
         */
        private fun readFirstScreen(source: ByteSource, at: Long) {
            val page = PageCache.DEFAULT_PAGE_SIZE.toLong()
            val size = source.size
            val from = (at.coerceIn(0, size) - page / 8).coerceAtLeast(0) / page * page
            val to = minOf(size, ((at.coerceIn(0, size) + page / 4 + page - 1) / page) * page)
            val buffer = ByteArray(page.toInt())
            var position = from
            while (position < to) {
                val n = source.read(position, buffer, 0, minOf(page, to - position).toInt())
                if (n <= 0) break
                position += n
            }
        }

        /**
         * [saved] in [tree], which may have changed since it was saved. Each offset is kept within the text and moved back to the
         * start of its character. A top the editor lays out from, the start of a line or a character in a line too long to be one
         * block, keeps its row and pixels, so that an unchanged file shows exactly what it showed; any other top is shown from the
         * start of its line, which the editor finds. Reads at most a few pages, on the calling thread.
         */
        internal fun restoredPosition(tree: PieceTree, saved: SavedPosition): EditorPosition {
            val length = tree.length

            // A character has at most four bytes, so its start is at most three continuation bytes back.
            fun boundary(offset: Long): Long {
                var at = offset.coerceIn(0, length)
                var back = 0
                while (back < 3 && at in 1 until length && Utf8.isContinuation(tree.byteAt(at))) {
                    at--
                    back++
                }
                return at
            }
            val start = boundary(saved.selectionStart)
            val end = boundary(saved.selectionEnd)
            val top = saved.top
            return if (top <= length && boundary(top) == top && laysOutFrom(tree, top)) {
                EditorPosition(ScrollAnchor(top, saved.row, saved.pixel), start, end)
            } else {
                EditorPosition(ScrollAnchor(0), start, end, jump = top.coerceIn(0, length))
            }
        }

        /**
         * Whether the editor lays out a block from [top], at most [PieceTree.length]: the start of a line, or any point in a line
         * longer than [Blocks.MAX_BLOCK], which it lays out in segments from wherever its top is.
         */
        private fun laysOutFrom(tree: PieceTree, top: Long): Boolean {
            val newline = '\n'.code.toByte()
            if (top == 0L || tree.byteAt(top - 1) == newline) return true
            val limit = maxOf(0, top - Blocks.MAX_BLOCK)
            val before = tree.lastIndexOf(newline, top, limit)
            if (before < 0 && limit > 0) return true
            val lineStart = before + 1
            // A line of one block has its newline, or the end of the text, within a block of its start.
            val blockEnd = lineStart + Blocks.MAX_BLOCK
            return blockEnd < tree.length && tree.indexOf(newline, top, blockEnd + 1) < 0
        }

        /**
         * The byte offset [at] names in [tree], a document's text. A line is found by counting newlines from the start, off the
         * main thread, keeping none of the pages read, until the line is found or [cancelled].
         */
        private fun resolve(tree: PieceTree, at: OpenAt, cancelled: () -> Boolean): Long = when (at) {
            OpenAt.Start, OpenAt.Remembered, is OpenAt.Position -> 0L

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
