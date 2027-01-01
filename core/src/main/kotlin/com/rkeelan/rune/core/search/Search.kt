package com.rkeelan.rune.core.search

import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.PieceTree
import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A match: bytes [start] until [end] of the document. */
data class Match(val start: Long, val end: Long)

/**
 * How far a [Search] has got: the matches [found] so far, whether the search is [complete], and how many bytes of the document's
 * [length] it has [searched].
 */
data class SearchStatus(val found: Long, val complete: Boolean, val searched: Long, val length: Long) {
    val fraction: Double get() = if (length == 0L) 1.0 else searched.toDouble() / length
}

/**
 * A search of a document for [query], kept up to date as the document is edited. [run] does the work on a thread of its own; the
 * rest may be called from any thread, and the main thread's calls never read storage.
 *
 * The document is searched a page of [pageSize] bytes at a time, from the page holding the cursor on to the end, then from the
 * start, so that the matches after the cursor come first. Pages on screen ([show]), and those [next] and [previous] need, are
 * searched ahead of that order, so that the marks on screen and the arrows never wait for the rest.
 *
 * For each page the search keeps how many matches start in it, so that a 2 GB file costs about 20 bytes a page, under 1 MB, however
 * many it holds. Where the matches are is kept for at most [budget] of them, those of the pages on screen first, and found again
 * by searching a page once more when needed. An edit moves the pages after it and marks those within [overlap] bytes of it to be
 * searched again, ahead of the rest.
 */
