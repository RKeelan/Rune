package com.rkeelan.rune.editor.syntax

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

/**
 * VisualTransformation that applies Markdown/MDX syntax highlighting.
 */
class SyntaxHighlightTransformation(
    private val isDarkTheme: Boolean,
    private val baseColor: Color
) : VisualTransformation {

    private val highlighter = SyntaxHighlighter()

    override fun filter(text: AnnotatedString): TransformedText {
        val highlighted = highlighter.highlightSync(
            text = text.text,
            isDarkTheme = isDarkTheme,
            baseColor = baseColor
        )

        return TransformedText(
            text = highlighted,
            offsetMapping = OffsetMapping.Identity
        )
    }
}
