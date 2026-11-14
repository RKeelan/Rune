package com.rkeelan.rune.core

import java.io.IOException
import java.nio.file.Path

/**
 * An editable document: the current [PieceTree] version and the undo and redo stacks of earlier and later versions. Undo and redo
 * step between whole versions, which share structure, so neither needs inverse edits. Not thread-safe: edit from one thread.
 *
 * With a [journal], every edit, undo, redo, and save is recorded so that [Journal.recover] can rebuild the document, and the
 * document can be saved (see [Save]). [clock] gives the time in milliseconds for grouping edits into undo steps.
 */
class Document(val buffers: Buffers, private val clock: () -> Long = ::monotonicMillis, journal: Journal? = null) {
    /** A version and the cursor to restore with it. */
    class State(val tree: PieceTree, val cursor: Long) {
        // Identifies the version's content, for telling whether the document differs from the version last saved.
        internal var version = 0L

        // The change from this version to the one beside it: on the undo stack, the version after it; on the redo stack, the
        // version before it. Null if not known, for a state made by a caller.
        internal var change: Change? = null

        // The overlaps the version has still to settle, and its marks.
        internal var overlaps: Overlaps = Overlaps.NONE
    }

    /**
     * A change to the document's bytes: [removed] bytes at [offset] of the version before replaced by [inserted] bytes. An undo
     * step that grouped several edits reports one change covering them all. [SAME] is a new version with the same bytes, such as
     * a save makes, and null in [lastChange] means the change is not known.
     */
    class Change(val offset: Long, val removed: Long, val inserted: Long) {
        val inverse: Change get() = Change(offset, inserted, removed)

        /** This change followed by [next], as one change covering both. */
        fun then(next: Change): Change {
            // Both ranges, in the coordinates of the version between them.
            val start = minOf(offset, next.offset)
            val end = maxOf(offset + inserted, next.offset + next.removed)
            return Change(start, end - inserted + removed - start, end - next.removed + next.inserted - start)
        }

        override fun equals(other: Any?) = other is Change && offset == other.offset && removed == other.removed && inserted == other.inserted

        override fun hashCode() = (offset * 31 + removed).hashCode() * 31 + inserted.hashCode()

        override fun toString() = "Change(at $offset, -$removed, +$inserted)"

        companion object {
            val SAME = Change(0, 0, 0)
        }
    }

    /**
     * The change the last [replace], [undo], [redo], save, or [onLineIndexReady] made to [tree], for views and the highlighter to
     * invalidate exactly what changed. Null before any change.
     */
    var lastChange: Change? = null
        private set

    var journal: Journal? = journal
        private set

    var tree: PieceTree = PieceTree(buffers)
        private set

    /**
     * The overlaps the current version has still to settle, which a merge that put the user's edits back on a new version of the
     * file opened ([replaceAll]), and its marks. Each version has its own, which edits move with the text, and Undo and Redo bring
     * back. A version with overlaps open cannot be saved ([beginSave]).
     */
    var overlaps: Overlaps = Overlaps.NONE
        private set

    /** Whether the current version has overlaps still to settle. */
    val hasOpenOverlaps: Boolean get() = overlaps.open.isNotEmpty()

    // While replaying, the overlaps a record opened, which the version takes once the edits the record names have been replayed.
    private var pendingOverlaps: Overlaps? = null
    private var pendingEdits = 0

    /** Incremented by every change to [tree], so that views can tell when to redraw. */
    var revision = 0L
        private set

    private val undoStack = ArrayList<State>()
    private val redoStack = ArrayList<State>()

    private var version = 0L
    private var nextVersion = 1L
    private var savedVersion = 0L

    // The version each save began from, by save id.
    private val saveVersions = HashMap<Long, Long>()

    /**
     * The original that holds the bytes the file holds, as far as the document knows: the file as opened, or the original the last
     * save marked saved made, or null once the file holds none of the document's versions, as a file made in place of one deleted
     * does. A save that is never marked saved, because its write failed, leaves it as it was, though its own file is the newest
     * original. Putting the edits back on a new version of the file starts from it ([mergeBase]).
     */
    var fileOriginal: OriginalBuffer? = buffers.original
        private set

    // The saves made since [fileOriginal], oldest first: each one's id, the original it made, and the version it saved.
    private class Installed(val id: Long, val original: OriginalBuffer, val version: PieceTree)

