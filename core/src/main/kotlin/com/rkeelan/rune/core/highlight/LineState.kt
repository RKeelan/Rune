package com.rkeelan.rune.core.highlight

/** The multi-line construct a line is inside of. */
enum class Block {
    NONE,
    FENCE,
    FRONT_MATTER,

    /** An HTML block, Markdown only. */
    HTML,

    /** The attributes of an MDX JSX tag whose `>` is on a later line. */
    JSX_TAG,

    /** An MDX `{expression}` whose `}` is on a later line. */
    EXPRESSION,

    /** MDX `import` and `export` lines, which run to the next blank line. */
    ESM,
}

/** What the line before was, which decides whether a line continues a paragraph, list, quote, or table. */
enum class Container {
    NONE,
    PARAGRAPH,

    /** A paragraph line holding a `|`, which a delimiter row below would make a table's header. */
    PARAGRAPH_WITH_PIPE,
    LIST,

    /** Blank lines after a list item, after which an indented line continues the item. */
    LIST_GAP,
    QUOTE,
    TABLE,
    INDENTED_CODE,
}

/**
 * The lexer's state at the start of a line: everything the lines above tell it about this one. It is small and immutable, and
 * states compare by value, so that re-lexing after an edit can stop at the first line whose state is what it was before.
 */
class LineState internal constructor(
    val block: Block,
    val container: Container,
    /** For [Block.FENCE], '`' or '~'; for [Block.FRONT_MATTER], '-' for YAML or '+' for TOML. Otherwise 0. */
    val fenceChar: Char = 0.toChar(),
    val fenceLength: Int = 0,
    /** The opening fence's indentation, so that a fence in a list item closes at the same depth. */
    val fenceIndent: Int = 0,
    /** The number of `>` markers before the opening fence, which every line of the fence must repeat. */
    val quoteDepth: Int = 0,
    /** The fence's language, the first word of its info string, or null. */
    val language: String? = null,
    /** For [Block.HTML], the CommonMark HTML block condition, 1 to 7, that decides how it ends. */
    val htmlKind: Int = 0,
    /** For [Block.JSX_TAG] and [Block.EXPRESSION], the depth of unclosed braces. */
    val depth: Int = 0,
    /** True only for the first line of the file, where a byte order mark and front matter can appear. */
    val atFileStart: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        return other is LineState &&
            block == other.block &&
            container == other.container &&
            fenceChar == other.fenceChar &&
            fenceLength == other.fenceLength &&
            fenceIndent == other.fenceIndent &&
            quoteDepth == other.quoteDepth &&
            language == other.language &&
            htmlKind == other.htmlKind &&
            depth == other.depth &&
            atFileStart == other.atFileStart
    }

    override fun hashCode(): Int {
        var h = block.hashCode()
        h = 31 * h + container.hashCode()
        h = 31 * h + fenceChar.code
        h = 31 * h + fenceLength
        h = 31 * h + (language?.hashCode() ?: 0)
        h = 31 * h + depth
        return h
    }

    override fun toString(): String = buildString {
        append(block)
        append('/')
        append(container)
        if (block == Block.FENCE || block == Block.FRONT_MATTER) append(" ").append(fenceChar.toString().repeat(fenceLength))
        if (language != null) append(" ").append(language)
        if (depth > 0) append(" depth ").append(depth)
        if (atFileStart) append(" start")
    }

    companion object {
        /** The state at the start of a file. */
        val START = LineState(Block.NONE, Container.NONE, atFileStart = true)

        /** The state assumed for a line whose real state is not yet known. */
        val NONE = LineState(Block.NONE, Container.NONE)

        private val plain = Container.entries.map { if (it == Container.NONE) NONE else LineState(Block.NONE, it) }.toTypedArray()

        /** The shared state for a line in no multi-line construct, after a line that left [container]. */
        internal fun of(container: Container): LineState = plain[container.ordinal]
    }
}
