package com.rkeelan.rune.core.highlight

import com.rkeelan.rune.core.PageCache
import com.rkeelan.rune.core.PieceTree

/**
 * Highlights a document a run of lines at a time, keeping enough lexer state that a line never needs more than about a page of
 * the document before it lexed, and that an edit re-lexes only the lines whose state it changed. Not thread-safe: [Highlighter]
 * runs it on one background thread.
 *
 * It keeps three things, all at line starts and in byte offsets of the current version:
 * - Checkpoints: the state at the first line start in each page of [pageSize] bytes, from the start of the document as far as
 *   lexing has reached, so that lexing a line starts from at most a page before it.
 * - The window: the lines of the last request, with their spans, so that a request after an edit lexes only the changed lines.
 * - Dirty points: offsets of edits whose effect on the states after them is not yet known. A checkpoint or window line at or
 *   before the first dirty point is correct; one after it holds the state from before the edit, shifted with the bytes after it.
 *
 * Re-lexing from before a dirty point compares each new state with the old one at the same line start, and stops at the first
 * that matches, since the bytes after that line are unchanged and so is everything lexed from them.
 */
class HighlightEngine(val dialect: Dialect, version: PieceTree, private val pageSize: Int = PageCache.DEFAULT_PAGE_SIZE) {
    var version: PieceTree = version
        private set

    /** Whether the checkpoints reach the end of the document, so that a request anywhere is exact. */
    var complete = false
        private set

    /** The number of lines lexed so far, for tests and measurement. */
    var linesLexed = 0L
        private set

    /** The number of checkpoints held. */
    val checkpointCount: Int get() = cpCount

    private val lexer = MarkdownLexer(dialect)
    private val sink = SpanSink()
    private val reader = LineReader()

    private var cpOffset = LongArray(64)
    private var cpState = arrayOfNulls<LineState>(64)
    private var cpCount = 0
    private var window = ArrayList<LexedLine>()
    private val dirty = ArrayList<Long>()

    init {
        reset(version)
    }

    /** Forgets everything, for a [version] reached by a change that was not reported as an edit. */
    fun reset(version: PieceTree) {
        this.version = version
        cpCount = 0
        setCheckpoint(0, LineState.START)
        window = ArrayList()
        dirty.clear()
        complete = false
    }

    /**
     * Records that [version] replaced [removed] bytes at [offset] of the previous version with [inserted] bytes. An edit that
     * removes and inserts nothing says that [version] holds the same bytes, as after a save, and keeps everything.
     */
    fun edit(version: PieceTree, offset: Long, removed: Long, inserted: Long) {
        if (removed == 0L && inserted == 0L) {
            require(version.length == this.version.length) { "A version with the same bytes has a different length" }
            this.version = version
            return
        }
        require(offset >= 0 && removed >= 0 && inserted >= 0 && offset + removed <= this.version.length) { "Edit outside the document" }
        val editEnd = offset + removed
        val delta = inserted - removed
        // A state at or before the edit depends only on the bytes before it, which are unchanged.
        var n = 0
        for (i in 0 until cpCount) {
            val at = cpOffset[i]
            if (at > offset && at <= editEnd) continue
            cpOffset[n] = if (at > editEnd) at + delta else at
            cpState[n] = cpState[i]
            n++
        }
        for (i in n until cpCount) cpState[i] = null
        cpCount = n
        val kept = ArrayList<LexedLine>(window.size)
        for (line in window) {
            val overlaps = line.start <= editEnd && (offset < line.start + line.length || (line.last && offset == line.start + line.length))
            if (overlaps) continue
            if (line.start > editEnd) line.start += delta
            kept.add(line)
        }
        window = kept
        for (i in dirty.indices) {
            val d = dirty[i]
            dirty[i] = if (d > editEnd) {
                d + delta
            } else if (d > offset) {
                offset
            } else {
                d
            }
        }
        dirty.add(offset)
        dirty.sort()
        var w = 0
        for (i in dirty.indices) if (w == 0 || dirty[w - 1] != dirty[i]) dirty[w++] = dirty[i]
        while (dirty.size > w) dirty.removeAt(dirty.size - 1)
        this.version = version
    }