    private val sinceFileOriginal = ArrayList<Installed>()

    private var save: Save? = null

    // While replaying, edits are not recorded again.
    private var replaying = false

    // The undo step being extended: its kind, where the next edit must be to extend it, and whether it holds a word and then
    // whitespace after it.
    private var group = NONE
    private var groupPoint = -1L
    private var groupHasWord = false
    private var groupSpaceAfterWord = false
    private var lastEditTime = 0L

    init {
        journal?.add = buffers.add
    }

    val length: Long get() = tree.length
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    /** Whether the current version differs from the one last saved, or opened if it has not been saved. */
    val isModified: Boolean get() = version != savedVersion

    /**
     * Whether the document's edits were put back on a file that had changed since they were made, so that they may not be where
     * they were meant to be (see [Journal.recover]), and have not been checked since with [markReviewed] or saved.
     */
    var suspect = false
        internal set

    /** Records that the edits put back on a changed file have been checked, so that the document is no longer [suspect]. */
    fun markReviewed() {
        if (!suspect) return
        suspect = false
        journal?.recordReviewed()
    }

    /**
     * Replaces [length] bytes at [offset] with [bytes]. Typing is undone a word at a time: an edit extends the current undo step
     * when it comes less than [PAUSE_MILLIS] after the previous one and
     *
     * - inserts where the previous insertion or deletion left the cursor, unless the step already holds a word followed by
     *   whitespace and the insertion starts another word, or
     * - deletes up to [WORD_LIMIT] bytes next to the previous deletion, before or after it, under the same rule for words in the
     *   order the bytes are deleted.
     *
     * So "hello world" typed without pausing is two steps, "hello " and "world", and so is backspacing over it. Anything else
     * starts a new step: a pause, an insertion elsewhere, a deletion after an insertion, a replacement, a long deletion, or an
     * undo or redo. An insertion after a deletion at the same place extends it, so that an autocorrection, which deletes a word
     * and inserts its correction, is one step. Moving the cursor ends the step too; see [endUndoGroup].
     */
    fun replace(offset: Long, length: Long, bytes: ByteArray, cursorBefore: Long, now: Long = clock()): Change {
        require(offset >= 0 && length >= 0 && offset + length <= tree.length) { "Replace of $length at $offset in ${tree.length}" }
        val newStep = startsStep(offset, length, bytes, now)
        lastEditTime = now
        val addStart = buffers.add.size
        val change = Change(offset, length, bytes.size.toLong())
        push(newStep, cursorBefore, change)
        tree = tree.replace(offset, length, bytes)
        if (!replaying) journal?.recordEdit(offset, length, addStart, bytes.size.toLong(), cursorBefore, newStep)
        return change
    }

    /**
     * Makes [replacements], which are in order and do not overlap, each in the offsets of the current version, as one undo step, as
     * putting edits back on a new version of the file does (see [Merge]). They are made from the last to the first, so that each
     * one's offset still holds when it is made, and the journal records them as edits, so that replaying it rebuilds the step.
     *
     * [opened] are the overlaps the merge left, and [fromTheirs] the lines it brought in from the new version, both in the offsets of
     * the version the replacements make, which takes them as its [overlaps]. The other side's lines of each overlap are kept in the
     * add buffer. The journal records them before the edits, so that replaying a log cut short within the step drops the whole of
     * it, rather than leaving the user's lines with nothing to say they overlap.
     */
    fun replaceAll(replacements: List<Replacement>, cursorBefore: Long, opened: List<MergedOverlap> = emptyList(), fromTheirs: List<Span> = emptyList()) {
        var previous = Long.MAX_VALUE
        for (replacement in replacements.asReversed()) {
            require(replacement.offset + replacement.length <= previous) { "Replacements overlap at ${replacement.offset}" }
            previous = replacement.offset
        }
        val table =
            if (opened.isEmpty() && fromTheirs.isEmpty()) {
                null
            } else {
                Overlaps(
                    opened.mapIndexed { i, it -> Overlap(i + 1, it.start, it.end, buffers.add.append(it.theirs), it.theirs.size.toLong()) },
                    fromTheirs.map { Mark(Mark.Kind.MERGED, it.start, it.end) },
                )
            }
        if (table != null && !replaying) journal?.recordOverlaps(replacements.size, table)
        var first = true
        for (replacement in replacements.asReversed()) {
            val offset = replacement.offset
            val length = replacement.length
            val bytes = replacement.bytes
            require(offset >= 0 && length >= 0 && offset + length <= tree.length) { "Replace of $length at $offset in ${tree.length}" }
            val addStart = buffers.add.size
            val change = Change(offset, length, bytes.size.toLong())
            push(first, cursorBefore, change)
            tree = tree.replace(offset, length, bytes)
            if (!replaying) journal?.recordEdit(offset, length, addStart, bytes.size.toLong(), cursorBefore, first)
            first = false
        }
        group = NONE
        if (!first) lastChange = undoStack.last().change
        if (table != null) overlaps = table
    }

