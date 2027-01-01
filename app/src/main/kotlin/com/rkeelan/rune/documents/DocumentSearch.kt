package com.rkeelan.rune.documents

import android.os.Handler
import android.os.Process
import android.os.SystemClock
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.search.Match
import com.rkeelan.rune.core.search.Search
import com.rkeelan.rune.core.search.SearchQuery
import com.rkeelan.rune.core.search.SearchStatus
import com.rkeelan.rune.runeLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A search of an open document for [query], on a thread of its own, and the match it is on. What the screens read is set on the main
 * thread, at most every [REFRESH_MILLIS], as the search finds more: how far it has got ([status]), the match it is on ([current]) and
 * that match's number ([rank]), and why it stopped short ([failure]). [changed] counts each change to what it has found, for the
 * editor to draw again.
 */
@Stable
class DocumentSearch internal constructor(
    val query: SearchQuery,
    version: PieceTree,
    cursor: Long,
    name: String,
    private val main: Handler,
    private val onFound: () -> Unit,
    /** Called with each match the arrows, or the search's start, move to, to bring it into view. */
    private val onMoved: (Match) -> Unit,
    /** Whether to bring the first match into view, as a search started by typing in the document does not. */
    reveal: Boolean = true,
) {
    // Set on the main thread by [refresh], and read by the search's thread only through [engine].
    private val pending = AtomicBoolean(false)

    @Volatile
    private var refreshedAt = 0L

    @Volatile
    private var stopped = false

    internal val engine: Search = Search(query, version, cursor) { onEngineChanged() }

    var status: SearchStatus by mutableStateOf(SearchStatus(0, complete = false, searched = 0, length = version.length))
        private set

    /** The match the search is on, or null before one is found, or if there is none. */
    var current: Match? by mutableStateOf(null)
        private set

    /** The number of [current] among all the matches, from 1, once the whole document has been searched. */
    var rank: Long? by mutableStateOf(null)
        private set

    /** Why the search stopped short, or null. */
    var failure: Throwable? by mutableStateOf(null)
        private set

    var changed by mutableLongStateOf(0L)
        private set

    // The changes followed that are not empty, counted as the engine counts them, so that an answer the engine gave for an older
    // version can be moved to the current one. [changes] holds those from number [changesFrom] on, while a request is out.
    private var edits = 0L
    private val changes = ArrayList<Document.Change>()
    private var changesFrom = 0L

    // The request the search is waiting on, if any, and the steps asked for since it went out: forward counts up, back down.
    private var asking: Asking? = null
    private var queued = 0

    private class Asking(val forward: Boolean, val from: Long, val at: Long, val reveal: Boolean)

    init {
        thread(name = "search-$name", isDaemon = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            engine.run()
        }
        ask(forward = true, cursor.coerceIn(0, version.length), reveal)
    }

    /**
     * Moves to the next match after the one the search is on, or the first at or after [cursor] if it is on none. Asked again before
     * the search has answered, it moves on from that answer.
     */
    fun next(cursor: Long) {
        if (asking != null) queued++ else ask(forward = true, current?.let { it.start + 1 } ?: cursor, reveal = true)
    }

    /** Moves to the match before the one the search is on, or the last before [cursor] if it is on none, as [next] does. */
    fun previous(cursor: Long) {
        if (asking != null) queued-- else ask(forward = false, current?.start ?: cursor, reveal = true)
    }

    private fun ask(forward: Boolean, from: Long, reveal: Boolean) {
        // The answer follows every change made so far, so only those made from here on can move it.
        changes.clear()
        changesFrom = edits
        val asked = Asking(forward, from, edits, reveal)
        asking = asked
        val answer: (Match?, Long) -> Unit = { match, at -> main.post { answered(asked, match, at) } }
        if (forward) engine.next(from, answer) else engine.previous(from, answer)
    }

    // On the main thread: takes the engine's [match], found among the first [at] changes, moving it over any made since, or asks
    // again where a change since touched it, or where the engine had followed changes that [asked] was not made in.
    private fun answered(asked: Asking, match: Match?, at: Long) {
        if (stopped || asking !== asked) return
        asking = null
        val found = match?.let { moved(it, at) }
        if (at != asked.at || (match != null && found == null)) {
            ask(asked.forward, moved(asked.from, asked.at), asked.reveal)
            return
        }
        changes.clear()
        changesFrom = edits
        current = found
        rank = found?.let(engine::rank)
        if (found != null && asked.reveal) onMoved(found)
        onFound()
        when {
            found == null -> queued = 0

            queued > 0 -> {
                queued--
                ask(forward = true, found.start + 1, reveal = true)
            }

            queued < 0 -> {
                queued++
                ask(forward = false, found.start, reveal = true)
            }
        }
    }

    /** [offset], from the version after the first [at] changes, in the current one. */
    private fun moved(offset: Long, at: Long): Long {
        var moved = offset
        for (i in (at - changesFrom).toInt() until changes.size) {
            val change = changes[i]
            val end = change.offset + change.removed
            moved =
                when {
                    moved >= end -> moved + change.inserted - change.removed
                    moved > change.offset -> change.offset
                    else -> moved
                }
        }
        return moved
    }

    /** [match], from the version after the first [at] changes, in the current one, or null if a change since touched it. */
    private fun moved(match: Match, at: Long): Match? {
        var moved = match
        for (i in (at - changesFrom).toInt() until changes.size) moved = moved(moved, changes[i]) ?: return null
        return moved
    }

    /** Has the pages from [from] until [to], those on screen, searched first. */
    fun show(from: Long, to: Long) = engine.show(from, to)

    /** The matches found that overlap [from] until [to]. */
    fun matchesIn(from: Long, to: Long): List<Match> = engine.matchesIn(from, to)

    /** Which of [rows] equal slices of the document by bytes hold a match. */
    fun ticks(rows: Int): BooleanArray = engine.ticks(rows)

    /**
     * Follows [change], which made [version]: the matches move with it, and the match the search is on too, unless the change touches
     * it, when the search moves to the first match from the change, without scrolling to it, since typing is not looking.
     */
    internal fun edited(change: Document.Change, version: PieceTree) {
        engine.edited(change, version)
        if (change.removed != 0L || change.inserted != 0L) {
            edits++
            if (asking != null) changes.add(change)
            current?.let { match ->
                val shifted = moved(match, change)
                current = shifted
                if (shifted == null && asking == null) ask(forward = true, change.offset, reveal = false)
            }
        }
        rank = current?.let(engine::rank)
    }

    /** Stops the search, which then changes nothing more. */
    fun stop() {
        stopped = true
        engine.cancel()
    }

    // On the search's thread: refreshes on the main thread, at most every [REFRESH_MILLIS].
    private fun onEngineChanged() {
        if (!pending.compareAndSet(false, true)) return
        val wait = (refreshedAt + REFRESH_MILLIS - SystemClock.uptimeMillis()).coerceAtLeast(0)
        main.postDelayed(::refresh, wait)
    }

    private fun refresh() {
        pending.set(false)
        if (stopped) return
        refreshedAt = SystemClock.uptimeMillis()
        status = engine.status()
        current?.let { rank = engine.rank(it) }
        engine.failure?.let { e ->
            if (failure == null) runeLog("search stopped: $e")
            failure = e
        }
        changed++
        onFound()
    }

    private companion object {
        const val REFRESH_MILLIS = 50L

        /** [match] after [change], or null if the change touches it. */
        fun moved(match: Match, change: Document.Change): Match? {
            val delta = change.inserted - change.removed
            return when {
                match.end <= change.offset -> match
                match.start >= change.offset + change.removed -> Match(match.start + delta, match.end + delta)
                else -> null
            }
        }
    }
}
