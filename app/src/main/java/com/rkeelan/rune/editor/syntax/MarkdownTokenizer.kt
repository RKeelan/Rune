package com.rkeelan.rune.editor.syntax

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser

/**
 * Tokenizes Markdown text into syntax tokens for highlighting.
 * Uses JetBrains markdown parser with GFM (GitHub Flavoured Markdown) support.
 */
class MarkdownTokenizer {

    private val flavour = GFMFlavourDescriptor()
    private val parser = MarkdownParser(flavour)

    /**
     * Parse text and extract syntax tokens.
     */
    fun tokenize(text: String): List<SyntaxToken> {
        if (text.isEmpty()) return emptyList()

        val tokens = mutableListOf<SyntaxToken>()
        val tree = parser.buildMarkdownTreeFromString(text)

        visitNode(tree, text, tokens)

        // Add MDX-specific tokens (JSX and imports)
        tokens.addAll(tokenizeMdx(text))

        return tokens.sortedBy { it.startOffset }
    }

    private fun visitNode(node: ASTNode, text: String, tokens: MutableList<SyntaxToken>) {
        val tokenType = mapNodeToTokenType(node)
        if (tokenType != null) {
            tokens.add(
                SyntaxToken(
                    type = tokenType,
                    startOffset = node.startOffset,
                    endOffset = node.endOffset
                )
            )
        }

        // Process children for nested structures
        for (child in node.children) {
            visitNode(child, text, tokens)
        }
    }

    private fun mapNodeToTokenType(node: ASTNode): TokenType? {
        return when (node.type) {
            // Headings
            MarkdownElementTypes.ATX_1,
            MarkdownElementTypes.ATX_2,
            MarkdownElementTypes.ATX_3,
            MarkdownElementTypes.ATX_4,
            MarkdownElementTypes.ATX_5,
            MarkdownElementTypes.ATX_6,
            MarkdownElementTypes.SETEXT_1,
            MarkdownElementTypes.SETEXT_2 -> TokenType.HEADING

            // Emphasis
            MarkdownElementTypes.EMPH -> TokenType.ITALIC
            MarkdownElementTypes.STRONG -> TokenType.BOLD

            // Code
            MarkdownElementTypes.CODE_SPAN -> TokenType.CODE_INLINE
            MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.CODE_BLOCK -> TokenType.CODE_BLOCK

            // Links and images
            MarkdownElementTypes.INLINE_LINK,
            MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK -> TokenType.LINK
            MarkdownElementTypes.IMAGE -> TokenType.IMAGE

            // Link destination (URL part)
            MarkdownElementTypes.LINK_DESTINATION -> TokenType.LINK_URL

            // Block elements
            MarkdownElementTypes.BLOCK_QUOTE -> TokenType.BLOCKQUOTE

            // List markers
            MarkdownTokenTypes.LIST_BULLET,
            MarkdownTokenTypes.LIST_NUMBER -> TokenType.LIST_MARKER

            // Horizontal rule
            MarkdownTokenTypes.HORIZONTAL_RULE -> TokenType.HORIZONTAL_RULE

            // GFM strikethrough
            GFMTokenTypes.TILDE -> TokenType.STRIKETHROUGH
            GFMElementTypesCompat.STRIKETHROUGH -> TokenType.STRIKETHROUGH

            else -> null
        }
    }

    /**
     * Tokenize MDX-specific syntax (JSX tags and import/export statements).
     */
    private fun tokenizeMdx(text: String): List<SyntaxToken> {
        val tokens = mutableListOf<SyntaxToken>()

        // Find JSX-style tags: <Component>, </Component>, <Component />
        val jsxPattern = Regex("""</?[A-Z][a-zA-Z0-9]*(?:\s+[a-zA-Z][a-zA-Z0-9]*(?:=(?:"[^"]*"|'[^']*'|\{[^}]*\}))?)*\s*/?>""")
        jsxPattern.findAll(text).forEach { match ->
            tokens.add(
                SyntaxToken(
                    type = TokenType.JSX_TAG,
                    startOffset = match.range.first,
                    endOffset = match.range.last + 1
                )
            )
        }

        // Find import/export statements at start of lines
        val importExportPattern = Regex("""^(import|export)\s+.*$""", RegexOption.MULTILINE)
        importExportPattern.findAll(text).forEach { match ->
            tokens.add(
                SyntaxToken(
                    type = TokenType.IMPORT_EXPORT,
                    startOffset = match.range.first,
                    endOffset = match.range.last + 1
                )
            )
        }

        return tokens
    }
}

/**
 * Compatibility object for GFM strikethrough element type.
 * The GFM flavour uses a different element type for strikethrough.
 */
private object GFMElementTypesCompat {
    val STRIKETHROUGH = org.intellij.markdown.flavours.gfm.GFMElementTypes.STRIKETHROUGH
}
