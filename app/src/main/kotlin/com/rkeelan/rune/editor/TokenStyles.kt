package com.rkeelan.rune.editor

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import com.rkeelan.rune.core.highlight.TokenType

/** The colours highlighting draws in, from the app's Material theme. */
data class HighlightColours(
    /** Headings and their `#` marks. */
    val heading: Int,
    /** Link and image text, and autolinks. */
    val link: Int,
    /** Code spans, fenced and indented code, and a fence's language. */
    val code: Int,
    /** List bullets and numbers, and block quote marks. */
    val marker: Int,
    /** HTML and JSX tags, MDX's `import` and `export` lines, and `{expressions}`. */
    val markup: Int,
    /** Syntax that reads as punctuation: a link's URL, a fence's lines, table pipes, rules, comments, and front matter. */
    val muted: Int,
)

/**
 * How the editor draws each kind of highlighted span: its colour, its weight and slant, and whether it is set in the monospaced
 * font within Markdown's proportional one, at [MONOSPACE_SCALE] of [textSize], the proportional text's size, at which the two
 * look the same size. This is the one place that maps tokens to styles. A span reads its colour from [colours] as it draws, so a
 * change of theme needs no new layout.
 */
class TokenStyles(private val textSize: Float) {
    /** The colours to draw in; until they are set, spans keep the text's colour. */
    var colours: HighlightColours? = null

    private enum class Colour { HEADING, LINK, CODE, MARKER, MARKUP, MUTED }

    private class Style(val colour: Colour?, val bold: Boolean = false, val italic: Boolean = false, val monospace: Boolean = false)

    private val styles = TokenType.entries.map(::styleOf).toTypedArray()

    private fun styleOf(type: TokenType): Style = when (type) {
        TokenType.HEADING_MARKER, TokenType.HEADING -> Style(Colour.HEADING, bold = true)
        TokenType.EMPHASIS -> Style(null, italic = true)
        TokenType.STRONG -> Style(null, bold = true)
        TokenType.CODE_SPAN, TokenType.CODE_BLOCK, TokenType.FENCE_INFO -> Style(Colour.CODE, monospace = true)
        TokenType.FENCE -> Style(Colour.MUTED, monospace = true)
        TokenType.LINK_TEXT, TokenType.IMAGE_TEXT, TokenType.AUTOLINK -> Style(Colour.LINK)
        TokenType.LINK_URL -> Style(Colour.MUTED)
        TokenType.LIST_MARKER, TokenType.QUOTE_MARKER -> Style(Colour.MARKER)
        TokenType.THEMATIC_BREAK, TokenType.TABLE_PIPE, TokenType.TABLE_DELIMITER -> Style(Colour.MUTED)
        TokenType.HTML_COMMENT -> Style(Colour.MUTED, italic = true)
        TokenType.FRONT_MATTER_DELIMITER, TokenType.FRONT_MATTER -> Style(Colour.MUTED)
        TokenType.HTML_TAG, TokenType.JSX_TAG, TokenType.EXPRESSION -> Style(Colour.MARKUP)
        TokenType.ESM -> Style(Colour.MARKUP, monospace = true)
    }

    private fun HighlightColours.of(colour: Colour): Int = when (colour) {
        Colour.HEADING -> heading
        Colour.LINK -> link
        Colour.CODE -> code
        Colour.MARKER -> marker
        Colour.MARKUP -> markup
        Colour.MUTED -> muted
    }

    /** [text] with [spans], triples of char start, end, and [TokenType] ordinal, applied in order; [text] itself if there are none. */
    fun styled(text: String, spans: IntArray?): CharSequence {
        if (spans == null || spans.isEmpty()) return text
        val styled = SpannableString(text)
        for (i in 0 until spans.size / 3) {
            styled.setSpan(TokenSpan(styles[spans[i * 3 + 2]]), spans[i * 3], spans[i * 3 + 1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return styled
    }

    /** A span drawn in [style]. Nested spans apply after the span around them, so a code span in a heading is bold and monospaced. */
    private inner class TokenSpan(private val style: Style) : MetricAffectingSpan() {
        override fun updateMeasureState(paint: TextPaint) = applyFont(paint)

        override fun updateDrawState(paint: TextPaint) {
            applyFont(paint)
            val colours = colours ?: return
            style.colour?.let { paint.color = colours.of(it) }
        }

        private fun applyFont(paint: TextPaint) {
            val old = paint.typeface ?: Typeface.DEFAULT
            val bold = old.isBold || style.bold
            val italic = old.isItalic || style.italic
            val want =
                when {
                    bold && italic -> Typeface.BOLD_ITALIC
                    bold -> Typeface.BOLD
                    italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
            val base = if (style.monospace) Typeface.MONOSPACE else old
            val typeface = if (base === old && want == old.style) old else Typeface.create(base, want)
            paint.typeface = typeface
            // Set rather than scaled, so that monospaced spans nested in one another, such as a fence's language in its line, are
            // the same size.
            if (style.monospace) paint.textSize = textSize * MONOSPACE_SCALE
            // As StyleSpan does, for a font without a bold or italic face.
            if (bold && !typeface.isBold) paint.isFakeBoldText = true
            if (italic && !typeface.isItalic) paint.textSkewX = -0.25f
        }
    }

    private companion object {
        const val MONOSPACE_SCALE = 0.9f
    }
}
