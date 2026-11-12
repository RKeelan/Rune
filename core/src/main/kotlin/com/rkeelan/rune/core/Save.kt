package com.rkeelan.rune.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Where each byte of the original that [version] reads goes when [version] is saved. Each byte of an original appears at most
 * once in a version, so the bytes [version] holds are in the saved file at the offsets [version] holds them, and the rest go to
 * the archive, in order, from [archiveStart]. Replaying a journal makes the same plan from the same version.
 */
internal class SavePlan(val version: PieceTree, val archiveStart: Long) {
    val original: OriginalBuffer? = version.buffers.original

    /** Runs covering the original in order, each start, length, offset in the target, and 1 if the target is the archive. */
    val runs = ArrayList<LongArray>()

    /** The number of bytes the save appends to the archive. */
    val archived: Long

    init {
        val held = ArrayList<LongArray>()
        version.forEachPiece { piece, offset -> if (piece.buffer === original) held.add(longArrayOf(piece.start, piece.length, offset)) }
        held.sortBy { it[0] }
        var position = 0L
        var archiveAt = archiveStart
        fun add(start: Long, length: Long, target: Long, inArchive: Long) {
            val last = runs.lastOrNull()
            if (last != null && last[3] == inArchive && last[0] + last[1] == start && last[2] + last[1] == target) {
                last[1] += length
            } else {
                runs.add(longArrayOf(start, length, target, inArchive))
            }
        }
        for (run in held) {
            if (run[0] > position) {
                add(position, run[0] - position, archiveAt, 1)
                archiveAt += run[0] - position
            }
            add(run[0], run[1], run[2], 0)
            position = run[0] + run[1]
        }
        val size = original?.size ?: 0
        if (size > position) {
            add(position, size - position, archiveAt, 1)
            archiveAt += size - position
        }
        archived = archiveAt - archiveStart
    }
}

/**
 * A save of [version], begun by [Document.beginSave]. Saving goes in steps, so that nothing on the editing thread waits on I/O:
 *
 * - On the editing thread, [Document.beginSave] makes the save. Check [hasSpace] before writing.
 * - On a background thread, [write] writes [file], the new original, and appends to the archive the bytes of the old original
 *   that [version] does not hold. Editing carries on meanwhile.
 * - On the editing thread, [Document.finishSave] makes [file] the original, and moves the old original's bytes to [file] and the
 *   archive, so that older versions read them from there. If [write] failed or was cancelled, call [Document.cancelSave], and
 *   then [discard] off the editing thread.
 * - On a background thread, [Journal.flush] records the save, and only then does the app copy [file] to the destination. Until
 *   the journal records the save, replaying it after a crash reads the destination as the original.
 * - On the editing thread, [Document.markSaved] records the destination's new identity, or, if the copy stopped part way,
 *   [Document.markUnsaved] records that the destination holds no version at all.
 */
class Save internal constructor(internal val id: Long, internal val plan: SavePlan, private val journal: Journal) {
    val version: PieceTree get() = plan.version

    /** The file [write] writes, which holds [version]'s bytes, for the app to copy to the destination once the save finishes. */
    val file: Path = journal.originalFile(id)

    /** The storage the save needs: the new original, and the bytes it appends to the archive. */
    val bytesNeeded: Long = version.length + plan.archived

    @Volatile
    var isWritten = false
        private set

    /**
     * How many bytes of [file] [write] writes between forcing them to storage, so that the force that ends the write waits only for
     * the last of them rather than for the whole file at once.
     */
    internal var forceStep: Long = FORCE_STEP

    /** How long [write] took over each of its steps, for the app's log. Set by [write] before it returns true. */
    @Volatile
    var timings: Timings? = null
        private set

    /**
     * How long, in milliseconds, [write] took to write [file], forcing it to storage in steps as it went ([forcedInSteps] times),
     * then to force the rest of it ([forceMillis]), to append to the archive, and to force the archive, which a save that appends
     * nothing to it does not do ([archiveForced]).
     */
    class Timings(
        val fileMillis: Long,
        val forcedInSteps: Int,
        val forceMillis: Long,
        val archiveMillis: Long,
        val archiveForced: Boolean,
        val archiveForceMillis: Long,
    ) {
        override fun toString() =
            "file=$fileMillis steps=$forcedInSteps force=$forceMillis archive=$archiveMillis archiveForce=${if (archiveForced) archiveForceMillis else "none"}"
    }

    internal var isFinished = false

    // The line index of the new original, counted as it is written.
    @Volatile
    internal var index: LineIndex? = null