    /**
     * Settles the open overlap numbered [number] by [choice], as an undo step of its own: Yours keeps the text as it is, Theirs
     * replaces the user's lines with the other side's, and Both puts the other side's after them. The overlap becomes a
     * [Mark.Kind.RESOLVED] mark over the lines it settled on.
     */
    fun settle(number: Int, choice: Choice, cursorBefore: Long) {
        val overlap = overlaps.open.firstOrNull { it.number == number } ?: return
        settle(listOf(overlap), number, choice, cursorBefore)
        if (!replaying) journal?.recordSettle(number, choice, cursorBefore)
    }

    /**
     * Settles every open overlap by [choice], Yours or Theirs, as one undo step, as Keep mine and Keep theirs do, so that one Undo
     * returns to settling them one at a time.
     */
    fun settleAll(choice: Choice, cursorBefore: Long) {
        require(choice != Choice.BOTH) { "Every overlap is settled one way" }
        if (!hasOpenOverlaps) return
        settle(overlaps.open, Overlaps.ALL, choice, cursorBefore)
        if (!replaying) journal?.recordSettle(Overlaps.ALL, choice, cursorBefore)
    }

    /** The other side's lines of [overlap], from the add buffer. */
    fun theirs(overlap: Overlap): ByteArray = ByteArray(Math.toIntExact(overlap.theirsLength)).also {
        buffers.add.read(overlap.theirsStart, it, 0, it.size)
    }

    private fun settle(settling: List<Overlap>, number: Int, choice: Choice, cursorBefore: Long) {
        if (choice == Choice.YOURS) {
            push(true, cursorBefore, Change.SAME)
        } else {
            // From the last to the first, so that each one's offsets still hold when it is settled.
            var first = true
            for (overlap in settling.asReversed()) {
                val length = overlap.end - overlap.start
                val addStart: Long
                val addLength: Long
                if (choice == Choice.THEIRS) {
                    addStart = overlap.theirsStart
                    addLength = overlap.theirsLength
                } else {
                    val yours = tree.bytes(overlap.start, Math.toIntExact(length))
                    // The other side's lines start a line of their own.
                    val joins = yours.isNotEmpty() && yours.last() != NEWLINE && overlap.theirsLength > 0
                    val both = yours + (if (joins) byteArrayOf(NEWLINE) else ByteArray(0)) + theirs(overlap)
                    addStart = buffers.add.append(both)
                    addLength = both.size.toLong()
                }
                push(first, cursorBefore, Change(overlap.start, length, addLength))
                tree = tree.replaceAdded(overlap.start, length, addStart, addLength)
                if (!replaying) journal?.recordEdit(overlap.start, length, addStart, addLength, cursorBefore, first)
                first = false
            }
            if (!first) lastChange = undoStack.last().change
        }
        // Each overlap's range has moved onto the lines it settled on.
        overlaps = overlaps.resolved(number)
        group = NONE
    }

    /** Ends the current undo step, so that the next edit starts another. Call it when the cursor moves other than by editing. */
    fun endUndoGroup() {
        group = NONE
    }

