package com.rkeelan.rune.core

/**
 * What Tab or Shift+Tab does to Markdown list items: [text] in place of the given text's [start] until [end], after which
 * [selectionStart] until [selectionEnd] is selected. Offsets are in the text given to [ListIndent.tab].
 */
data class ListTab(val start: Int, val end: Int, val text: String, val selectionStart: Int, val selectionEnd: Int)

/**
 * Decides what Tab and Shift+Tab do in Markdown. With the cursor right after an item's marker and the space after it, or after its
 * task box, Tab nests the item under the item above it that it can become a child of: its previous sibling, the nearest item above
 * it at its depth of quotes that is indented no more than it is. The item moves to that sibling's content column, so that under
 * `- ` it moves two columns and under `1. ` three. An item that is already that item's child stays as it is. An item above which
 * the list holds only deeper items lines up with the shallowest of them, and one with no item above it at all moves [TAB_SPACES]
 * columns. Shift+Tab outdents the item to its parent's indentation, as Backspace does at the start of its text, or, with no parent,
 * [TAB_SPACES] columns, so that it undoes what Tab did. A selection across lines nests or outdents every item line in it by the
 * columns its shallowest item moves, so that the items keep their places relative to one another. Indentation is added as spaces,
 * and items are not renumbered.
 */
object ListIndent {
    private class Line(val start: Int, val end: Int, val item: ListContinuation.Item?)

    /**
     * What Tab, or Shift+Tab if [outdent], does with [from] until [to] selected in [text], which starts at the start of a line and
     * holds the selection's lines, and may hold lines before them, among which an item looks for the item above it. Returns null
     * where the cursor is not right after an item's marker, or the selection holds no item line, or lies within one line, so that
     * Tab types as it otherwise would. Where it is, but the items cannot move, the text is left as it is.
     */
    fun tab(text: CharSequence, from: Int, to: Int, outdent: Boolean): ListTab? {
        val s = text.toString()
        if (from == to) return atMarker(s, from, outdent)
        if (s.indexOf('\n', from) in from until to) return lines(s, from, to, outdent)
        return null
    }

    private fun lineAt(text: String, at: Int): Line {
        val start = text.lastIndexOf('\n', at - 1) + 1
        val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        return Line(start, end, ListContinuation.parse(text.substring(start, end)))
    }

    private fun atMarker(text: String, at: Int, outdent: Boolean): ListTab? {
        val line = lineAt(text, at)
        val item = line.item ?: return null
        val markerEnd = item.container.length + item.indent.length + item.bullet.length + item.number.length + item.delimiter.length + item.gap.length
        val column = at - line.start
        if (column != markerEnd && column != markerEnd + item.box.length) return null
        val indentStart = line.start + item.container.length
        val indent = (if (outdent) outdented(text, line, item) else nested(text, line, item)) ?: return ListTab(at, at, "", at, at)
        val replaced = indent + text.substring(indentStart + item.indent.length, at)
        val cursor = indentStart + replaced.length
        return ListTab(indentStart, at, replaced, cursor, cursor)
    }

