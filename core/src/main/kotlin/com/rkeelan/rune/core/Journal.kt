package com.rkeelan.rune.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * A file's size and last-modified time, and its content tag if it has one, which tell whether it has changed since it was opened.
 * A content tag, such as a OneDrive file's `cTag`, changes with the file's content but not with a rename. Any of them is null if
 * unknown.
 */
data class FileStamp(val size: Long?, val lastModified: Long?, val tag: String? = null) {
    /**
     * Whether [other] differs in anything both stamps know: the size, and then the content tags where both have one, or else the
     * last-modified times.
     */
    fun differsFrom(other: FileStamp): Boolean {
        if (size != null && other.size != null && size != other.size) return true
        if (tag != null && other.tag != null) return tag != other.tag
        return lastModified != null && other.lastModified != null && lastModified != other.lastModified
    }
}

/**
 * What identifies the version of a file that a document was read from: its URI, and its size, last-modified time, and content tag
 * when it was opened or last saved (see [FileStamp]). The time and the tag are null if unknown. The app compares the recorded
 * identity with the file's current one before saving and on returning to the foreground; a difference means another app or device
 * changed the file.
 */
data class OriginalIdentity(val uri: String, val size: Long, val lastModified: Long?, val tag: String? = null) {
    /** The file's stamp as this identity records it. */
    val stamp: FileStamp get() = FileStamp(size, lastModified, tag)

    /** Whether [current], read from the file now, shows the file changed since this identity was recorded (see [FileStamp.differsFrom]). */
    fun differsFrom(current: OriginalIdentity): Boolean = stamp.differsFrom(current.stamp)
}

/** A journal that cannot be replayed: its log is not a journal, or names a file that is missing or the wrong size. */
open class JournalException(message: String) : IOException(message)

/** A journal whose edits do not fit the file they are replayed onto, as when another device has made the file shorter. */
class EditsDoNotFitException(message: String) : JournalException(message)

/** What a journal's log says of its document (see [Journal.status]): whether it has unsaved edits, is suspect, or has overlaps to settle. */
class JournalStatus(val modified: Boolean, val suspect: Boolean, val overlaps: Boolean = false)

/**
 * A document's unsaved work, kept in a directory of its own in the app's private storage so that it survives the app being
 * killed. The directory holds:
 *
 * - `log`: the edits, undos, redos, and saves, in order, as an append-only sequence of records (see [Record]).
 * - `add`: the add buffer's bytes, appended to as it grows. Edits in the log name ranges of it.
 * - `archive`: the bytes that saves removed from earlier originals, which older versions still read.
 * - `original-<n>`: the file that save n wrote, which is the document's newest original.
 * - `original-copy-<n>`: a copy of the file the document was opened from, which is its original until its first save (see
 *   [Document.adoptCopy]).
 *
 * Recording an edit only appends to memory. [flush] writes what has been recorded and forces it to storage; the app calls
 * [flushInBackground] after a pause in typing and when it goes to the background, so the app being killed loses at most the
 * edits since. Each record carries a checksum, and the add buffer is forced before the records that refer to it, so a crash part
 * way through a flush loses at most the records it was writing.
 */