    private fun startsStep(offset: Long, length: Long, bytes: ByteArray, now: Long): Boolean {
        val inTime = group != NONE && now - lastEditTime < PAUSE_MILLIS
        if (length == 0L && bytes.isNotEmpty()) {
            val extends = inTime && offset == groupPoint && !(groupSpaceAfterWord && !isSpace(bytes[0]))
            if (!extends) resetWord()
            group = INSERT
            groupPoint = offset + bytes.size
            for (b in bytes) feed(b)
            return !extends
        }
        if (bytes.isEmpty() && length in 1..WORD_LIMIT) {
            val deleted = tree.bytes(offset, length.toInt())
            val forward = inTime && group == DELETE && offset == groupPoint
            // Bytes in the order they are deleted: backspace deletes the last first.
            val ordered = if (forward) deleted else deleted.reversedArray()
            val adjacent = forward || offset + length == groupPoint
            val extends = inTime && group == DELETE && adjacent && !(groupSpaceAfterWord && !isSpace(ordered[0]))
            if (!extends) resetWord()
            group = DELETE
            groupPoint = offset
            for (b in ordered) feed(b)
            return !extends
        }
        resetWord()
        group = if (bytes.isEmpty()) NONE else INSERT
        groupPoint = offset + bytes.size
        for (b in bytes) feed(b)
        return true
    }

    private fun resetWord() {
        groupHasWord = false
        groupSpaceAfterWord = false
    }

    private fun feed(b: Byte) {
        if (isSpace(b)) {
            if (groupHasWord) groupSpaceAfterWord = true
        } else {
            groupHasWord = true
            groupSpaceAfterWord = false
        }
    }

    private fun push(newStep: Boolean, cursorBefore: Long, change: Change) {
        if (newStep) {
            undoStack.add(
                State(tree, cursorBefore).also {
                    it.version = version
                    it.change = change
                    it.overlaps = overlaps
                },
            )
        } else {
            // The edit extends the step, so the step's change grows to cover it.
            undoStack.lastOrNull()?.let { it.change = it.change?.then(change) }
        }
        overlaps = overlaps.mapped(change)
        lastChange = change
        redoStack.clear()
        version = nextVersion++
        revision++
    }

    /** Returns to the previous version and returns the cursor to restore, or null if there is nothing to undo. */
    fun undo(cursorNow: Long): Long? = step(undoStack, redoStack, cursorNow)?.also { if (!replaying) journal?.recordUndo(cursorNow) }

    fun redo(cursorNow: Long): Long? = step(redoStack, undoStack, cursorNow)?.also { if (!replaying) journal?.recordRedo(cursorNow) }

    private fun step(from: ArrayList<State>, to: ArrayList<State>, cursorNow: Long): Long? {
        val state = from.removeLastOrNull() ?: return null
        // The state's change leads from its version to this one, so stepping back to it is the inverse, and the state pushed in
        // this one's place leads back by that.
        val change = state.change?.inverse
        to.add(
            State(tree, cursorNow).also {
                it.version = version
                it.change = change
                it.overlaps = overlaps
            },
        )
        lastChange = change
        overlaps = state.overlaps
        // Versions made before the line index was built lack line counts; filling them in is cheap once it exists.
        tree = state.tree.withLineCounts()
        version = state.version
        revision++
        group = NONE
        return state.cursor
    }

    /**
     * Fills in line counts that the line indexes have published since, and those that waited for a page the cache did not hold;
     * call it as the indexes progress, when they finish, and as pages arrive.
     */
    fun onLineIndexReady() {
        val filled = tree.withLineCounts()
        if (filled !== tree) {
            tree = filled
            lastChange = Change.SAME
            revision++
        }
    }

    /** Begins saving the current version. Needs a journal, whose directory holds the files saving writes. See [Save]. */
    fun beginSave(): Save {
        val journal = checkNotNull(journal) { "Saving needs a journal" }
        check(save == null) { "A save is already in progress" }
        check(!hasOpenOverlaps) { "A version with overlaps still to settle cannot be saved" }
        val id = journal.nextSaveId++
        saveVersions[id] = version
        journal.recordSaveBegin(id)
        return Save(id, SavePlan(tree, journal.archiveEnd), journal).also { save = it }
    }

    /**
     * Makes the file [save] wrote the document's original, once [Save.write] has returned true. Older versions keep reading the
     * previous original's bytes from that file and the archive. Flush the journal before copying the file to the destination.
     */
    fun finishSave(save: Save) {
        check(save === this.save && save.isWritten) { "The save is not written, or not this document's" }
        val plan = save.plan
        installSave(save.id, plan.version, plan, save.file, save.index)
        journal!!.recordSaveEnd(save.id, plan.version.length, plan.archiveStart, plan.archived)
        save.isFinished = true
        this.save = null
    }