    /**
     * Highlights [count] lines from [start], which must be the offset of a line start in [version], returning fewer at the end
     * of the document. Returns null if [cancelled] becomes true first. The result is exact if the lexer has reached within
     * about a page of [start]; otherwise it assumes the state at [start] and says so.
     */
    fun highlight(start: Long, count: Int, cancelled: () -> Boolean = { false }): HighlightResult? {
        require(start in 0..version.length) { "Line start $start is outside the document" }
        val from = verifiedFloor(start)
        if (from != NO_ENTRY && start - entryOffset(from) <= MAX_GAP_PAGES * pageSize) {
            val lines = ArrayList<LexedLine>()
            if (!walk(entryOffset(from), entryState(from), lines, start, count + 1, Long.MAX_VALUE, false, cancelled, cached = true)) return null
            window = lines
            return build(start, lines, count, exact = true)
        }
        val lines = approximate(start, count + 1, cancelled) ?: return null
        return build(start, lines, count, exact = false)
    }

    /** Whether a request at [start] would now be exact. */
    fun canBeExact(start: Long): Boolean {
        val from = verifiedFloor(start)
        return from != NO_ENTRY && start - entryOffset(from) <= MAX_GAP_PAGES * pageSize
    }

    /** Whether background work remains: edits whose effect is not yet known, or the rest of the document to checkpoint. */
    val hasWork: Boolean get() = dirty.isNotEmpty() || !complete

    /**
     * Lexes about [budget] bytes in the background, without spans: first settling the effect of edits, then extending the
     * checkpoints towards the end of the document. Reads bypass the page cache. Returns whether work remains.
     */
    fun advance(budget: Long): Boolean {
        if (dirty.isNotEmpty()) {
            val from = verifiedFloor(dirty[0])
            walk(entryOffset(from), entryState(from), null, Long.MAX_VALUE, 0, budget, true, { false }, cached = false)
        } else if (!complete) {
            val from = verifiedFloor(Long.MAX_VALUE)
            walk(entryOffset(from), entryState(from), null, Long.MAX_VALUE, 0, budget, false, { false }, cached = false)
        }
        return hasWork
    }

    /**
     * Lexes line by line from [from], a line start whose [state0] is correct, adding the lines from [collectFrom] on to [out], with
     * their spans, until there are [collectCount] of them, [budget] bytes have been lexed, or the end of the document. With no
     * [out], it keeps no lines and lexes no spans. On the way it refreshes checkpoints, reuses window lines whose start state is
     * unchanged, and settles dirty points. Returns false if [cancelled] became true first.
     */
    private fun walk(
        from: Long,
        state0: LineState,
        out: ArrayList<LexedLine>?,
        collectFrom: Long,
        collectCount: Int,
        budget: Long,
        stopWhenSettled: Boolean,
        cancelled: () -> Boolean,
        cached: Boolean,
    ): Boolean {
        reader.begin(version, cached)
        var pos = from
        var state = state0
        var unsettled = false
        var lexed = 0L
        var reachedEnd = false
        var outOfBudget = false
        var wasCancelled = false
        while (true) {
            while (dirty.isNotEmpty() && dirty[0] < pos) {
                dirty.removeAt(0)
                unsettled = true
            }
            if (unsettled) {
                val old = oldStateAt(pos)
                if (old == state) {
                    unsettled = false
                    if (stopWhenSettled) break
                } else {
                    forget(pos)
                }
            }
            if (out != null && out.size >= collectCount && pos >= collectFrom) break
            if (lexed >= budget) {
                outOfBudget = true
                break
            }
            if (cancelled()) {
                wasCancelled = true
                break
            }
            if (!unsettled && pos < collectFrom) {
                // Everything before the next dirty point is correct, so skip ahead to the last state known there.
                val target = minOf(collectFrom, if (dirty.isEmpty()) Long.MAX_VALUE else dirty[0])
                val e = verifiedFloor(target)
                if (e >= 0 && entryOffset(e) > pos) {
                    pos = entryOffset(e)
                    state = entryState(e)
                    continue
                }
            }
            val collecting = if (pos >= collectFrom) out else null
            val reuse = if (unsettled) null else windowAt(pos)?.takeIf { it.startState == state }
            val next: Long
            val last: Boolean
            val end: LineState
            if (reuse != null) {
                collecting?.add(reuse)
                next = reuse.start + reuse.length
                last = reuse.last
                end = reuse.endState
            } else {
                reader.line(pos)
                end = lexer.lex(reader.bytes, reader.from, reader.to, state, if (collecting != null) sink else null)
                linesLexed++
                next = reader.next
                last = reader.last
                lexed += next - pos
                if (collecting != null) {
                    val pipes = if (lexer.pipeCount > 0) lexer.pipes.copyOf(lexer.pipeCount) else null
                    collecting.add(
                        LexedLine(pos, next - pos, last, state, end, lexer.block, lexer.hint, sink.toArray(), lexer.textStart, lexer.textEnd, pipes),
                    )
                }
            }
            noteCheckpoint(pos, state)
            if (last) {
                reachedEnd = true
                break
            }
            pos = next
            state = end
        }
        if (reachedEnd) {
            // Everything to the end has been lexed from a correct state.
            dirty.clear()
            complete = true
        } else if (unsettled || outOfBudget) {
            // Keep a checkpoint where lexing stopped, so that the next pass resumes there even if the last line was longer than
            // the budget, and if the effect of an edit is still unknown, move its dirty point here: the states before are now
            // correct.
            setCheckpoint(pos, state)
            if (unsettled && (dirty.isEmpty() || dirty[0] != pos)) dirty.add(0, pos)
        }
        return !wasCancelled
    }

