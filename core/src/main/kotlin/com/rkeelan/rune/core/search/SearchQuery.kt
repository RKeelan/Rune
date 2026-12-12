package com.rkeelan.rune.core.search

import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * How a pattern is matched: [matchCase], when case counts, and otherwise it is ignored in Unicode, not only in ASCII; [wholeWord],
 * when a match counts only if it neither starts nor ends inside a word; and [regex], when the pattern is a regular expression
 * rather than text to find as written.
 */
data class SearchOptions(val matchCase: Boolean = false, val wholeWord: Boolean = false, val regex: Boolean = false)

/** A pattern compiled by [SearchQuery.compile]. */
sealed interface Compiled {
    class Valid(val query: SearchQuery) : Compiled

    /** A regular expression that does not compile, and the platform's [message] saying why. */
    data class Invalid(val message: String) : Compiled
}

/**
 * A pattern compiled to search a document's bytes. Text without Regular Expression, whose case counts or that is all ASCII, is
 * matched against the UTF-8 bytes ([BytePattern]); anything else runs `java.util.regex` over decoded text ([RegexPattern]).
 *
 * With Whole Word, a match counts only where each of its ends is at the start or end of the document, beside a character that is
 * not part of a word, or is itself such a character, as VS Code's Whole Word decides. A word's characters are letters, digits,
 * and the underscore. A match of no characters never counts.
 */
sealed class SearchQuery(val pattern: String, val options: SearchOptions) {
    /** How many bytes before where matching starts are read, for what a match's start looks back at. */
    internal abstract val before: Int

    /** How many bytes after a page's end are read, for matches that start in the page and end beyond it. */
    internal abstract fun after(overlap: Int): Int

    companion object {
        /** [pattern] compiled as [options] say, or null if it is empty, since an empty pattern searches for nothing. */
        fun compile(pattern: String, options: SearchOptions): Compiled? {
            if (pattern.isEmpty()) return null
            if (!options.regex && (options.matchCase || pattern.all { it.code < 0x80 })) {
                return Compiled.Valid(BytePattern(pattern, options))
            }
            var flags = Pattern.MULTILINE
            if (!options.regex) flags = flags or Pattern.LITERAL
            if (!options.matchCase) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            return try {
                Compiled.Valid(RegexPattern(pattern, options, Pattern.compile(pattern, flags)))
            } catch (e: PatternSyntaxException) {
                Compiled.Invalid(e.description ?: "Invalid pattern")
            }
        }

        /** Whether [codePoint] is part of a word, for Whole Word. */
        fun isWordChar(codePoint: Int): Boolean = codePoint == '_'.code || Character.isLetterOrDigit(codePoint)

        /** What a character is compared as when case is ignored, as `java.util.regex` compares text with `UNICODE_CASE`. */
        internal fun fold(codePoint: Int): Int = Character.toLowerCase(Character.toUpperCase(codePoint))
    }
}

/**
 * Text matched against the document's UTF-8 bytes, without decoding them. With case ignored, the pattern is ASCII, and a byte of
 * the text matches its letter in either case; so do the few non-ASCII letters that fold to an ASCII one, such as the Kelvin sign
 * to k and the long s to s, as they do in `java.util.regex`.
 */
class BytePattern internal constructor(pattern: String, options: SearchOptions) : SearchQuery(pattern, options) {
    private val ignoreCase = !options.matchCase

    // With case ignored, each of the pattern's characters folded; otherwise its UTF-8 bytes.
    private val bytes: ByteArray =
        if (ignoreCase) ByteArray(pattern.length) { fold(pattern[it].code).toByte() } else pattern.toByteArray(Charsets.UTF_8)

    // The bytes that can start a match.
    private val starts = BooleanArray(256)

    init {
        if (ignoreCase) {
            for (b in 0 until 0x80) starts[b] = fold(b) == bytes[0].toInt()
            for (special in SPECIALS) if (special.folded == bytes[0].toInt()) starts[special.bytes[0].toInt() and 0xFF] = true
        } else {
            starts[bytes[0].toInt() and 0xFF] = true
        }
    }

    override val before: Int get() = 4

    // A character of the pattern matches at most the 3 bytes of a special letter.
    override fun after(overlap: Int): Int = bytes.size * 3 + 4

    /**
     * The first match from [from] until [limit] of [buffer] that ends by [end], as its index shifted left 32 bits and its length in
     * the low 32 bits, or -1.
     */
    internal fun find(buffer: ByteArray, from: Int, limit: Int, end: Int): Long {
        var i = from
        while (i < limit) {
            if (starts[buffer[i].toInt() and 0xFF]) {
                val n = matchAt(buffer, i, end)
                if (n > 0) return (i.toLong() shl 32) or n.toLong()
            }
            i++
        }
        return -1
    }

    // The bytes the pattern matches at [at], or -1.
    private fun matchAt(buffer: ByteArray, at: Int, end: Int): Int {
        if (!ignoreCase) {
            if (at + bytes.size > end) return -1
            for (j in bytes.indices) if (buffer[at + j] != bytes[j]) return -1
            return bytes.size
        }
        var t = at
        for (j in bytes.indices) {
            if (t >= end) return -1
            val b = buffer[t].toInt() and 0xFF
            if (b < 0x80) {
                if (fold(b) != bytes[j].toInt()) return -1
                t++
            } else {
                val special = specialAt(buffer, t, end) ?: return -1
                if (special.folded != bytes[j].toInt()) return -1
                t += special.bytes.size
            }
        }
        return t - at
    }

    private fun specialAt(buffer: ByteArray, at: Int, end: Int): Special? {
        for (special in SPECIALS) {
            val s = special.bytes
            if (at + s.size <= end && (s.indices).all { buffer[at + it] == s[it] }) return special
        }
        return null
    }

    // A non-ASCII letter that folds to an ASCII one.
    private class Special(val bytes: ByteArray, val folded: Int)

    private companion object {
        val SPECIALS: List<Special> =
            (0x80..0xFFFF).filter { !Character.isSurrogate(it.toChar()) && fold(it) < 0x80 }.map {
                Special(String(Character.toChars(it)).toByteArray(Charsets.UTF_8), fold(it))
            }
    }
}

/** A regular expression, or text that only `java.util.regex` matches as it should, run over decoded text. */
class RegexPattern internal constructor(pattern: String, options: SearchOptions, internal val compiled: Pattern) : SearchQuery(pattern, options) {
    // Enough for what lookbehind, `\b`, and `^` look back at.
    override val before: Int get() = 1024

    override fun after(overlap: Int): Int = overlap
}