    /**
     * Abandons [save], whose [Save.write] failed or was cancelled, or is still running and is to stop. It waits for nothing, so the
     * editing thread can call it while the write is stuck on a provider or is appending to the archive. From now on the write
     * appends nothing to the archive, and the next save drops what it did append. Call [Save.discard] off the editing thread to
     * delete the file it wrote.
     */
    fun cancelSave(save: Save) {
        check(save === this.save) { "The save is not this document's" }
        save.stop()
        this.save = null
    }

    /**
     * Records that the app has copied [save]'s file to the destination, whose identity is now [identity]. The version [save]
     * saved becomes the one [isModified] compares with, and the document is no longer [suspect].
     */
    fun markSaved(save: Save, identity: OriginalIdentity) {
        check(save.isFinished) { "The save is not finished" }
        savedVersion = saveVersions.getValue(save.id)
        suspect = false
        dropMarks()
        fileHolds(save.id)
        journal!!.recordSaved(save.id, identity)
    }

    // The file holds the version the save numbered [id] saved, whose original is now the one the file's bytes are in. A save not
    // known leaves no original known to hold the file, so that nothing merges from the wrong one.
    private fun fileHolds(id: Long) {
        val at = sinceFileOriginal.indexOfFirst { it.id == id }
        fileOriginal = sinceFileOriginal.getOrNull(at)?.original
        sinceFileOriginal.subList(0, at + 1).clear()
    }

    /**
     * Records that the file holds the version the save numbered [id] saved, as a new version of the file found byte for byte the
     * same as it shows ([MergeOutcome.Merged.heldSave]), though the save was never marked saved, so that later merges start from
     * that save's original. A save not made since [fileOriginal] changes nothing.
     */
    fun fileHoldsSave(id: Long) {
        if (sinceFileOriginal.any { it.id == id }) fileHolds(id)
    }

    /**
     * Where putting the edits back on a new version of the file starts: [fileOriginal], and the current version as read through it,
     * whose edits from it ([PieceTree.editsFrom]) are every change since the file held it, those that saves never marked saved
     * moved into their own originals included. Each of those saves is offered too, in case the new version is the one it wrote.
     * Null when the file holds none of the document's versions.
     */
    fun mergeBase(): MergeBase? {
        val original = fileOriginal ?: return null
        val since = sinceFileOriginal.map { it.original to it.version }
        val saves = sinceFileOriginal.indices.reversed().map { i ->
            val save = sinceFileOriginal[i]
            SaveBase(save.id, save.original, tree.beforeSaves(since.subList(i + 1, since.size)))
        }
        return MergeBase(original, tree.beforeSaves(since), saves)
    }

    /** Drops the marks of every version, as a save does, once what they showed is in the file. */
    private fun dropMarks() {
        overlaps = overlaps.withoutMarks()
        for (state in undoStack) state.overlaps = state.overlaps.withoutMarks()
        for (state in redoStack) state.overlaps = state.overlaps.withoutMarks()
    }

    /**
     * Records that the destination holds no version, as when the app's copy of a save to it stopped part way, so that every
     * version, the one last saved included, is modified until a save is marked saved.
     */
    fun markUnsaved() {
        savedVersion = NO_VERSION
        journal?.recordUnsaved()
    }

    /**
     * Makes [file], a whole copy of the file the document was opened from, its original from now on, so that neither the document
     * nor the journal's replay reads that file again. The bytes are the same, so pages already read stay valid, and so does every
     * edit recorded so far: replaying the journal reads the copy in place of the file from the start. The copy is deleted with the
     * journal, or once the journal records the first save, which makes the file it wrote the original.
     *
     * Call it on the editing thread, before the first save and with none in progress, once [file], named by
     * [Journal.newCopyFile], is complete and forced to storage, and the app has found the file unchanged since it was opened.
     * Throws [IOException] if [file] cannot be opened or is not the original's size, leaving the document as it was.
     */
    fun adoptCopy(file: Path) {
        val journal = checkNotNull(journal) { "Adopting a copy needs a journal" }
        val original = checkNotNull(buffers.original) { "The document has no original to copy" }
        check(save == null && buffers.originals.size == 1 && original.file == null) { "Only the file the document was opened from is copied" }
        val source = journal.openSaved(file)
        if (source.size != original.size) {
            source.close()
            throw IOException("The copy $file is ${source.size} bytes, not ${original.size}")
        }
        // The copy holds the file's bytes, so the cache's pages, and reads of the file in flight, stay good.
        original.cache.replaceSource(source)
        original.file = file
        journal.recordCopy(file, journal.identity)
    }

