package com.rkeelan.rune.core

/**
 * A line break is LF, and CR LF counts as one break, which nothing splits: no caret or selection end rests between the CR and its
 * LF, and an edit removes both or neither. These answer that for text the keyboard holds, in UTF-16 indices.
 */
object LineBreaks {
    const val LF = '\n'.code.toByte()
    const val CR = '\r'.code.toByte()

    /** Whether [index] falls between the CR and the LF of a CR LF in [text]. */
    fun splits(text: CharSequence, index: Int): Boolean = index > 0 && index < text.length && text[index - 1] == '\r' && text[index] == '\n'

    /**
     * The range [start] until [end] of [text], either way round, widened to take whole any CR LF it would split, so that replacing
     * it removes both bytes or neither. An empty range between a CR and its LF moves before the CR.
     */
    fun widened(text: CharSequence, start: Int, end: Int): Pair<Int, Int> {
        val from = minOf(start, end)
        val to = maxOf(start, end)
        if (from == to) return if (splits(text, from)) from - 1 to from - 1 else from to to
        return (if (splits(text, from)) from - 1 else from) to (if (splits(text, to)) to + 1 else to)
    }

    /**
     * Where a caret or a selection end that is put at [index], having been at [from], rests: at [index], unless that is between a
     * CR and its LF, when it goes on past the LF if it came from the CR or before it, as a step right does, and otherwise back
     * before the CR.
     */
    fun stepped(text: CharSequence, index: Int, from: Int): Int = when {
        !splits(text, index) -> index
        from in 0 until index -> index + 1
        else -> index - 1
    }

    /**
     * [text] with each of its line breaks, LF or CR LF, as [lineBreak], and where [cursor], an index into [text], falls in it. A
     * cursor between a CR and its LF goes before the break. A CR not followed by LF is not a line break, and stays as it is.
     */
    fun converted(text: String, lineBreak: String, cursor: Int = text.length): Pair<String, Int> {
        val out = StringBuilder(text.length)
        var at = -1
        var i = 0
        while (i < text.length) {
            if (at < 0 && i >= cursor) at = out.length
            when {
                text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n' -> {
                    if (at < 0 && cursor == i + 1) at = out.length
                    out.append(lineBreak)
                    i += 2
                }

                text[i] == '\n' -> {
                    out.append(lineBreak)
                    i++
                }

                else -> out.append(text[i++])
            }
        }
        return out.toString() to if (at < 0) out.length else at
    }
}