    /** Lexes from [start], assuming its state, without keeping anything. */
    private fun approximate(start: Long, count: Int, cancelled: () -> Boolean): ArrayList<LexedLine>? {
        val near = floorAny(start)
        var state = if (start == 0L) LineState.START else LineState.NONE
        var pos = start
        if (near != NO_ENTRY && start - entryOffset(near) <= MAX_GAP_PAGES * pageSize) {
            // A state from before an edit, close by, is a better guess than none.
            pos = entryOffset(near)
            state = entryState(near)
        }
        reader.begin(version, cached = true)
        val out = ArrayList<LexedLine>()
        while (out.size < count) {
            if (cancelled()) return null
            val collecting = pos >= start
            reader.line(pos)
            val end = lexer.lex(reader.bytes, reader.from, reader.to, state, if (collecting) sink else null)
            linesLexed++
            if (collecting) {
                val pipes = if (lexer.pipeCount > 0) lexer.pipes.copyOf(lexer.pipeCount) else null
                out.add(
                    LexedLine(
                        pos, reader.next - pos, reader.last, state, end, lexer.block, lexer.hint, sink.toArray(), lexer.textStart, lexer.textEnd,
                        pipes,
                    ),
                )
            }
            if (reader.last) break
            pos = reader.next
            state = end
        }
        return out
    }

    /** The result's lines, with what each line's successor says about it: a setext underline or a table's delimiter row. */
    private fun build(start: Long, lines: List<LexedLine>, count: Int, exact: Boolean): HighlightResult {
        val result = ArrayList<HighlightedLine>(minOf(count, lines.size))
        for (i in 0 until minOf(count, lines.size)) {
            val line = lines[i]
            val hint = if (i + 1 < lines.size) lines[i + 1].hint else LineHint.NONE
            var spans = line.spans
            var block = line.block
            val paragraph = line.endState.container == Container.PARAGRAPH || line.endState.container == Container.PARAGRAPH_WITH_PIPE
            if (paragraph && (hint == LineHint.SETEXT_1 || hint == LineHint.SETEXT_2)) {
                spans = withSpans(spans, intArrayOf(line.textStart, line.textEnd, TokenType.HEADING.ordinal))
                if (block == BlockKind.PARAGRAPH) block = BlockKind.HEADING
            } else if (hint == LineHint.TABLE_DELIMITER && line.pipes != null) {
                val extra = IntArray(line.pipes.size * 3)
                for (k in line.pipes.indices) {
                    extra[k * 3] = line.pipes[k]
                    extra[k * 3 + 1] = line.pipes[k] + 1
                    extra[k * 3 + 2] = TokenType.TABLE_PIPE.ordinal
                }
                spans = withSpans(spans, extra)
                if (block == BlockKind.PARAGRAPH) block = BlockKind.TABLE
            }
            result.add(HighlightedLine(line.start, line.length, line.startState, block, spans))
        }
        return HighlightResult(version, start, result, exact)
    }

