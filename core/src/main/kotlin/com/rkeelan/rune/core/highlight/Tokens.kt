package com.rkeelan.rune.core.highlight

/** The flavour of Markdown a file is highlighted as. MDX adds `import` and `export` lines, JSX, and `{expressions}`. */
enum class Dialect {
    MARKDOWN,
    MDX,
    ;

    companion object {
        /** The dialect for a file named [fileName], or null for a file that is not highlighted. */
        fun forFileName(fileName: String): Dialect? {
            val dot = fileName.lastIndexOf('.')
            if (dot < 0) return null
            return when (fileName.substring(dot + 1).lowercase()) {
                "md", "markdown" -> MARKDOWN
                "mdx" -> MDX
                else -> null
            }
        }
    }
}

/** What a span of a line is. Spans can nest, such as emphasis inside a heading or a link, so a style applies over its parent's. */
enum class TokenType {
    /** The `#` marks of an ATX heading, or the `===` or `---` line under a setext heading. */
    HEADING_MARKER,

    /** A heading's text. */
    HEADING,
    EMPHASIS,
    STRONG,

    /** A code span, with its backticks. */
    CODE_SPAN,

    /** A code fence's opening or closing line. */
    FENCE,

    /** The language named by a fence's info string. */
    FENCE_INFO,

    /** A line inside a fenced or indented code block. */
    CODE_BLOCK,

    /** A link's text with its brackets, or a reference definition's label. */
    LINK_TEXT,

    /** An image's alt text with its `![` and `]`. */
    IMAGE_TEXT,

    /** A link's or image's destination and title with their parentheses, a reference link's label, or a definition's URL. */
    LINK_URL,

    /** An autolink, `<https://...>` or `<name@example.com>`, with its angle brackets. Markdown only. */
    AUTOLINK,

    /** A list item's bullet or number, and a task list's `[ ]` or `[x]`. */
    LIST_MARKER,
    QUOTE_MARKER,
    THEMATIC_BREAK,
    TABLE_PIPE,

    /** A table's delimiter row, such as `| --- | :-: |`. */
    TABLE_DELIMITER,

    /** An HTML tag, processing instruction, declaration, or CDATA section. Markdown only. */
    HTML_TAG,
    HTML_COMMENT,

    /** The `---` or `+++` lines around front matter. */
    FRONT_MATTER_DELIMITER,
    FRONT_MATTER,

    /** An MDX `import` or `export` line. */
    ESM,
    JSX_TAG,

    /** An MDX `{expression}`, in text or in a JSX attribute. */
    EXPRESSION,
    ;

    internal companion object {
        val all = entries.toTypedArray()
    }
}

/**
 * The kinds of block a line can start. A rendered view parses from a block's first line, so each highlighted line reports the kind
 * of block it starts, if any, and the lexer state at its start.
 */
enum class BlockKind {
    PARAGRAPH,
    HEADING,
    LIST,
    QUOTE,
    TABLE,
    FENCE,
    INDENTED_CODE,
    THEMATIC_BREAK,
    FRONT_MATTER,
    HTML,
    JSX,
    EXPRESSION,
    ESM,
}

/** What a line says about the line before it, which a lexer that reads one line at a time can only learn afterwards. */
internal enum class LineHint {
    NONE,

    /** An `===` line: the paragraph line before is a level 1 heading. */
    SETEXT_1,

    /** A `---` line: the paragraph line before is a level 2 heading. */
    SETEXT_2,

    /** A table's delimiter row: the line before is its header row. */
    TABLE_DELIMITER,
}