class Search(
    val query: SearchQuery,
    version: PieceTree,
    cursor: Long,
    private val pageSize: Int = PAGE_SIZE,
    private val overlap: Int = OVERLAP,
    private val budget: Int = POSITION_BUDGET,
    /** Called on the search's thread each time it finds more, or fails. */
    private val onChange: () -> Unit = {},
) {
    private val lock = ReentrantLock()
    private val work = lock.newCondition()
    private var version: PieceTree = version

    // The pages: each one's start, with the document's length after the last; how many matches start in it, or -1 until it has
    // been searched; and, if held, where they are, as pairs of each one's start from the page's start and its length.
    private var pageCount = 0
    private var starts = LongArray(0)
    private var counts = IntArray(0)
    private var positions = arrayOfNulls<IntArray>(0)
    private var held = 0

    // The changes made since the page being searched was taken, in order.
    private val changes = ArrayList<Document.Change>()

    // Where the search in order goes on, and where matching resumes there, or -1 if that is not known.
    private var frontier = 0L
    private var chain = -1L

    private var shownFrom = -1L
    private var shownTo = -1L
    private val requests = ArrayDeque<Request>()

    @Volatile
    private var cancelled = false

    /**
     * Why the search stopped short, or null: a read of a file that has changed, or anything else thrown while matching, which ends
     * the search rather than its thread.
     */
    @Volatile
    var failure: Throwable? = null
        private set

    // Counts the edits, so that a request knows whether the pages it has passed over are still the same.
    private var edits = 0L

    private val pageSearch = PageSearch(query, overlap) { cancelled }
    private val found = PageMatches()

    init {
        setPages(split(0, version.length))
        frontier = starts[pageOf(cursor.coerceIn(0, version.length))]
    }

    private class Request(val from: Long, val forward: Boolean, val answer: (Match?, Long) -> Unit) {
        // How many pages, from the one holding [from], have been passed over without the match, as of edit [passedAt]. A page
        // searched for the request can drop the positions of one passed over, which is not looked at again, so the request
        // always moves on.
        var passed = 0
        var passedAt = -1L
    }

    private class Job(val version: PieceTree, val start: Long, val end: Long, val chain: Long, val inOrder: Boolean, val keep: Boolean)

    /**
     * Calls [answer], on the search's thread, with the first match that starts at or after [from], wrapping to the start of the
     * document, or null if there is none, and the number of changes ([edited] with a change that is not empty) the search had
     * followed when it answered, whose offsets the match is in. Changes made since then may have moved it.
     */
    fun next(from: Long, answer: (Match?, Long) -> Unit) = request(Request(from, forward = true, answer))

    /** Calls [answer], on the search's thread, with the last match that starts before [before], wrapping, or null, as [next] does. */
    fun previous(before: Long, answer: (Match?, Long) -> Unit) = request(Request(before, forward = false, answer))

    private fun request(request: Request) = lock.withLock {
        requests.addLast(request)
        work.signalAll()
    }

    /** Has the pages from [from] until [to], those on screen, searched first, and their matches held. */
    fun show(from: Long, to: Long) = lock.withLock {
        shownFrom = from
        shownTo = maxOf(from, to)
        work.signalAll()
    }

    /** Follows [change], which made [version] of the document. A change whose extent is not known needs a new search instead. */
    fun edited(change: Document.Change, version: PieceTree) = lock.withLock {
        this.version = version
        if (change.removed == 0L && change.inserted == 0L) return@withLock
        changes.add(change)
        edits++
        val oldLength = starts[pageCount]
        val delta = change.inserted - change.removed
        val first = pageOf(maxOf(0, change.offset - overlap))
        val last = maxOf(first, pageOf(minOf(oldLength, change.offset + change.removed + overlap)))
        val fresh = split(starts[first], starts[last + 1] + delta)
        val newCount = first + fresh.size + (pageCount - last - 1)
        val newStarts = LongArray(newCount + 1)
        val newCounts = IntArray(newCount)
        val newPositions = arrayOfNulls<IntArray>(newCount)
        System.arraycopy(starts, 0, newStarts, 0, first)
        System.arraycopy(counts, 0, newCounts, 0, first)
        System.arraycopy(positions, 0, newPositions, 0, first)
        for (k in fresh.indices) {
            newStarts[first + k] = fresh[k]
            newCounts[first + k] = -1
        }
        for (p in last + 1 until pageCount) {
            val q = p - last - 1 + first + fresh.size
            newStarts[q] = starts[p] + delta
            newCounts[q] = counts[p]
            newPositions[q] = positions[p]
        }
        for (p in first..last) positions[p]?.let { held -= it.size / 2 }
        newStarts[newCount] = oldLength + delta
        if (newCount == 0) {
            setPages(longArrayOf())
        } else {
            starts = newStarts
            counts = newCounts
            positions = newPositions
            pageCount = newCount
        }
        val end = change.offset + change.removed
        frontier =
            when {
                frontier >= end -> frontier + delta
                frontier > change.offset -> change.offset
                else -> frontier
            }
        chain = -1
        work.signalAll()
    }

    /** Stops the search, which then reports nothing more. */
    fun cancel() {
        cancelled = true
        lock.withLock { work.signalAll() }
    }

    /** Searches until cancelled or failed, waiting while there is nothing to search. The thread's body. */
    fun run() {
        try {
            while (!cancelled && failure == null) {
                if (step()) continue
                lock.withLock { while (!cancelled && failure == null && !hasWork()) work.await() }
            }
        } catch (_: InterruptedException) {
            // Interrupted, as by its document closing: the search ends.
        } catch (_: CancellationException) {
            // Cancelled: the search ends.
        } catch (e: Throwable) {
            // Whatever a callback throws ends the search rather than the app, which an uncaught throwable on any thread would.
            failure = e
        }
    }

    /** Searches one page, or answers what [next] and [previous] asked, and returns whether there was anything to do. */
    fun step(): Boolean {
        if (cancelled || failure != null) return false
        val answers = ArrayList<Pair<Request, Match?>>()
        val (job, at) = lock.withLock { nextJob(answers) to edits }
        for ((request, match) in answers) request.answer(match, at)
        if (job == null) return answers.isNotEmpty()
        try {
            pageSearch.search(job.version, job.start, job.end, job.chain, found)
        } catch (_: CancellationException) {
            return false
        } catch (e: Throwable) {
            // Errors included: nothing a search meets may end the app, as an uncaught throwable on its thread would.
            failure = e
            onChange()
            return false
        }
        lock.withLock { commit(job) }
        onChange()
        return true
    }

    /** How far the search has got. */
    fun status(): SearchStatus = lock.withLock {
        var total = 0L
        var searched = 0L
        var complete = true
        for (p in 0 until pageCount) {
            if (counts[p] < 0) {
                complete = false
            } else {
                total += counts[p]
                searched += starts[p + 1] - starts[p]
            }
        }
        SearchStatus(total, complete, searched, starts[pageCount])
    }

    /** The number of [match] among all the matches, from 1, or null until the search is complete or if it is not one of them. */
    fun rank(match: Match): Long? = lock.withLock {
        if ((0 until pageCount).any { counts[it] < 0 }) return null
        val p = pageOf(match.start)
        val pos = positions[p] ?: return null
        var before = 0L
        for (q in 0 until p) before += counts[q]
        for (m in 0 until counts[p]) if (starts[p] + pos[2 * m] == match.start) return before + m + 1
        null
    }

    /** The matches held that overlap bytes [from] until [to], in order. */
    fun matchesIn(from: Long, to: Long): List<Match> = lock.withLock {
        val result = ArrayList<Match>()
        // A match starts at most [overlap] bytes before the first it overlaps, however short the pages an edit left.
        for (p in pageOf(maxOf(0L, from - overlap))..pageOf(to)) {
            val pos = positions[p] ?: continue
            for (m in 0 until counts[p]) {
                val start = starts[p] + pos[2 * m]
                val end = start + pos[2 * m + 1]
                if (start < to && end > from) result.add(Match(start, end))
            }
        }
        result
    }

    /**
     * Which of [rows] equal slices of the document by bytes hold a match, for marks beside the scrollbar. A page whose matches are
     * not held marks the slice its start is in.
     */
    fun ticks(rows: Int): BooleanArray = lock.withLock {
        val marked = BooleanArray(rows)
        val length = starts[pageCount]
        if (rows == 0 || length == 0L) return marked
        fun mark(offset: Long) {
            marked[minOf(rows - 1, (offset.toDouble() / length * rows).toInt())] = true
        }
        for (p in 0 until pageCount) {
            if (counts[p] <= 0) continue
            val pos = positions[p]
            if (pos == null) mark(starts[p]) else for (m in 0 until counts[p]) mark(starts[p] + pos[2 * m])
        }
        marked
    }

    private fun hasWork(): Boolean = requests.isNotEmpty() || shownNeeding() >= 0 || (0 until pageCount).any { counts[it] < 0 }

    private fun needs(p: Int) = counts[p] < 0 || (counts[p] > 0 && positions[p] == null)

    private fun shownNeeding(): Int {
        if (shownFrom < 0) return -1
        for (p in pageOf(shownFrom)..pageOf(shownTo)) if (needs(p)) return p
        return -1
    }

    private fun nextJob(answers: MutableList<Pair<Request, Match?>>): Job? {
        while (requests.isNotEmpty()) {
            val request = requests.first()
            val need = locate(request, answers)
            if (need >= 0) return job(need, inOrder = false, keep = true)
            requests.removeFirst()
        }
        val shown = shownNeeding()
        if (shown >= 0) return job(shown, inOrder = false, keep = true)
        val first = pageOf(frontier)
        for (k in 0 until pageCount) {
            val p = (first + k) % pageCount
            if (counts[p] < 0) return job(p, inOrder = true, keep = false)
        }
        return null
    }

    private fun job(p: Int, inOrder: Boolean, keep: Boolean): Job {
        changes.clear()
        val chainHere = if (starts[p] == frontier) chain else -1
        return Job(version, starts[p], starts[p + 1], chainHere, inOrder, keep)
    }

    /**
     * Answers [request] into [answers] from the pages searched, and returns -1, or returns the page it needs searched first. Every
     * page searched with no match is passed over without its positions. It goes on from the pages the request has already passed
     * over, unless the document has been edited since, so that each page it needs searched moves it on.
     */
    private fun locate(request: Request, answers: MutableList<Pair<Request, Match?>>): Int {
        val from = request.from
        val p0 = pageOf(from.coerceIn(0, starts[pageCount]))
        if (request.passedAt != edits) {
            request.passed = 0
            request.passedAt = edits
        }
        for (k in request.passed..pageCount) {
            val p = if (request.forward) (p0 + k) % pageCount else ((p0 - k) % pageCount + pageCount) % pageCount
            if (needs(p)) return p
            val n = counts[p]
            request.passed = k + 1
            if (n == 0) continue
            val pos = positions[p]!!
            val indices = if (request.forward) 0 until n else (n - 1 downTo 0)
            for (m in indices) {
                val start = starts[p] + pos[2 * m]
                val wanted =
                    when (k) {
                        0 -> if (request.forward) start >= from else start < from
                        pageCount -> if (request.forward) start < from else start >= from
                        else -> true
                    }
                if (wanted) {
                    answers.add(request to Match(start, start + pos[2 * m + 1]))
                    return -1
                }
            }
        }
        answers.add(request to null)
        return -1
    }

    private fun commit(job: Job) {
        var start = job.start
        var end = job.end
        for (c in changes) {
            val changeEnd = c.offset + c.removed
            if (c.offset <= end + overlap && changeEnd >= start - overlap) return
            if (changeEnd <= start) {
                val delta = c.inserted - c.removed
                start += delta
                end += delta
            }
        }
        val p = pageOf(start)
        if (starts[p] != start || starts[p + 1] != end) return
        if (job.inOrder || start == frontier) {
            frontier = end
            chain = if (changes.isEmpty()) found.chainEnd else -1
        }
        if (counts[p] >= 0 && (counts[p] == 0 || positions[p] != null)) return
        val n = found.count
        counts[p] = n
        if (n > 0 && positions[p] == null && (job.keep || held + n <= budget)) {
            positions[p] = IntArray(2 * n).also {
                for (m in 0 until n) {
                    it[2 * m] = (found.starts[m] - job.start).toInt()
                    it[2 * m + 1] = (found.ends[m] - found.starts[m]).toInt()
                }
            }
            held += n
            if (held > budget) evict(keep = p)
        }
    }

    // Drops the positions of the pages farthest from the screen until a quarter of the budget is free, never those of the pages on
    // screen or of page [keep].
    private fun evict(keep: Int) {
        val focusFrom = if (shownFrom >= 0) shownFrom else frontier
        val focusTo = if (shownFrom >= 0) shownTo else frontier
        fun distance(p: Int): Long = maxOf(0L, starts[p] - focusTo, focusFrom - starts[p + 1])
        val candidates = (0 until pageCount).filter { positions[it] != null && it != keep && distance(it) > 0 }.sortedByDescending(::distance)
        for (p in candidates) {
            if (held <= budget * 3 / 4) break
            held -= positions[p]!!.size / 2
            positions[p] = null
        }
    }

    private fun setPages(pageStarts: LongArray) {
        val length = version.length
        if (pageStarts.isEmpty()) {
            pageCount = 1
            starts = longArrayOf(0, length)
        } else {
            pageCount = pageStarts.size
            starts = pageStarts.copyOf(pageCount + 1).also { it[pageCount] = length }
        }
        counts = IntArray(pageCount) { -1 }
        positions = arrayOfNulls(pageCount)
        held = 0
    }

    // The starts of pages of [pageSize] bytes from [from] until [to].
    private fun split(from: Long, to: Long): LongArray {
        val n = ((to - from + pageSize - 1) / pageSize).toInt()
        return LongArray(n) { from + it.toLong() * pageSize }
    }

    // The page that holds [offset], or the last page for the document's length.
    private fun pageOf(offset: Long): Int {
        var lo = 0
        var hi = pageCount - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo
    }

    companion object {
        const val PAGE_SIZE = 64 * 1024
        const val OVERLAP = 64 * 1024
        const val POSITION_BUDGET = 256 * 1024
    }
}
