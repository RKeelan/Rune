package com.rkeelan.rune.editor.syntax

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Applies syntax highlighting to text by converting tokens to AnnotatedString spans.
 */
class SyntaxHighlighter(
    private val tokenizer: MarkdownTokenizer = MarkdownTokenizer()
) {
    /**
     * Highlight text and return an AnnotatedString with syntax colouring.
     *
     * @param text The plain text to highlight
     * @param isDarkTheme Whether to use dark theme colours
     * @param baseColor The base text colour for non-highlighted text
     * @return AnnotatedString with span styles applied
     */
    suspend fun highlight(
        text: String,
        isDarkTheme: Boolean,
        baseColor: Color
    ): AnnotatedString = withContext(Dispatchers.Default) {
        if (text.isEmpty()) {
            return@withContext AnnotatedString("")
        }

        val tokens = tokenizer.tokenize(text)

        buildAnnotatedString {
            // Start with base text
            append(text)

            // Apply base colour to all text
            addStyle(
                SpanStyle(color = baseColor),
                0,
                text.length
            )

            // Apply token styles (later styles override earlier ones)
            for (token in tokens) {
                val style = TokenStyle.getStyle(token.type, isDarkTheme)
                val start = token.startOffset.coerceIn(0, text.length)
                val end = token.endOffset.coerceIn(0, text.length)
                if (start < end) {
                    addStyle(style, start, end)
                }
            }
        }
    }

    /**
     * Synchronous version for use in composition.
     * Use the suspend version when possible for better performance.
     */
    fun highlightSync(
        text: String,
        isDarkTheme: Boolean,
        baseColor: Color
    ): AnnotatedString {
        if (text.isEmpty()) {
            return AnnotatedString("")
        }

        val tokens = tokenizer.tokenize(text)

        return buildAnnotatedString {
            append(text)

            addStyle(
                SpanStyle(color = baseColor),
                0,
                text.length
            )

            for (token in tokens) {
                val style = TokenStyle.getStyle(token.type, isDarkTheme)
                val start = token.startOffset.coerceIn(0, text.length)
                val end = token.endOffset.coerceIn(0, text.length)
                if (start < end) {
                    addStyle(style, start, end)
                }
            }
        }
    }
}