    private fun withSpans(spans: IntArray, extra: IntArray): IntArray {
        sink.clear(0)
        for (k in 0 until spans.size / 3) sink.add(spans[k * 3], spans[k * 3 + 1], TokenType.all[spans[k * 3 + 2]])
        for (k in 0 until extra.size / 3) sink.add(extra[k * 3], extra[k * 3 + 1], TokenType.all[extra[k * 3 + 2]])
        return sink.toArray()
    }

    // Entries are checkpoints and window lines together: a checkpoint's index, or -2 minus a window line's index. NO_ENTRY is
    // neither.

    private fun entryOffset(e: Int): Long = if (e >= 0) cpOffset[e] else window[-2 - e].start

    private fun entryState(e: Int): LineState = if (e >= 0) cpState[e]!! else window[-2 - e].startState

    /** The last entry at or before [at] that is known correct: at or before the first dirty point. -1 if there is none. */
    private fun verifiedFloor(at: Long): Int = floorAny(if (dirty.isEmpty()) at else minOf(at, dirty[0]))

    /** The last entry at or before [at], correct or not, or -1. */
    private fun floorAny(at: Long): Int {
        val c = cpFloor(at)
        val w = windowFloor(at)
        if (w < 0) return c
        if (c < 0 || window[w].start > cpOffset[c]) return -2 - w
        return c
    }

    private fun oldStateAt(pos: Long): LineState? {
        windowAt(pos)?.let { return it.startState }
        val c = cpFloor(pos)
        return if (c >= 0 && cpOffset[c] == pos) cpState[c] else null
    }

    /** Drops what is known at [pos], which re-lexing has found to be wrong. */
    private fun forget(pos: Long) {
        val w = windowFloor(pos)
        if (w >= 0 && window[w].start == pos) window.removeAt(w)
    }

    private fun windowAt(pos: Long): LexedLine? {
        val w = windowFloor(pos)
        return if (w >= 0 && window[w].start == pos) window[w] else null
    }

    private fun windowFloor(at: Long): Int {
        var lo = 0
        var hi = window.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (window[mid].start <= at) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    private fun cpFloor(at: Long): Int {
        var lo = 0
        var hi = cpCount - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cpOffset[mid] <= at) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    /** Records the state at line start [pos] if it is the first line start reached in its page, or refreshes a checkpoint there. */
    private fun noteCheckpoint(pos: Long, state: LineState) {
        val c = cpFloor(pos)
        if (c >= 0 && cpOffset[c] == pos) {
            cpState[c] = state
        } else if (c < 0 || cpOffset[c] / pageSize < pos / pageSize) {
            insertCheckpoint(c + 1, pos, state)
        }
    }

    private fun setCheckpoint(pos: Long, state: LineState) {
        val c = cpFloor(pos)
        if (c >= 0 && cpOffset[c] == pos) cpState[c] = state else insertCheckpoint(c + 1, pos, state)
    }

    private fun insertCheckpoint(at: Int, pos: Long, state: LineState) {
        if (cpCount == cpOffset.size) {
            cpOffset = cpOffset.copyOf(cpCount * 2)
            cpState = cpState.copyOf(cpCount * 2)
        }
        System.arraycopy(cpOffset, at, cpOffset, at + 1, cpCount - at)
        System.arraycopy(cpState, at, cpState, at + 1, cpCount - at)
        cpOffset[at] = pos
        cpState[at] = state
        cpCount++
    }

    private companion object {
        // A request lexes at most this many pages before its first line; further than that, it assumes the state.
        const val MAX_GAP_PAGES = 2

        const val NO_ENTRY = -1
    }
}