    // Set by [stop], after which [write] never touches the archive again. A write waiting on a read of the original can outlast
    // its stopping, by which time a later save may be appending to the archive, so each append checks it under the archive's lock,
    // which a later save's write takes before it touches the archive. Setting it takes no lock, so that Cancel never waits for an
    // append in flight.
    @Volatile
    private var stopped = false

    /** Whether the journal's directory has room for [bytesNeeded] (see [Journal.usableSpace]). */
    fun hasSpace(): Boolean = journal.usableSpace >= bytesNeeded

    /**
     * Writes [file] and the archive, reporting the bytes done of [bytesNeeded] to [progress]. Returns false, having removed what
     * it wrote, if [cancelled] becomes true or the save is stopped first. Call it from a background thread. It reads the document
     * around the page caches, keeping none of the pages it reads, which would evict those around the screen. Both are forced to
     * storage before it returns true, [file] in steps of [forceStep] as it is written.
     */
    fun write(progress: (Long, Long) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }): Boolean {
        check(!isWritten) { "The save is already written" }
        val archive = journal.archive
        var completed = false
        try {
            synchronized(archive) {
                if (stopped) return false
                // Anything after where this save starts was appended by a save cancelled since, which nothing records.
                check(archive.size >= plan.archiveStart) { "The archive is shorter than when the save began" }
                archive.truncate(plan.archiveStart)
            }
            val chunk = ByteArray(1 shl 20)
            var done = 0L
            val started = System.nanoTime()
            var forcedInSteps = 0
            var fileMillis = 0L
            var forceMillis = 0L
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val index = LineIndex(journal.pages.pageSize, version.length)
                val counter = index.Counter()
                var position = 0L
                var forcedTo = 0L
                while (position < version.length) {
                    if (cancelled() || stopped) return false
                    val n = minOf(chunk.size.toLong(), version.length - position).toInt()
                    version.readThrough(position, chunk, 0, n)
                    counter.accept(chunk, 0, n)
                    val buffer = ByteBuffer.wrap(chunk, 0, n)
                    var at = position
                    while (buffer.hasRemaining()) at += channel.write(buffer, at)
                    position += n
                    done += n
                    progress(done, bytesNeeded)
                    if (position - forcedTo >= forceStep && position < version.length) {
                        channel.force(false)
                        forcedTo = position
                        forcedInSteps++
                    }
                }
                counter.finish()
                val forcing = System.nanoTime()
                fileMillis = millisSince(started, forcing)
                // Forced, its metadata too, before the journal records the save, so that no power cut loses a file the journal records.
                channel.force(true)
                forceMillis = millisSince(forcing)
                this.index = index
            }
            val archiving = System.nanoTime()
            val original = plan.original
            for (run in plan.runs) {
                if (run[3] == 0L) continue
                var position = run[0]
                while (position < run[0] + run[1]) {
                    if (cancelled()) return false
                    val n = minOf(chunk.size.toLong(), run[0] + run[1] - position).toInt()
                    original!!.readThrough(position, chunk, 0, n)
                    synchronized(archive) {
                        if (stopped) return false
                        archive.append(chunk, 0, n)
                    }
                    position += n
                    done += n
                    progress(done, bytesNeeded)
                }
            }
            val archiveForcing = System.nanoTime()
            // A save that appends nothing has nothing of its own in the archive to force. What a save cancelled since appended may be
            // there unforced, but nothing records it, and the next save or a replay drops it.
            val archiveForced = plan.archived > 0
            if (archiveForced) archive.force()
            if (stopped) return false
            timings = Timings(fileMillis, forcedInSteps, forceMillis, millisSince(archiving, archiveForcing), archiveForced, millisSince(archiveForcing))
            isWritten = true
            completed = true
            return true
        } finally {
            if (!completed) discard()
        }
    }

    /** Stops the save without waiting: a write still running stops at its next step, and never touches the archive again. */
    internal fun stop() {
        stopped = true
    }

    /**
     * Stops the save, if it has not been stopped, and deletes [file]. Its appends to the archive are left for the next save to
     * drop, or for replaying the journal, which ends the archive where the last save recorded ends it. Deletes a file, so call it
     * off the main thread.
     */
    fun discard() {
        stop()
        Files.deleteIfExists(file)
    }

    internal companion object {
        /** See [forceStep]. */
        const val FORCE_STEP = 32L shl 20

        private fun millisSince(start: Long, end: Long = System.nanoTime()) = (end - start) / 1_000_000
    }
}
