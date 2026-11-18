package com.rkeelan.rune.core

/** How far apart tab stops are, in spaces: the editor lays tabs out at these stops, and an empty nested item outdents to one. */
const val TAB_SPACES = 4

/** What Enter does in a Markdown list item or block quote, rather than typing a plain newline. */
sealed interface ListEnter {
    /** Types [text], a newline followed by the next item's or quote line's prefix, in place of the selection. */
    data class Continue(val text: String) : ListEnter

    /** Replaces the cursor's line, from its start to the end of the selection, with [text]: the item outdented, or its prefix removed. */
    data class Rewrite(val text: String) : ListEnter
}

/**
 * Decides what Enter does in Markdown. A list item continues as another item: a bullet (`-`, `*`, `+`) as the same bullet, a
 * number (`N.` or `N)`) as N+1, and a task (`[ ]` or `[x]`) as an open task. A quoted line continues as a quoted line, at any depth
 * of `>`. Enter on an empty item that is indented outdents it to its parent's indentation, and on an empty item that is not, or
 * an empty quoted line, removes the item's marker or the innermost `>`, leaving its line empty.
 */
object ListContinuation {
    // A line's quote markers, with any indentation before each; the indentation of the item within its quote; the marker, a bullet
    // or a number and its delimiter; the space after the marker; a task box; and the item's text.
    private val ITEM = Regex("""^((?:[ \t]*>[ ]?)*)([ \t]*)(?:([-*+])|(\d{1,9})([.)]))([ \t]+)(\[[ xX]](?:[ \t]+|$))?(.*)$""")
    internal val QUOTED = Regex("""^((?:[ \t]*>[ ]?)+)(.*)$""")
    private val INNERMOST_QUOTE = Regex(""">[ ]?$""")
    private val THEMATIC_BREAK = Regex("""^([-*_])(?:[ \t]*\1){2,}[ \t]*$""")

    internal class Item(match: MatchResult) {
        val container: String = match.groupValues[1]
        val indent: String = match.groupValues[2]
        val bullet: String = match.groupValues[3]
        val number: String = match.groupValues[4]
        val delimiter: String = match.groupValues[5]
        val gap: String = match.groupValues[6]
        val box: String = match.groupValues[7]
        val text: String = match.groupValues[8]
        val depth: Int = container.count { it == '>' }
        val width: Int = width(indent)

        /** The columns from the container to the item's text, past the marker and the space after it, but not the task box. */
        val contentColumn: Int get() = width(indent + bullet + number + delimiter + gap)
    }

    /**
     * What Enter does with the cursor, or the selection's start, at the end of [before], which holds the cursor's line from its
     * start, and may hold lines before it, among which an empty nested item looks for its parent. [restBlank] says whether the
     * line holds only spaces and tabs after the selection. Returns null where Enter types a plain newline.
     */
    fun enter(before: CharSequence, restBlank: Boolean): ListEnter? {
        val lineStart = before.lastIndexOf('\n') + 1
        val line = before.substring(lineStart)
        val item = parse(line)
        if (item == null) {
            val quote = QUOTED.find(line) ?: return null
            val container = quote.groupValues[1]
            if (quote.groupValues[2].isNotBlank() || !restBlank) return ListEnter.Continue("\n$container")
            return ListEnter.Rewrite(container.replace(INNERMOST_QUOTE, ""))
        }
        if (item.text.isNotBlank() || !restBlank) return ListEnter.Continue("\n" + item.container + item.indent + next(item))
        if (item.width == 0) return ListEnter.Rewrite(item.container)
        val indent = parentIndent(before, lineStart, item) ?: shallower(item.indent)
        return ListEnter.Rewrite(item.container + indent + line.substring(item.container.length + item.indent.length))
    }

    internal fun parse(line: String): Item? {
        val item = ITEM.find(line)?.let(::Item) ?: return null
        // A line of three or more `-` or `*` is a thematic break, not an item.
        if (item.bullet.isNotEmpty() && THEMATIC_BREAK.matches(line.substring(item.container.length + item.indent.length))) return null
        return item
    }

    /** The marker, space, and task box that start the item after [item]. */
    private fun next(item: Item): String {
        val marker =
            if (item.bullet.isNotEmpty()) {
                item.bullet
            } else {
                (item.number.toLong() + 1).toString().padStart(item.number.length, '0') + item.delimiter
            }
        val box = if (item.box.isEmpty()) "" else "[ ]" + item.box.substring(3).ifEmpty { " " }
        return marker + item.gap + box
    }

    /**
     * The indentation of [item]'s parent: the nearest item above it, at the same depth of quotes, that is indented less. Returns
     * null if none is found before an unindented line that is not an item, which ends the list, or before the text runs out.
     */
    internal fun parentIndent(before: CharSequence, lineStart: Int, item: Item): String? {
        var end = lineStart - 1
        while (end > 0) {
            val start = before.lastIndexOf('\n', end - 1) + 1
            val line = before.substring(start, end)
            end = start - 1
            val above = parse(line)
            if (above != null) {
                if (above.depth != item.depth) return null
                if (above.width < item.width) return above.indent
                continue
            }
            val quote = QUOTED.find(line)
            val depth = quote?.groupValues?.get(1)?.count { it == '>' } ?: 0
            val text = quote?.groupValues?.get(2) ?: line
            if (text.isBlank()) continue
            if (depth != item.depth || width(text.takeWhile { it == ' ' || it == '\t' }) == 0) return null
        }
        return null
    }

    /** [indent] cut back to the tab stop before its end, padded with spaces if cutting a tab overshoots the stop. */
    internal fun shallower(indent: String): String = cut(indent, (width(indent) - 1) / TAB_SPACES * TAB_SPACES)

    /** [indent] cut back to [target] columns, padded with spaces if cutting a tab overshoots them. */
    internal fun cut(indent: String, target: Int): String {
        var kept = 0
        while (kept < indent.length && width(indent.substring(0, kept + 1)) <= target) kept++
        val prefix = indent.substring(0, kept)
        return prefix + " ".repeat(target - width(prefix))
    }

    /** The columns [indent] spans, with each tab advancing to the next stop. */
    internal fun width(indent: String): Int {
        var column = 0
        for (c in indent) column = if (c == '\t') (column / TAB_SPACES + 1) * TAB_SPACES else column + 1
        return column
    }
}
