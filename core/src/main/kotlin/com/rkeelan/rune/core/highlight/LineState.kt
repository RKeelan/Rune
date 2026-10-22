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

        // States are shared wherever their fields allow, so that lexing on through a document allocates none per line.

        private val plain = Container.entries.map { if (it == Container.NONE) NONE else LineState(Block.NONE, it) }.toTypedArray()

        private val html = Array(8) { LineState(Block.HTML, Container.NONE, htmlKind = it) }

        private val yaml = LineState(Block.FRONT_MATTER, Container.NONE, fenceChar = '-', fenceLength = 3)
        private val toml = LineState(Block.FRONT_MATTER, Container.NONE, fenceChar = '+', fenceLength = 3)

        /** The state inside MDX `import` and `export` lines. */
        internal val ESM = LineState(Block.ESM, Container.NONE)

        // For an MDX JSX tag or expression open at the end of a line: by block, then container, then depth, while shallow.
        private const val SHARED_DEPTHS = 8
        private val open =
            arrayOf(Block.JSX_TAG, Block.EXPRESSION).map { block ->
                Array(Container.entries.size * SHARED_DEPTHS) { LineState(block, Container.entries[it / SHARED_DEPTHS], depth = it % SHARED_DEPTHS) }
            }

        /** The shared state for a line in no multi-line construct, after a line that left [container]. */
        internal fun of(container: Container): LineState = plain[container.ordinal]

        /** The state inside an HTML block of CommonMark's [kind], 1 to 7. */
        internal fun html(kind: Int): LineState = html[kind]

        /** The state inside front matter that opened with [delimiter], '-' for YAML or '+' for TOML. */
        internal fun frontMatter(delimiter: Char): LineState = if (delimiter == '+') toml else yaml

        /** The state after a line that left an MDX JSX tag ([Block.JSX_TAG]) or expression open, [depth] braces deep. */
        internal fun open(block: Block, container: Container, depth: Int): LineState {
            if (depth >= SHARED_DEPTHS) return LineState(block, container, depth = depth)
            val table = if (block == Block.JSX_TAG) open[0] else open[1]
            return table[container.ordinal * SHARED_DEPTHS + depth]
        }
    }
}

/**
 * The fence states one lexer has made, so that a fence like one seen before shares its state rather than allocating another, as
 * lexing on through a document would otherwise do at every fence. A fence's state is found from the bytes of its language, which
 * are decoded only for a new state. Holds up to [MAX] states, and starts again empty once full.
 */
internal class FenceStates {
    private val states = arrayOfNulls<LineState>(SIZE)
    private val languages = arrayOfNulls<ByteArray>(SIZE)
    private var count = 0

    /** The state inside a fence of [length] [char]s, whose language is the bytes of [b] from until to. */
    fun get(container: Container, char: Char, length: Int, indent: Int, quotes: Int, b: ByteArray, from: Int, to: Int): LineState {
        var h = container.ordinal
        h = 31 * h + char.code
        h = 31 * h + length
        h = 31 * h + indent
        h = 31 * h + quotes
        for (i in from until to) h = 31 * h + b[i]
        var slot = (h * GOLDEN) ushr (32 - BITS)
        while (true) {
            val s = states[slot] ?: break
            if (s.container == container && s.fenceChar == char && s.fenceLength == length && s.fenceIndent == indent &&
                s.quoteDepth == quotes && sameBytes(languages[slot]!!, b, from, to)
            ) {
                return s
            }
            slot = (slot + 1) and (SIZE - 1)
        }
        if (count == MAX) {
            states.fill(null)
            languages.fill(null)
            count = 0
            slot = (h * GOLDEN) ushr (32 - BITS)
        }
        val language = if (to > from) String(b, from, to - from, Charsets.UTF_8) else null
        val state = LineState(Block.FENCE, container, char, length, indent, quotes, language)
        states[slot] = state
        languages[slot] = if (to > from) b.copyOfRange(from, to) else NO_BYTES
        count++
        return state
    }

    private fun sameBytes(kept: ByteArray, b: ByteArray, from: Int, to: Int): Boolean {
        if (kept.size != to - from) return false
        for (i in kept.indices) if (kept[i] != b[from + i]) return false
        return true
    }

    private companion object {
        const val BITS = 8
        const val SIZE = 1 shl BITS

        // At most half full, so that a lookup probes few slots.
        const val MAX = SIZE / 2

        // Fibonacci hashing: 2^32 divided by the golden ratio.
        const val GOLDEN = -0x61c88647

        val NO_BYTES = ByteArray(0)
    }
}