    /**
     * Swaps in the original that a save wrote to [file], shared by finishing a save and replaying one. Replaying a save that a
     * later one followed passes no file, since the later save deleted it, and nothing reads it before replaying that save moves
     * its bytes.
     */
    internal fun installSave(id: Long, base: PieceTree, plan: SavePlan, file: Path?, index: LineIndex?) {
        val journal = journal!!
        val source = if (file != null) journal.openSaved(file) else UnavailableSource(base.length)
        val saved = OriginalBuffer(PageCache(source, journal.pages))
        saved.index = index
        saved.file = file
        val old = plan.original
        if (old != null) {
            val segments = plan.runs.map { VirtualByteSource.Segment(it[0], it[1], if (it[3] == 1L) journal.archiveBuffer else saved, it[2]) }
            // Every byte of the old original is in the new one, where the save wrote it, or in the archive, so the old cache's
            // pages, and reads of the old source in flight, stay good.
            old.cache.replaceSource(VirtualByteSource(old.size, segments))
            // The old original's file is still needed until the journal records this save.
            old.file?.let(journal::deleteAfterFlush)
            old.file = null
        }
        buffers.addOriginal(saved)
        sinceFileOriginal += Installed(id, saved, base)
        tree = tree.rebasedOnto(base, saved)
        lastChange = Change.SAME
        revision++
        group = NONE
    }

    /** Closes the document's files and deletes its journal, original copies, and archive. Its unsaved edits are lost. */
    fun close() {
        buffers.originals.forEach { runCatching { it.cache.source.close() } }
        journal?.delete()
        journal = null
    }

    /** Closes the document's files and leaves its journal as it was last flushed, for a later [Journal.recover]. */
    fun abandon() {
        buffers.originals.forEach { runCatching { it.cache.source.close() } }
        journal?.abandon()
        journal = null
    }

    internal fun attachForReplay(journal: Journal) {
        this.journal = journal
        replaying = true
    }

    internal fun finishReplay() {
        replaying = false
        group = NONE
    }

    internal fun replay(offset: Long, length: Long, addStart: Long, addLength: Long, cursorBefore: Long, newStep: Boolean) {
        push(newStep, cursorBefore, Change(offset, length, addLength))
        tree = tree.replaceAdded(offset, length, addStart, addLength)
        val pending = pendingOverlaps
        if (pending != null && --pendingEdits == 0) {
            overlaps = pending
            pendingOverlaps = null
        }
    }

    /** Replays the overlaps a merge opened, which the version takes once the [edits] recorded after them have been replayed. */
    internal fun replayOverlaps(edits: Int, table: Overlaps) {
        if (edits == 0) {
            overlaps = table
        } else {
            pendingOverlaps = table
            pendingEdits = edits
        }
    }

    /** Replays the settling of the overlap numbered [number], or of every one, whose edits, if it made any, were replayed before. */
    internal fun replaySettle(number: Int, choice: Choice, cursorBefore: Long) {
        if (choice == Choice.YOURS) push(true, cursorBefore, Change.SAME)
        overlaps = overlaps.resolved(number)
        group = NONE
    }

    internal fun replaySaveBegin(id: Long) {
        saveVersions[id] = version
    }

    internal fun replaySaved(id: Long) {
        savedVersion = saveVersions[id] ?: throw JournalException("Save $id was marked saved without beginning")
        suspect = false
        dropMarks()
        fileHolds(id)
    }

    internal fun replayUnsaved() {
        savedVersion = NO_VERSION
    }

    /** Replays a move to a new file, which holds none of the document's versions. */
    internal fun replayRestamped() {
        savedVersion = NO_VERSION
        fileOriginal = null
        sinceFileOriginal.clear()
    }

    companion object {
        // A version no state has, which [savedVersion] holds once the destination holds none.
        private const val NO_VERSION = -1L

        /** A pause in typing at least this long ends an undo step. */
        const val PAUSE_MILLIS = 1000L

        /** Deletions longer than this are undo steps of their own. */
        const val WORD_LIMIT = 64L

        private const val NEWLINE = '\n'.code.toByte()

        private const val NONE = 0
        private const val INSERT = 1
        private const val DELETE = 2

        private fun isSpace(b: Byte) = b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\n'.code.toByte() || b == '\r'.code.toByte()
    }
}
