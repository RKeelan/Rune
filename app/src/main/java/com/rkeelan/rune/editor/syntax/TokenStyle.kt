package com.rkeelan.rune.editor.syntax

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight

/**
 * Types of syntax tokens recognized in Markdown/MDX.
 */
enum class TokenType {
    HEADING,
    BOLD,
    ITALIC,
    BOLD_ITALIC,
    CODE_INLINE,
    CODE_BLOCK,
    LINK,
    LINK_URL,
    IMAGE,
    BLOCKQUOTE,
    LIST_MARKER,
    HORIZONTAL_RULE,
    STRIKETHROUGH,
    // MDX-specific
    JSX_TAG,
    IMPORT_EXPORT
}

/**
 * A syntax token with its position and type.
 */
data class SyntaxToken(
    val type: TokenType,
    val startOffset: Int,
    val endOffset: Int
)

/**
 * Provides colour schemes for syntax highlighting in light and dark modes.
 */
object TokenStyle {

    // Light mode colours
    private val lightHeading = Color(0xFF1565C0)       // Blue
    private val lightBold = Color(0xFF000000)          // Black
    private val lightItalic = Color(0xFF424242)        // Dark grey
    private val lightCode = Color(0xFFD32F2F)          // Red
    private val lightLink = Color(0xFF0277BD)          // Light blue
    private val lightLinkUrl = Color(0xFF7B1FA2)       // Purple
    private val lightBlockquote = Color(0xFF558B2F)    // Green
    private val lightListMarker = Color(0xFFFF6F00)    // Amber
    private val lightHorizontalRule = Color(0xFF9E9E9E) // Grey
    private val lightStrikethrough = Color(0xFF757575) // Medium grey
    private val lightJsx = Color(0xFF00838F)           // Cyan
    private val lightImport = Color(0xFF6A1B9A)        // Deep purple

    // Dark mode colours
    private val darkHeading = Color(0xFF90CAF9)        // Light blue
    private val darkBold = Color(0xFFFFFFFF)           // White
    private val darkItalic = Color(0xFFBDBDBD)         // Light grey
    private val darkCode = Color(0xFFEF9A9A)           // Light red
    private val darkLink = Color(0xFF4FC3F7)           // Light cyan
    private val darkLinkUrl = Color(0xFFCE93D8)        // Light purple
    private val darkBlockquote = Color(0xFFA5D6A7)     // Light green
    private val darkListMarker = Color(0xFFFFD54F)     // Yellow
    private val darkHorizontalRule = Color(0xFF757575) // Grey
    private val darkStrikethrough = Color(0xFF9E9E9E)  // Medium grey
    private val darkJsx = Color(0xFF4DD0E1)            // Light cyan
    private val darkImport = Color(0xFFB39DDB)         // Light purple

    // Code background colours
    private val lightCodeBackground = Color(0xFFF5F5F5)
    private val darkCodeBackground = Color(0xFF2D2D2D)

    /**
     * Get the SpanStyle for a token type.
     */
    fun getStyle(tokenType: TokenType, isDarkTheme: Boolean): SpanStyle {
        return when (tokenType) {
            TokenType.HEADING -> SpanStyle(
                color = if (isDarkTheme) darkHeading else lightHeading,
                fontWeight = FontWeight.Bold
            )
            TokenType.BOLD -> SpanStyle(
                color = if (isDarkTheme) darkBold else lightBold,
                fontWeight = FontWeight.Bold
            )
            TokenType.ITALIC -> SpanStyle(
                color = if (isDarkTheme) darkItalic else lightItalic,
                fontStyle = FontStyle.Italic
            )
            TokenType.BOLD_ITALIC -> SpanStyle(
                color = if (isDarkTheme) darkBold else lightBold,
                fontWeight = FontWeight.Bold,
                fontStyle = FontStyle.Italic
            )
            TokenType.CODE_INLINE -> SpanStyle(
                color = if (isDarkTheme) darkCode else lightCode,
                fontFamily = FontFamily.Monospace,
                background = if (isDarkTheme) darkCodeBackground else lightCodeBackground
            )
            TokenType.CODE_BLOCK -> SpanStyle(
                color = if (isDarkTheme) darkCode else lightCode,
                fontFamily = FontFamily.Monospace
            )
            TokenType.LINK -> SpanStyle(
                color = if (isDarkTheme) darkLink else lightLink
            )
            TokenType.LINK_URL -> SpanStyle(
                color = if (isDarkTheme) darkLinkUrl else lightLinkUrl
            )
            TokenType.IMAGE -> SpanStyle(
                color = if (isDarkTheme) darkLink else lightLink
            )
            TokenType.BLOCKQUOTE -> SpanStyle(
                color = if (isDarkTheme) darkBlockquote else lightBlockquote,
                fontStyle = FontStyle.Italic
            )
            TokenType.LIST_MARKER -> SpanStyle(
                color = if (isDarkTheme) darkListMarker else lightListMarker,
                fontWeight = FontWeight.Bold
            )
            TokenType.HORIZONTAL_RULE -> SpanStyle(
                color = if (isDarkTheme) darkHorizontalRule else lightHorizontalRule
            )
            TokenType.STRIKETHROUGH -> SpanStyle(
                color = if (isDarkTheme) darkStrikethrough else lightStrikethrough
            )
            TokenType.JSX_TAG -> SpanStyle(
                color = if (isDarkTheme) darkJsx else lightJsx
            )
            TokenType.IMPORT_EXPORT -> SpanStyle(
                color = if (isDarkTheme) darkImport else lightImport,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
