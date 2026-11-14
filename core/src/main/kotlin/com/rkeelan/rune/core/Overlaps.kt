package com.rkeelan.rune.core

/** Bytes [start, end) of a version. */
data class Span(val start: Long, val end: Long)

/**
 * A place where the user's edits and a new version of the file changed the same lines, still to settle: the user's lines, at
 * [start, end) of the version, which are part of its text, and the other side's lines, [theirsLength] bytes at [theirsStart] of
 * the add buffer, which are not. [number] counts the overlaps of a merge from 1, in order, and stays as it is while others settle.
 */
data class Overlap(val number: Int, val start: Long, val end: Long, val theirsStart: Long, val theirsLength: Long)

/** How an [Overlap] is settled: with the user's lines, the other side's, or the user's followed by the other side's. */
enum class Choice { YOURS, THEIRS, BOTH }

/** Lines a merge brought in from the other side, or an overlap settled, at [start, end) of a version, until a save. */
data class Mark(val kind: Kind, val start: Long, val end: Long) {
    enum class Kind { MERGED, RESOLVED }
}

/**
 * The overlaps a version still has to settle, in order, and the [marks] that show what a merge brought in and which overlaps were
 * settled. Each version of a [Document] has its own, which edits move as they move the text, so that Undo and Redo bring back the
 * overlaps a version had.
 */
class Overlaps(val open: List<Overlap>, val marks: List<Mark>) {
    val isEmpty: Boolean get() = open.isEmpty() && marks.isEmpty()

    /**
     * These overlaps and marks in the version [change] makes. The text [change] inserts joins one range at most, so that ranges
     * never come to share bytes: an empty range where it is inserted, or else the range it starts, or the one it falls within; and
     * for a replacement, the range holding the replacement's start. A range that a deletion takes in part shrinks, and one it takes
     * whole becomes empty where it was. The overlaps, and the marks, are each in order and apart, and stay so.
     */
    fun mapped(change: Document.Change): Overlaps {
        if (isEmpty || (change.removed == 0L && change.inserted == 0L)) return this
        val open = map(open.map { it.start to it.end }, change)
        val marks = map(marks.map { it.start to it.end }, change)
        return Overlaps(
            this.open.mapIndexed { i, it -> it.copy(start = open[i].first, end = open[i].second) },
            this.marks.mapIndexed { i, it -> it.copy(start = marks[i].first, end = marks[i].second) },
        )
    }

    /** These overlaps with the one numbered [number], or every one if it is [ALL], settled: each becomes a [Mark.Kind.RESOLVED] mark where it is. */
    fun resolved(number: Int): Overlaps {
        val settling = open.filter { number == ALL || it.number == number }
        if (settling.isEmpty()) return this
        val marks = (marks + settling.map { Mark(Mark.Kind.RESOLVED, it.start, it.end) }).sortedBy { it.start }
        return Overlaps(open - settling.toSet(), marks)
    }

    /** These overlaps without their marks, as a save leaves them. */
    fun withoutMarks(): Overlaps = if (marks.isEmpty()) this else Overlaps(open, emptyList())

    override fun equals(other: Any?) = other is Overlaps && open == other.open && marks == other.marks

    override fun hashCode() = open.hashCode() * 31 + marks.hashCode()

    override fun toString() = "Overlaps(open=$open, marks=$marks)"

    companion object {
        val NONE = Overlaps(emptyList(), emptyList())

        /**
         * The number that [resolved] takes for every open overlap. Nothing in Rune settles every overlap at once, but journals written
         * by Rune 0.1.2 or earlier may record it, and replaying a journal reads it.
         */
        const val ALL = -1

        /** [ranges], in order and apart, in the version [change] makes (see [mapped]). */
        private fun map(ranges: List<Pair<Long, Long>>, change: Document.Change): List<Pair<Long, Long>> {
            val offset = change.offset
            val removedEnd = offset + change.removed
            val insertedEnd = offset + change.inserted
            val delta = change.inserted - change.removed
            // The range the inserted text joins, if any.
            val owner =
                if (change.removed == 0L) {
                    ranges.indexOfFirst { it.first == offset && it.second == offset }.takeIf { it >= 0 }
                        ?: ranges.indexOfFirst { it.first == offset }.takeIf { it >= 0 }
                        ?: ranges.indexOfFirst { it.first < offset && offset < it.second }.takeIf { it >= 0 }
                } else {
                    ranges.indexOfFirst { it.first <= offset && offset < it.second }.takeIf { it >= 0 }
                }
            // A position within the change goes before the inserted text in a range before the owner, and after it in one after.
            return ranges.mapIndexed { i, (start, end) ->
                val newStart =
                    when {
                        start < offset -> start
                        start > removedEnd -> start + delta
                        owner != null && i <= owner -> offset
                        else -> insertedEnd
                    }
                val newEnd =
                    when {
                        end < offset -> end
                        end > removedEnd -> end + delta
                        owner != null && i >= owner -> insertedEnd
                        else -> offset
                    }
                newStart to maxOf(newStart, newEnd)
            }
        }
    }
}