    private fun lines(text: String, from: Int, to: Int, outdent: Boolean): ListTab? {
        // A selection that starts at the end of a line selects none of it, and one that ends at the start of a line none of that.
        val first = if (text.startsWith("\n", from) || text.startsWith("\r\n", from)) text.indexOf('\n', from) + 1 else from
        val last = if (text[to - 1] == '\n') to - 1 else to
        if (first > last) return null
        val lines = ArrayList<Line>()
        var at = text.lastIndexOf('\n', first - 1) + 1
        while (true) {
            val line = lineAt(text, at)
            lines += line
            if (line.end >= last) break
            at = line.end + 1
        }
        val shallowest = lines.filter { it.item != null }.minByOrNull { it.item!!.width } ?: return null
        val item = shallowest.item!!
        val target = (if (outdent) outdented(text, shallowest, item) else nested(text, shallowest, item)) ?: return ListTab(from, from, "", from, to)
        val columns = ListContinuation.width(target) - item.width
        val start = lines.first().start
        val end = lines.last().end
        val replaced = StringBuilder()
        // Where each line's indentation starts and ends, before and after; a line that is not an item has none, at its start.
        val indents = ArrayList<IntArray>()
        for (line in lines) {
            val newStart = start + replaced.length
            val lineText = text.substring(line.start, line.end)
            val each = line.item
            if (each == null) {
                replaced.append(lineText)
                indents += intArrayOf(line.start, line.start, newStart, newStart)
            } else {
                val indent = if (columns < 0) ListContinuation.cut(each.indent, maxOf(0, each.width + columns)) else each.indent + " ".repeat(columns)
                replaced.append(each.container).append(indent).append(lineText, each.container.length + each.indent.length, lineText.length)
                val oldIndentStart = line.start + each.container.length
                indents +=
                    intArrayOf(
                        oldIndentStart,
                        oldIndentStart + each.indent.length,
                        newStart + each.container.length,
                        newStart + each.container.length + indent.length,
                    )
            }
            if (line !== lines.last()) replaced.append('\n')
        }

        // Where an offset lands: before the selection's lines, or before a line's indentation, it stays; after it, it moves with the
        // text; within it, it stays in place, or at its end should the indentation now end before it.
        fun moved(offset: Int): Int {
            if (offset < start) return offset
            if (offset >= end) return offset - end + start + replaced.length
            val i = lines.indexOfLast { it.start <= offset }
            val (oldStart, oldEnd, newStart, newEnd) = indents[i].toList()
            return when {
                offset <= oldStart -> offset - lines[i].start + (newStart - (oldStart - lines[i].start))
                offset >= oldEnd -> offset - oldEnd + newEnd
                else -> minOf(newStart + (offset - oldStart), newEnd)
            }
        }
        return ListTab(start, end, replaced.toString(), moved(from), moved(to))
    }

    /**
     * The indentation [item] on [line] outdents to: its parent's, or [TAB_SPACES] columns less with none; null if it is not
     * indented.
     */
    private fun outdented(text: String, line: Line, item: ListContinuation.Item): String? {
        if (item.width == 0) return null
        return ListContinuation.parentIndent(text, line.start, item) ?: ListContinuation.cut(item.indent, maxOf(0, item.width - TAB_SPACES))
    }

    /**
     * The indentation [item] on [line] nests to: the content column of its previous sibling, the nearest item above it at the same
     * depth of quotes indented no more than it is; or, with none before the list ends, the indentation of the shallowest item above
     * it, or [TAB_SPACES] columns more if there is none. Null if the item is already its previous sibling's child.
     */
    private fun nested(text: String, line: Line, item: ListContinuation.Item): String? {
        var deeper = Int.MAX_VALUE
        var end = line.start - 1
        while (end > 0) {
            val start = text.lastIndexOf('\n', end - 1) + 1
            val above = text.substring(start, end)
            end = start - 1
            val other = ListContinuation.parse(above)
            if (other != null) {
                if (other.depth != item.depth) break
                if (other.width <= item.width) {
                    if (item.width >= other.contentColumn) return null
                    return item.indent + " ".repeat(other.contentColumn - item.width)
                }
                deeper = minOf(deeper, other.width)
                continue
            }
            // A line of an item's text, indented under it, belongs to the list; one that is not indented ends it.
            val quote = ListContinuation.QUOTED.find(above)
            val depth = quote?.groupValues?.get(1)?.count { it == '>' } ?: 0
            val content = quote?.groupValues?.get(2) ?: above
            if (content.isBlank()) continue
            if (depth != item.depth || ListContinuation.width(content.takeWhile { it == ' ' || it == '\t' }) == 0) break
        }
        val columns = if (deeper == Int.MAX_VALUE) TAB_SPACES else deeper - item.width
        return item.indent + " ".repeat(columns)
    }
}
