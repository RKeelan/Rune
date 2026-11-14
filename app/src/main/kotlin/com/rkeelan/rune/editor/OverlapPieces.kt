package com.rkeelan.rune.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.withTranslation
import com.rkeelan.rune.core.Choice

/**
 * The colours the editor draws overlaps in: the strip above each, its [ground] and its [hairline]s, its [label], its actions, and
 * the [current] one's shade; the user's lines on [yours], beside a bar in [yoursBar]; the other side's on [theirs], beside a bar in
 * [theirsBar], under a [caption]; and the bars at the screen's edge beside lines a merge brought in, [merged], and overlaps
 * settled, [resolved].
 */
data class OverlapColours(
    val ground: Int,
    val hairline: Int,
    val label: Int,
    val action: Int,
    val current: Int,
    val yours: Int,
    val yoursBar: Int,
    val theirs: Int,
    val theirsBar: Int,
    val caption: Int,
    val merged: Int,
    val resolved: Int,
) {
    companion object {
        val DEFAULT =
            OverlapColours(
                Color.LTGRAY, Color.GRAY, Color.DKGRAY, Color.RED, 0x14000000, 0x12ff0000, Color.RED, 0x1f0000ff, Color.BLUE,
                Color.BLUE, Color.BLUE, Color.RED,
            )
    }
}

/** What the editor draws for an overlap between lines of the text, which takes no caret: its strip, or the other side's lines. */
internal sealed class Piece(val number: Int) {
    abstract val height: Int
}

/** The strip above an overlap's lines: "Conflict 2", and Yours, Theirs, and Both, which settle it. */
internal class Strip(number: Int, override val height: Int) : Piece(number)

/**
 * The other side's lines of an overlap, under a [caption], such as "On OneDrive", each laid out in [lines], [pad] pixels from the
 * piece's top and [captionHeight] for the caption, with [gap] below. [more] says how many lines are not laid out, if any are not,
 * beneath those that are, in a row as high as the caption.
 */
internal class Theirs(
    number: Int,
    val caption: String,
    val lines: List<StaticLayout>,
    val pad: Int,
    val captionHeight: Int,
    val gap: Int,
    val more: String? = null,
    /** The text of [lines], with a newline after each that ends a line of the other side's rather than a segment of one. */
    val text: String = "",
    /** Where each of [lines] starts in [text]. */
    val starts: IntArray = IntArray(0),
) : Piece(number) {
    override val height: Int = pad + captionHeight + lines.sumOf { it.height } + (if (more != null) captionHeight else 0) + pad + gap

    /** How far below the piece's top the line [i] is drawn. */
    fun lineTop(i: Int): Int = pad + captionHeight + (0 until i).sumOf { lines[it].height }

    /** The line that holds [position] of [text]: the last that starts at or before it. */
    fun lineOf(position: Int): Int {
        var i = starts.size - 1
        while (i > 0 && starts[i] > position) i--
        return i
    }

    /** [position] of [text] as a character of its line's layout, which a line's ending newline is not part of. */
    fun charOf(position: Int): Int {
        val i = lineOf(position)
        return (position - starts[i]).coerceIn(0, lines[i].text.length)
    }
}

/**
 * Draws the overlaps' pieces, in [colours], with [label] for "Conflict 2", [action] for the strip's actions, and [caption] for the
 * other side's caption, and finds which of the strip's actions a touch lands on. Actions are spaced [actionPad] either side of
 * their labels, and the bars beside the user's lines and the other side's are [bar] wide.
 */
internal class OverlapPainter(
    private val label: TextPaint,
    private val action: TextPaint,
    private val caption: TextPaint,
    private val actionPad: Float,
    private val bar: Float,
) {
    var colours = OverlapColours.DEFAULT
    private val fill = Paint()
    private val path = android.graphics.Path()

    /** The strip's actions from right to left, as each is labelled. */
    private val actions = listOf(Choice.BOTH to "BOTH", Choice.THEIRS to "THEIRS", Choice.YOURS to "YOURS")

    /** The action at [x] on a strip [width] wide whose actions end [end] from its right, or null if none is there. */
    fun actionAt(x: Float, width: Int, end: Float): Choice? {
        var right = width - end
        for ((choice, text) in actions) {
            val left = right - action.measureText(text) - 2 * actionPad
            if (x in left..right) return choice
            right = left
        }
        return null
    }

    /** Draws [strip] across [width] at [top], with its label from [textLeft], its actions ending [end] from its right. */
    fun drawStrip(canvas: Canvas, strip: Strip, top: Float, width: Int, textLeft: Float, end: Float, current: Boolean) {
        val bottom = top + strip.height
        fill.color = colours.ground
        canvas.drawRect(0f, top, width.toFloat(), bottom, fill)
        if (current) {
            fill.color = colours.current
            canvas.drawRect(0f, top, width.toFloat(), bottom, fill)
            fill.color = colours.yoursBar
            canvas.drawRect(0f, top, bar, bottom, fill)
        }
        fill.color = colours.hairline
        canvas.drawRect(0f, top, width.toFloat(), top + 1, fill)
        canvas.drawRect(0f, bottom - 1, width.toFloat(), bottom, fill)
        label.color = colours.label
        canvas.drawText("Conflict ${strip.number}", textLeft, centred(label, top, bottom), label)
        action.color = colours.action
        var right = width - end
        for ((_, text) in actions) {
            val w = action.measureText(text)
            canvas.drawText(text, right - actionPad - w, centred(action, top, bottom), action)
            right -= w + 2 * actionPad
        }
    }

    /** Draws [theirs] across [width] at [top], with its caption and lines from [textLeft]. */
    fun drawTheirs(canvas: Canvas, theirs: Theirs, top: Float, width: Int, textLeft: Float, selection: IntRange? = null, selectionPaint: Paint? = null) {
        val bottom = top + theirs.height - theirs.gap
        fill.color = colours.theirs
        canvas.drawRect(0f, top, width.toFloat(), bottom, fill)
        fill.color = colours.theirsBar
        canvas.drawRect(0f, top, bar, bottom, fill)
        caption.color = colours.caption
        val captionTop = top + theirs.pad
        canvas.drawText(theirs.caption, textLeft, centred(caption, captionTop, captionTop + theirs.captionHeight), caption)
        var y = captionTop + theirs.captionHeight
        val clip = canvas.clipBounds
        for ((i, line) in theirs.lines.withIndex()) {
            if (y < clip.bottom && y + line.height > clip.top) {
                canvas.withTranslation(textLeft, y) {
                    if (selection != null && selectionPaint != null) {
                        val lineEnd = theirs.starts[i] + line.text.length
                        val from = maxOf(selection.first, theirs.starts[i])
                        val to = minOf(selection.last + 1, lineEnd)
                        if (from < to) {
                            path.reset()
                            line.getSelectionPath(from - theirs.starts[i], to - theirs.starts[i], path)
                            drawPath(path, selectionPaint)
                        }
                    }
                    line.draw(this)
                }
            }
            y += line.height
        }
        theirs.more?.let {
            label.color = colours.label
            canvas.drawText(it, textLeft, centred(label, y, y + theirs.captionHeight), label)
        }
    }

    /** The baseline that centres [paint]'s text between [top] and [bottom]. */
    private fun centred(paint: Paint, top: Float, bottom: Float): Float {
        val metrics = paint.fontMetrics
        return (top + bottom) / 2 - (metrics.ascent + metrics.descent) / 2
    }
}