class Journal private constructor(
    val directory: Path,
    identity: OriginalIdentity,
    /** The pool that keeps the pages of the document's originals, those that saving writes among them. */
    val pages: PagePool,
    /** Opens each file that saving writes, to read as the document's newest original. */
    internal val openSaved: (Path) -> ByteSource,
    private val log: FileChannel,
    private var logSize: Long,
    private val addFile: FileChannel,
    private var addWritten: Long,
    internal val archive: AppendFile,
    internal var nextSaveId: Long,
) : Closeable {
    /** The identity of the file the document reads, as of opening or the last save. */
    @Volatile
    var identity: OriginalIdentity = identity
        private set

    internal val archiveBuffer = ArchiveBuffer(archive)

    /**
     * Where the archive ends as the saves recorded wrote it, which the next save appends from. Bytes beyond it were appended by a
     * save that was cancelled, which the next save's write removes. Read and written on the editing thread.
     */
    internal var archiveEnd = archive.size

    // Records not yet written, guarded by this.
    private var pending = ByteArrayOutputStream()

    // Files to delete once the records that stop them being needed are on storage, guarded by this.
    private val deleteAfterFlush = ArrayList<Path>()

    private val flushLock = Any()

    @Volatile
    internal var add: AddBuffer? = null

    @Volatile
    private var closed = false

    private val executor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { Thread(it, "journal").apply { isDaemon = true } }
    }

    internal fun recordEdit(offset: Long, deleted: Long, addStart: Long, addLength: Long, cursorBefore: Long, newStep: Boolean) = record(EDIT) {
        writeLong(offset)
        writeLong(deleted)
        writeLong(addStart)
        writeLong(addLength)
        writeLong(cursorBefore)
        writeBoolean(newStep)
    }

    internal fun recordUndo(cursor: Long) = record(UNDO) { writeLong(cursor) }

    internal fun recordRedo(cursor: Long) = record(REDO) { writeLong(cursor) }

    internal fun recordSaveBegin(id: Long) = record(SAVE_BEGIN) { writeLong(id) }

    internal fun recordSaveEnd(id: Long, length: Long, archiveStart: Long, archiveLength: Long) {
        archiveEnd = archiveStart + archiveLength
        record(SAVE_END) {
            writeLong(id)
            writeLong(length)
            writeLong(archiveStart)
            writeLong(archiveLength)
        }
    }

    internal fun recordSaved(id: Long, identity: OriginalIdentity) {
        this.identity = identity
        record(SAVED) {
            writeLong(id)
            writeIdentity(identity)
        }
    }

    internal fun recordUnsaved() = record(UNSAVED) {}

    internal fun recordOnto(identity: OriginalIdentity) {
        this.identity = identity
        record(ONTO) { writeIdentity(identity) }
    }

    internal fun recordReviewed() = record(REVIEWED) {}

    /** Records the overlaps a merge opened, which the version takes once the [edits] recorded next are made. */
    internal fun recordOverlaps(edits: Int, table: Overlaps) = record(OVERLAPS) {
        writeInt(edits)
        writeInt(table.open.size)
        for (o in table.open) {
            writeInt(o.number)
            writeLong(o.start)
            writeLong(o.end)
            writeLong(o.theirsStart)
            writeLong(o.theirsLength)
        }
        writeInt(table.marks.size)
        for (m in table.marks) {
            writeByte(m.kind.ordinal)
            writeLong(m.start)
            writeLong(m.end)
        }
    }

    /** Records the settling of the overlap numbered [number], or of every one ([Overlaps.ALL]), after the edits it made. */
    internal fun recordSettle(number: Int, choice: Choice, cursorBefore: Long) = record(SETTLE) {
        writeInt(number)
        writeByte(choice.ordinal)
        writeLong(cursorBefore)
    }

    internal fun recordCopy(file: Path, identity: OriginalIdentity) = record(COPY) {
        writeUTF(file.fileName.toString())
        writeIdentity(identity)
    }

    /**
     * A file in the journal's directory, named as no other has been in this process, for a copy of the file the document was
     * opened from, which [Document.adoptCopy] makes its original. Each copy has a name of its own, so that a copy abandoned part
     * way, whose thread may still be waiting on a provider, can delete what it wrote without touching another's.
     */
    fun newCopyFile(): Path = directory.resolve("${COPY_PREFIX}${copies.incrementAndGet()}")

    internal fun deleteAfterFlush(file: Path) = synchronized(this) { deleteAfterFlush.add(file) }

    private fun record(type: Int, payload: DataOutputStream.() -> Unit) {
        val bytes = encodeRecord(type, payload)
        synchronized(this) { pending.write(bytes) }
    }

    /**
     * Writes what has been recorded and forces it to storage. Blocks on I/O, so call it from a background thread, or use
     * [flushInBackground]. A failed flush keeps the records it could not write, to try again.
     */
    fun flush() {
        synchronized(flushLock) {
            if (closed) return
            val records: ByteArray
            val deletions: List<Path>
            synchronized(this) {
                records = pending.toByteArray()
                pending = ByteArrayOutputStream()
                deletions = deleteAfterFlush.toList()
                deleteAfterFlush.clear()
            }
            try {
                // Every add-buffer range the records name was appended before they were recorded, so this covers them all.
                val add = add
                val addSize = add?.size ?: 0
                if (add != null && addSize > addWritten) {
                    val chunk = ByteArray(64 * 1024)
                    var position = addWritten
                    while (position < addSize) {
                        val n = minOf(chunk.size.toLong(), addSize - position).toInt()
                        add.read(position, chunk, 0, n)
                        writeFully(addFile, chunk, n, position)
                        position += n
                    }
                    addFile.force(false)
                    addWritten = addSize
                }
                if (records.isNotEmpty()) {
                    writeFully(log, records, records.size, logSize)
                    log.force(false)
                    logSize += records.size
                }
            } catch (e: IOException) {
                synchronized(this) {
                    val rest = pending.toByteArray()
                    pending = ByteArrayOutputStream().apply {
                        write(records)
                        write(rest)
                    }
                    deleteAfterFlush.addAll(0, deletions)
                }
                throw e
            }
            // The records are on storage, so the flush has succeeded whatever becomes of these. One that cannot be deleted now is
            // left for the next flush.
            val left = deletions.filter { file ->
                try {
                    Files.deleteIfExists(file)
                    false
                } catch (_: IOException) {
                    true
                }
            }
            if (left.isNotEmpty()) synchronized(this) { deleteAfterFlush.addAll(0, left) }
        }
    }

    /** Flushes on the journal's own background thread, passing a failure to [onFailed] as well as to the future. */
    fun flushInBackground(onFailed: (IOException) -> Unit = {}): Future<*> = executor.submit {
        try {
            flush()
        } catch (e: IOException) {
            onFailed(e)
            throw e
        }
    }

    /** Flushes and releases the journal's files, leaving them for a later [recover]. */
    override fun close() {
        flush()
        release()
    }

    /**
     * Releases the journal's files without writing what has been recorded since the last [flush], leaving the journal as that
     * flush left it, for a later [recover]. A journal never flushed leaves nothing to recover.
     */
    fun abandon() = release()

    /**
     * Releases the journal's files and deletes them and its directory, discarding the document's unsaved work and history. The log
     * goes first, as in [discard], so that a process killed part way leaves nothing to replay. A file it cannot delete leaves the
     * directory, and is the failure it throws, but does not keep the others from being deleted. On Windows, where the tests run, a
     * file deleted while something still has it open, as a download whose last read has yet to return, stays listed until it is
     * closed, and refuses to be deleted again.
     */
    fun delete() {
        release()
        var failure: IOException? = null
        val files = Files.list(directory).use { files -> files.toList() }
        for (file in files.sortedByDescending { it.fileName.toString() == LOG }) {
            try {
                Files.deleteIfExists(file)
            } catch (e: IOException) {
                failure?.addSuppressed(e) ?: run { failure = e }
            }
        }
        failure?.let { throw it }
        Files.deleteIfExists(directory)
    }

    private fun release() {
        synchronized(flushLock) {
            if (closed) return
            closed = true
            log.close()
            addFile.close()
            archive.close()
        }
        executor.shutdown()
    }

    internal fun originalFile(id: Long): Path = directory.resolve("$ORIGINAL_PREFIX$id")

    /**
     * The space free for the journal's directory, which saving and copying the file check before they write. Asked through
     * [java.io.File], since Android refuses [Files.getFileStore]; space the system could free by clearing caches is not counted.
     */
    val usableSpace: Long get() = directory.toFile().usableSpace

    /** A record read back from the log. */
    private class Record(val type: Int, val data: DataInputStream)

    /** The overlaps an OVERLAPS record opened, and the number of edits recorded after it that make the version that takes them. */
    private class Opened(val edits: Int, val table: Overlaps)

    companion object {
        private const val MAGIC = 0x52756e654a6e6c31L // "RuneJnl1"
        private const val MAX_RECORD = 1 shl 20
        private const val LOG = "log"

        /** The log that [move] writes beside a journal's log, whose head names the key the journal moves to. */
        const val MOVED_LOG = "log.moving"
        private const val ADD = "add"
        private const val ARCHIVE = "archive"
        internal const val ORIGINAL_PREFIX = "original-"
        private const val COPY_PREFIX = "${ORIGINAL_PREFIX}copy-"

        // Numbers the copies made in this process, for [newCopyFile].
        private val copies = AtomicLong()

        private const val IDENTITY = 1
        private const val EDIT = 2
        private const val UNDO = 3
        private const val REDO = 4
        private const val SAVE_BEGIN = 5
        private const val SAVE_END = 6
        private const val SAVED = 7

        // The destination holds no version, after a copy to it stopped part way.
        private const val UNSAVED = 8

        // A copy of the original, wherever it falls in the log, holds the original's bytes from the start.
        private const val COPY = 9

        // The journal was replayed onto the file as it was then, with this identity, after another device changed it.
        private const val ONTO = 10

        // The edits put back on a changed file have been checked.
        private const val REVIEWED = 11

        // The file the document is saved to has this identity, and holds none of its versions, as a file made in place of one
        // deleted has once a move ([move]) has brought the journal to its key.
        private const val RESTAMPED = 12

        // A merge opened overlaps, which the version takes once the edits that follow, as many as the record says, are made. A log
        // that ends before they all are ends before this record.
        private const val OVERLAPS = 13

        // An overlap, or every one, was settled, after the edits that settled it.
        private const val SETTLE = 14

        /** Whether [directory] holds a journal, which [recover] replays. A journal never flushed holds nothing, and does not count. */
        fun exists(directory: Path): Boolean {
            val log = directory.resolve(LOG)
            return Files.isRegularFile(log) && Files.size(log) > 0
        }

        /**
         * The identity recorded when the journal in [directory] was started, read from the head of its log alone, so that the file
         * a journal belongs to is known without replaying it. Its URI stays the same through saves, which record only a new size
         * and last-modified time. Throws [JournalException] if the log does not start with a journal's first record, whole.
         */
        fun peek(directory: Path): OriginalIdentity {
            val path = directory.resolve(LOG)
            FileChannel.open(path, StandardOpenOption.READ).use { log ->
                val head = readAt(log, 0, 12) ?: throw JournalException("$path is not a journal")
                val length = head.getInt(8)
                if (head.getLong(0) != MAGIC || length <= 0 || length > MAX_RECORD) throw JournalException("$path is not a journal")
                val record = readAt(log, 12, length + 4) ?: throw JournalException("The first record of $path is cut short")
                val bytes = record.array()
                val crc = CRC32().apply { update(bytes, 0, length) }
                if (record.getInt(length) != crc.value.toInt() || bytes[0].toInt() != IDENTITY) {
                    throw JournalException("The first record of $path is not its identity")
                }
                return readIdentity(DataInputStream(bytes.inputStream(1, length - 1)))
            }
        }

        /**
         * What the log in [directory] says of the document [recover] rebuilds from it, as [Document.isModified] and
         * [Document.suspect] would. Works from the log alone, read as [recover] reads it, without the add buffer or any original.
         * Says nothing of a change to the file since the journal was last written, which only replaying it against the file finds.
         */
        fun status(directory: Path): JournalStatus {
            val records = readRecords(directory)
            var suspect = false
            for (record in records) {
                when (record.type) {
                    ONTO -> suspect = true
                    REVIEWED, SAVED -> suspect = false
                }
            }
            val versions = versions(records)
            return JournalStatus(versions.modified, suspect, versions.overlaps)
        }

        /**
         * Whether [recover] reads the file the journal in [directory] was made for, as it does unless the journal records a save or
         * a copy of the file, after which the document's originals are the journal's own files. Works from the log alone, read as
         * [recover] reads it. Throws [JournalException] if the log does not start with a journal's first record, whole.
         */
        fun readsFile(directory: Path): Boolean = readRecords(directory).none { it.type == SAVE_END || it.type == COPY }

        /** Whether the version the journal in [directory] ends at differs from the one last saved (see [status]). */
        fun isModified(directory: Path): Boolean = versions(readRecords(directory)).modified

        private fun readRecords(directory: Path): List<Record> {
            val logPath = directory.resolve(LOG)
            val addPath = directory.resolve(ADD)
            val (records, _) = readLog(logPath, if (Files.exists(addPath)) Files.size(addPath) else 0)
            if (records.firstOrNull()?.type != IDENTITY) throw JournalException("$logPath is not a journal")
            return records
        }

        /** Whether the version a log ends at differs from the one last saved, and whether it has overlaps still to settle. */
        private class Versions(val modified: Boolean, val overlaps: Boolean)

        /**
         * Whether the version [records] end at differs from the one last saved, and how many overlaps it has open, worked out by
         * numbering versions as [Document] does: each edit, and settling with Yours, makes a new one, and undo and redo step to the
         * one on top of their stack. Reads each record's data, so the records are good for one reading.
         */
        private fun versions(records: List<Record>): Versions {
            var version = 0L
            var nextVersion = 1L
            var savedVersion = 0L
            // Each version on the stacks, with the number of overlaps it has open.
            val undo = ArrayList<Pair<Long, Int>>()
            val redo = ArrayList<Pair<Long, Int>>()
            val saveVersions = HashMap<Long, Long>()
            var open = 0
            var pendingOpen = 0
            var pendingEdits = 0
            for (record in records.drop(1)) {
                val d = record.data
                when (record.type) {
                    EDIT -> {
                        // The offset, the length deleted, the add buffer's range, and the cursor, before whether it starts a step.
                        d.skipBytes(40)
                        if (d.readBoolean()) undo.add(version to open)
                        redo.clear()
                        version = nextVersion++
                        if (pendingEdits > 0 && --pendingEdits == 0) open = pendingOpen
                    }

                    UNDO -> undo.removeLastOrNull()?.let {
                        redo.add(version to open)
                        version = it.first
                        open = it.second
                    }

                    REDO -> redo.removeLastOrNull()?.let {
                        undo.add(version to open)
                        version = it.first
                        open = it.second
                    }

                    OVERLAPS -> {
                        val opened = readOverlaps(d)
                        if (opened.edits == 0) {
                            open = opened.table.open.size
                        } else {
                            pendingOpen = opened.table.open.size
                            pendingEdits = opened.edits
                        }
                    }

                    SETTLE -> {
                        val number = d.readInt()
                        if (Choice.entries[d.readByte().toInt()] == Choice.YOURS) {
                            undo.add(version to open)
                            redo.clear()
                            version = nextVersion++
                        }
                        open = if (number == Overlaps.ALL) 0 else maxOf(0, open - 1)
                    }

                    SAVE_BEGIN -> saveVersions[d.readLong()] = version

                    SAVED -> {
                        val id = d.readLong()
                        savedVersion = saveVersions[id] ?: throw JournalException("Save $id was marked saved without beginning")
                    }

                    // A version none has, as the destination holds none.
                    UNSAVED, RESTAMPED -> savedVersion = -1
                }
            }
            return Versions(version != savedVersion, open > 0)
        }

        private fun readOverlaps(d: DataInputStream): Opened {
            val edits = d.readInt()
            val open = List(d.readInt()) { Overlap(d.readInt(), d.readLong(), d.readLong(), d.readLong(), d.readLong()) }
            val marks = List(d.readInt()) { Mark(Mark.Kind.entries[d.readByte().toInt()], d.readLong(), d.readLong()) }
            return Opened(edits, Overlaps(open, marks))
        }

        /**
         * Starts a journal in [directory], replacing any journal already there, with its add buffer, archive, and originals, for a
         * document read from the file with [identity]. Other files in [directory] are left, such as the download of a file in
         * OneDrive that the document reads as it arrives. Creates the directory if it is missing. Pass it to the [Document] it
         * records. [openSaved] opens the files that saving writes, which become the document's originals, so that the app can read
         * them as it reads the file, and [pages] keeps their pages.
         */
        fun create(
            directory: Path,
            identity: OriginalIdentity,
            pages: PagePool = PagePool(),
            openSaved: (Path) -> ByteSource = { FileChannelByteSource.open(it) },
        ): Journal {
            Files.createDirectories(directory)
            Files.list(directory).use { files -> files.toList() }.filter(::isJournals).forEach { Files.deleteIfExists(it) }
            val journal =
                Journal(
                    directory, identity, pages, openSaved,
                    openChannel(directory.resolve(LOG)), 0, openChannel(directory.resolve(ADD)), 0,
                    AppendFile(directory.resolve(ARCHIVE)), 1,
                )
            journal.pending.write(ByteBuffer.allocate(8).putLong(MAGIC).array())
            journal.pending.write(encodeRecord(IDENTITY) { writeIdentity(identity) })
            return journal
        }

        /**
         * Rebuilds the document whose journal is in [directory], with its current version and undo history as they were when
         * the journal was last flushed, and returns it with the journal attached. A record cut short by a crash, and anything
         * after it, is discarded.
         *
         * Until the document's first save, its original is the file it was opened from, which [openOriginal] opens given the
         * identity the journal last recorded for it. The journal's edits are positions in the file as it was then. If [current],
         * the file's identity now, differs from that one, as when another device has changed the file, the journal is replayed
         * onto the file as it now is, an ONTO record notes the identity it was replayed onto, which later recoveries compare
         * with, and the document is [Document.suspect] until [Document.markReviewed] or a save. An edit that does not fit the file
         * as it now is throws [EditsDoNotFitException]. Without [current], the file is taken to be unchanged.
         *
         * A journal that records a copy of the file (see [Document.adoptCopy]) replays against the copy instead, the edits recorded
         * before the copy included, since it holds the same bytes. After a save, or with a copy, the original is one of the
         * journal's own files, which [openSaved] opens as [create]'s does, and [openOriginal] is not called. A copy that is missing
         * or the wrong size throws [JournalException]. [pages] keeps the pages of every original.
         */
        fun recover(
            directory: Path,
            pages: PagePool = PagePool(),
            clock: () -> Long = ::monotonicMillis,
            openSaved: (Path) -> ByteSource = { FileChannelByteSource.open(it) },
            current: OriginalIdentity? = null,
            openOriginal: (OriginalIdentity) -> ByteSource,
        ): Document {
            val logPath = directory.resolve(LOG)
            val addPath = directory.resolve(ADD)
            val addLength = if (Files.exists(addPath)) Files.size(addPath) else 0
            val (records, validEnd) = readLog(logPath, addLength)
            val first = records.firstOrNull()
            if (first == null || first.type != IDENTITY) throw JournalException("$logPath is not a journal")
            var identity = readIdentity(first.data)
            // Later records keep the key the journal had when they were written, which a move changes only in the head.
            val uri = identity.uri
            val saves = records.count { it.type == SAVE_END }
            val lastSave =
                records.lastOrNull { it.type == SAVE_END }?.data?.let {
                    it.mark(8)
                    it.readLong().also { _ -> it.reset() }
                } ?: -1L
            // The file as the journal last replayed onto it, whose bytes the first original holds.
            val recorded = lastOnto(records) ?: identity
            // A save makes its own file the original, so a copy matters only before the first.
            val copy =
                if (saves > 0) {
                    null
                } else {
                    records.lastOrNull { it.type == COPY }?.data?.let {
                        it.mark(MAX_RECORD)
                        val name = it.readUTF()
                        val copied = readIdentity(it)
                        it.reset()
                        if (!name.startsWith(COPY_PREFIX) || '/' in name || '\\' in name) throw JournalException("$name in $logPath is not a copy")
                        if (copied.size != recorded.size) throw JournalException("$name is a copy of ${copied.size} bytes, not ${recorded.size}")
                        directory.resolve(name)
                    }
                }

            val log = openChannel(logPath)
            log.truncate(validEnd)
            val addFile = openChannel(addPath)
            val archive = AppendFile(directory.resolve(ARCHIVE))
            // Only a journal that still reads the file can be replayed onto it as it now is.
            val onto = current?.takeIf { saves == 0 && copy == null && recorded.differsFrom(it) }
            val journal = Journal(directory, identity, pages, openSaved, log, validEnd, addFile, addLength, archive, 1)
            try {
                val source =
                    when {
                        saves > 0 -> UnavailableSource(recorded.size)

                        copy != null -> {
                            if (!Files.isRegularFile(copy) || Files.size(copy) != recorded.size) {
                                throw JournalException("$copy is missing or not ${recorded.size} bytes")
                            }
                            openSaved(copy)
                        }

                        else -> openOriginal(recorded).also {
                            val expected = (onto ?: recorded).size
                            if (it.size != expected) {
                                it.close()
                                throw SourceChangedException("The original is ${it.size} bytes, not the $expected expected", it)
                            }
                        }
                    }
                val buffers = Buffers(OriginalBuffer(PageCache(source, pages)).also { it.file = copy })
                readAdd(addPath, addLength, buffers.add)
                val document = Document(buffers, clock, null)
                document.attachForReplay(journal)
                var saveBase: PieceTree? = null
                var saveBaseId = -1L
                var archiveEnd = 0L
                for (record in records.drop(1)) {
                    val d = record.data
                    when (record.type) {
                        EDIT -> {
                            val offset = d.readLong()
                            val length = d.readLong()
                            if (offset + length > document.length) {
                                throw EditsDoNotFitException("An edit at $offset of $length bytes is past the end of ${document.length}")
                            }
                            document.replay(offset, length, d.readLong(), d.readLong(), d.readLong(), d.readBoolean())
                        }

                        UNDO -> document.undo(d.readLong())

                        REDO -> document.redo(d.readLong())

                        SAVE_BEGIN -> {
                            saveBaseId = d.readLong()
                            saveBase = document.tree
                            document.replaySaveBegin(saveBaseId)
                            journal.nextSaveId = maxOf(journal.nextSaveId, saveBaseId + 1)
                        }

                        SAVE_END -> {
                            val id = d.readLong()
                            val length = d.readLong()
                            val archiveStart = d.readLong()
                            val archiveLength = d.readLong()
                            val base = saveBase
                            if (base == null || id != saveBaseId) throw JournalException("Save $id ends without beginning")
                            // Only the newest save's file remains; each earlier one became virtual when the next was saved.
                            val file = if (id == lastSave) journal.originalFile(id) else null
                            if (file != null && (!Files.isRegularFile(file) || Files.size(file) != length)) {
                                throw JournalException("$file is missing or not $length bytes")
                            }
                            if (base.length != length) throw JournalException("Save $id wrote $length bytes of a version of ${base.length}")
                            val plan = SavePlan(base, archiveStart)
                            if (plan.archived != archiveLength) throw JournalException("Save $id archived $archiveLength bytes, not ${plan.archived}")
                            document.installSave(id, base, plan, file, null)
                            archiveEnd = archiveStart + archiveLength
                            saveBase = null
                        }

                        SAVED -> {
                            val id = d.readLong()
                            identity = readIdentity(d)
                            document.replaySaved(id)
                        }

                        UNSAVED -> document.replayUnsaved()

                        // Read before replaying, since the copy holds the original's bytes from the start.
                        COPY -> Unit

                        ONTO -> {
                            identity = readIdentity(d)
                            document.suspect = true
                        }

                        REVIEWED -> document.suspect = false

                        // The file made holds none of the document's versions.
                        RESTAMPED -> {
                            identity = readIdentity(d)
                            document.replayRestamped()
                        }

                        OVERLAPS -> readOverlaps(d).let { document.replayOverlaps(it.edits, it.table) }

                        SETTLE -> document.replaySettle(d.readInt(), Choice.entries[d.readByte().toInt()], d.readLong())
                    }
                }
                if (onto != null) {
                    journal.recordOnto(onto)
                    identity = onto
                    document.suspect = true
                }
                journal.identity = identity.copy(uri = uri)
                // Remove what a save that never finished left behind, and originals no longer read whose deletion was lost.
                archive.truncate(archiveEnd)
                journal.archiveEnd = archiveEnd
                val current = document.buffers.original?.file
                Files.list(directory).use { files -> files.toList() }
                    .filter { it.fileName.toString().startsWith(ORIGINAL_PREFIX) && it != current }
                    .forEach { Files.deleteIfExists(it) }
                journal.add = document.buffers.add
                document.finishReplay()
                return document
            } catch (e: Exception) {
                journal.release()
                throw e
            }
        }

        /**
         * The text typed into the document whose journal is in [directory] that its last version still holds, for a journal that
         * [recover] cannot replay, as when the file has changed since the journal began, or a copy or a file a save wrote is
         * missing. Replays the edits, undos, and redos in the log over a stand-in for the original of the size the journal last
         * recorded for the file, which is never read, so neither the file nor any of the journal's own originals is needed. Saves are left out:
         * each makes the file it wrote the original, which would move what was typed before it out of the add buffer and into a
         * file that may be gone, and a save changes no offset.
         *
         * Reads the log as [recover] does, so a record cut short by a crash, and anything after it, is discarded, as are edits that
         * name add-buffer bytes that are missing. Changes nothing in [directory]. Throws [JournalException] if the log does not
         * start with a journal's first record, whole.
         */
        fun recoverText(directory: Path): RecoveredText {
            val logPath = directory.resolve(LOG)
            val addPath = directory.resolve(ADD)
            val addLength = if (Files.exists(addPath)) Files.size(addPath) else 0
            val (records, _) = readLog(logPath, addLength)
            val first = records.firstOrNull()
            if (first == null || first.type != IDENTITY) throw JournalException("$logPath is not a journal")
            val identity = lastOnto(records) ?: readIdentity(first.data)
            val buffers = Buffers(OriginalBuffer(PageCache(UnavailableSource(identity.size))))
            readAdd(addPath, addLength, buffers.add)
            // Without a journal, nothing replayed is recorded again.
            val document = Document(buffers)
            var complete = true
            for (record in records.drop(1)) {
                val d = record.data
                try {
                    when (record.type) {
                        EDIT -> document.replay(d.readLong(), d.readLong(), d.readLong(), d.readLong(), d.readLong(), d.readBoolean())

                        UNDO -> document.undo(d.readLong())

                        REDO -> document.redo(d.readLong())

                        OVERLAPS -> readOverlaps(d).let { document.replayOverlaps(it.edits, it.table) }

                        // Settling with Yours is an undo step of its own, which later undos and redos count.
                        SETTLE -> document.replaySettle(d.readInt(), Choice.entries[d.readByte().toInt()], d.readLong())
                    }
                } catch (_: IllegalArgumentException) {
                    // An edit beyond the end of the version before it.
                    complete = false
                    break
                }
            }
            return RecoveredText(identity, document.tree, complete)
        }

        /**
         * Copies the log and add buffer of the journal in [directory] into [into], which must not exist, and forces the copies, and
         * [into]'s entries, to storage. They are all [recoverText] reads, so [into] holds the text typed into the document whatever
         * becomes of the journal's originals. The add buffer is copied first, so that a log copied whole never names add-buffer
         * bytes the copy lacks. Flush the journal first, so that the copy holds every edit. Leaves [directory] as it was.
         */
        fun copyText(directory: Path, into: Path) {
            Files.createDirectory(into)
            for (name in listOf(ADD, LOG)) {
                val from = directory.resolve(name)
                if (!Files.exists(from)) continue
                val to = into.resolve(name)
                Files.copy(from, to)
                FileChannel.open(to, StandardOpenOption.WRITE).use { it.force(true) }
            }
            // So that a rename of [into] never makes a kept journal whose files a power cut lost.
            forceDirectory(into)
        }

        /**
         * Forces [directory]'s entries to storage, so that files created in it, or a directory renamed into it, survive a power cut
         * as well as the app being killed. Windows cannot open a directory to force it, and forcing a file there forces its entry,
         * so there this does nothing.
         */
        fun forceDirectory(directory: Path) {
            if (File.separatorChar == '\\') return
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        }

        /**
         * Moves the closed journal in [directory] to [to], for the file [uri] names, with its edits, undo history, saves, and
         * originals, in three steps, each forced to storage before the next, so that the app being killed or the power cut at any
         * point leaves one journal, under one key:
         *
         * 1. [writeMoved] writes a log whose head names [uri], beside the log, ending with [stamp], if given.
         * 2. [replaceWithMoved] puts it in the log's place, after which the head names [uri] but the journal is still in [directory].
         * 3. [moveDirectory] renames [directory] to [to].
         *
         * A process that ends after step 1 leaves the journal under its old key, with a [MOVED_LOG] for the app to delete when it
         * next starts. One that ends after step 2 leaves a journal whose head names a key whose directory is not [directory], which
         * the app finishes moving when it next starts, unless [to] then holds a journal. [to] must not exist.
         *
         * [stamp], if given, is the stamp of the file [uri] names, which differs from the one the journal last recorded, as a file
         * made in place of one deleted does. The moved log records it after its last record, so that replaying the journal takes
         * it as the file's, as a save's does, whenever the app is killed.
         */
        fun move(directory: Path, to: Path, uri: String, stamp: FileStamp? = null) {
            if (Files.exists(to)) throw IOException("$to already exists")
            writeMoved(directory, uri, stamp)
            replaceWithMoved(directory)
            moveDirectory(directory, to)
        }

        /**
         * Step 1 of [move]: writes [MOVED_LOG] in [directory], a copy of the closed journal's log whose head names [uri], with the
         * size, time, and tag it recorded, and every record after the head as it was, and then a record of [stamp], if given (see
         * [move]), and forces it to storage. Leaves the log as it was. Throws [JournalException] if the log does not start with a
         * journal's first record, whole.
         *
         * With [unstamp], as when a move that recorded a stamp is put back, a record of a stamp that ends the log is left out, so that
         * the journal under its old key never takes the stamp of the file it was to move to.
         */
        fun writeMoved(directory: Path, uri: String, stamp: FileStamp? = null, unstamp: Boolean = false) {
            val identity = peek(directory)
            val bytes = Files.readAllBytes(directory.resolve(LOG))
            // The head's length, its type and identity, and its checksum, after the magic number, as [peek] has checked.
            val rest = 8 + 4 + ByteBuffer.wrap(bytes).getInt(8) + 4
            val head = encodeRecord(IDENTITY) { writeIdentity(identity.copy(uri = uri)) }
            // With a stamp, only the records replaying reads, so that it never follows a record cut short, where replaying stops.
            var end =
                if (stamp == null && !unstamp) {
                    bytes.size
                } else {
                    val add = directory.resolve(ADD)
                    readLog(directory.resolve(LOG), if (Files.exists(add)) Files.size(add) else 0).second.toInt()
                }
            if (unstamp) end = lastRecordStart(bytes, rest, end).takeIf { it < end && bytes[it + 4].toInt() == RESTAMPED } ?: end
            // A file made in place of one deleted is empty, and Graph gives every file's size.
            val restamp = stamp?.let { encodeRecord(RESTAMPED) { writeIdentity(OriginalIdentity(uri, it.size ?: 0, it.lastModified, it.tag)) } } ?: ByteArray(0)
            val moved = ByteBuffer.allocate(8 + head.size + end - rest + restamp.size)
            moved.putLong(MAGIC).put(head).put(bytes, rest, end - rest).put(restamp)
            val target = directory.resolve(MOVED_LOG)
            FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use {
                writeFully(it, moved.array(), moved.capacity(), 0)
                it.force(true)
            }
        }

        /** Step 2 of [move]: replaces the log in [directory] with the [MOVED_LOG] [writeMoved] wrote, and forces the directory. */
        fun replaceWithMoved(directory: Path) {
            Files.move(directory.resolve(MOVED_LOG), directory.resolve(LOG), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            forceDirectory(directory)
        }

        /**
         * Step 3 of [move], and how the app finishes a move that a process ending after step 2 left: renames [directory] to [to],
         * and forces the directory that holds them.
         */
        fun moveDirectory(directory: Path, to: Path) {
            Files.move(directory, to, StandardCopyOption.ATOMIC_MOVE)
            forceDirectory(to.toAbsolutePath().parent)
        }

        /**
         * Deletes the journal in [directory]: its log first, after which [exists] is false, so that nothing replays what is left,
         * and then its add buffer, archive, and originals. Other files, such as a download, are left. The journal must be closed.
         */
        fun discard(directory: Path) {
            Files.deleteIfExists(directory.resolve(LOG))
            if (!Files.isDirectory(directory)) return
            Files.list(directory).use { files -> files.toList() }.filter(::isJournals).forEach { Files.deleteIfExists(it) }
        }

        /** Whether [file] is one of a journal's own: its log, a log being moved, its add buffer, archive, or an original. */
        private fun isJournals(file: Path): Boolean {
            val name = file.fileName.toString()
            return name == LOG || name == MOVED_LOG || name == ADD || name == ARCHIVE || name.startsWith(ORIGINAL_PREFIX)
        }

        /** Where the last of the whole records in [bytes] from [from] until [end] starts, or [end] if there are none. */
        private fun lastRecordStart(bytes: ByteArray, from: Int, end: Int): Int {
            var position = from
            var last = end
            while (position < end) {
                last = position
                position += ByteBuffer.wrap(bytes).getInt(position) + 8
            }
            return last
        }

        /** The identity in the last ONTO record of [records], if there is one, which a journal's later edits were made against. */
        private fun lastOnto(records: List<Record>): OriginalIdentity? = records.lastOrNull { it.type == ONTO }?.data?.let {
            it.mark(MAX_RECORD)
            readIdentity(it).also { _ -> it.reset() }
        }

        private fun openChannel(path: Path): FileChannel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.CREATE)

        /** [length] bytes of [channel] from [position], or null if it ends first. */
        private fun readAt(channel: FileChannel, position: Long, length: Int): ByteBuffer? {
            val buffer = ByteBuffer.allocate(length)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, position + buffer.position()) < 0) return null
            }
            return buffer
        }

        private fun writeFully(channel: FileChannel, bytes: ByteArray, length: Int, position: Long) {
            val buffer = ByteBuffer.wrap(bytes, 0, length)
            var at = position
            while (buffer.hasRemaining()) at += channel.write(buffer, at)
        }

        /** A record: its length, its type and payload, and a CRC-32 of the type and payload. */
        private fun encodeRecord(type: Int, payload: DataOutputStream.() -> Unit): ByteArray {
            val body = ByteArrayOutputStream()
            DataOutputStream(body).use {
                it.writeByte(type)
                it.payload()
            }
            val bytes = body.toByteArray()
            val crc = CRC32().apply { update(bytes) }
            val out = ByteArrayOutputStream(bytes.size + 8)
            DataOutputStream(out).use {
                it.writeInt(bytes.size)
                it.write(bytes)
                it.writeInt(crc.value.toInt())
            }
            return out.toByteArray()
        }

        /**
         * The log's records, up to the first that is cut short, fails its checksum, or names add-buffer bytes beyond [addLength],
         * and the position at which the valid records end. A merge's step, an OVERLAPS record and the edits it names, is read whole
         * or not at all, so a log that ends within one ends before it.
         */
        private fun readLog(path: Path, addLength: Long): Pair<List<Record>, Long> {
            if (!Files.exists(path)) throw JournalException("$path does not exist")
            val bytes = Files.readAllBytes(path)
            if (bytes.size < 8 || ByteBuffer.wrap(bytes).getLong(0) != MAGIC) throw JournalException("$path is not a journal")
            val buffer = ByteBuffer.wrap(bytes)
            var position = 8
            val records = ArrayList<Record>()
            // Where the merge's step being read starts, as a position and a count of records, and how many of its edits are to come.
            var stepAt = -1
            var stepRecords = 0
            var stepEdits = 0
            while (bytes.size - position >= 4) {
                val length = buffer.getInt(position)
                if (length <= 0 || length > MAX_RECORD || bytes.size - position - 4 < length + 4) break
                val crc = CRC32().apply { update(bytes, position + 4, length) }
                if (buffer.getInt(position + 4 + length) != crc.value.toInt()) break
                val data = DataInputStream(bytes.inputStream(position + 5, length - 1))
                val type = bytes[position + 4].toInt()
                if (stepEdits > 0 && type != EDIT) break
                if (type == EDIT) {
                    data.mark(length)
                    data.skipBytes(16)
                    val addEnd = data.readLong() + data.readLong()
                    data.reset()
                    if (addEnd > addLength) break
                }
                if (type == OVERLAPS) {
                    data.mark(length)
                    val opened = readOverlaps(data)
                    data.reset()
                    if (opened.table.open.any { it.theirsStart + it.theirsLength > addLength }) break
                    stepAt = position
                    stepRecords = records.size
                    stepEdits = opened.edits
                } else if (type == EDIT && stepEdits > 0) {
                    stepEdits--
                }
                records.add(Record(type, data))
                position += length + 8
            }
            if (stepEdits > 0) {
                // The log ends within a merge's step, which is dropped whole.
                while (records.size > stepRecords) records.removeAt(records.size - 1)
                position = stepAt
            }
            return records to position.toLong()
        }

        private fun readAdd(path: Path, length: Long, add: AddBuffer) {
            if (length == 0L) return
            Files.newInputStream(path).use { input ->
                val chunk = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val n = input.read(chunk, 0, minOf(chunk.size.toLong(), remaining).toInt())
                    if (n < 0) throw JournalException("$path ended early")
                    add.append(chunk, 0, n)
                    remaining -= n
                }
            }
        }

        /**
         * Writes [identity]: its URI, its size, its last-modified time, or -1 if that is not known, and its content tag only if it
         * has one, so that the record of a file without a tag ends at its time. An identity ends every record that holds one, so
         * [readIdentity] takes whatever follows the time as the tag.
         */
        private fun DataOutputStream.writeIdentity(identity: OriginalIdentity) {
            writeString(identity.uri)
            writeLong(identity.size)
            writeLong(identity.lastModified ?: -1)
            identity.tag?.let { writeString(it) }
        }

        private fun readIdentity(data: DataInputStream): OriginalIdentity {
            val uri = data.readString()
            val size = data.readLong()
            val lastModified = data.readLong().takeIf { it >= 0 }
            val tag = if (data.available() > 0) data.readString() else null
            return OriginalIdentity(uri, size, lastModified, tag)
        }

        /** [string] in UTF-8, after its length in bytes. */
        private fun DataOutputStream.writeString(string: String) {
            val bytes = string.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataInputStream.readString(): String = String(ByteArray(readInt()).also { readFully(it) }, Charsets.UTF_8)
    }
}

internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000
