package com.rkeelan.rune.core.search

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

/**
 * How a pattern is matched: [matchCase], when case counts, and otherwise it is ignored in Unicode, not only in ASCII; [wholeWord],
 * when a match counts only if it neither starts nor ends inside a word; and [regex], when the pattern is a regular expression
 * rather than text to find as written.
 */
data class SearchOptions(val matchCase: Boolean = false, val wholeWord: Boolean = false, val regex: Boolean = false)

/** A pattern compiled by [SearchQuery.compile]. */
sealed interface Compiled {
    class Valid(val query: SearchQuery) : Compiled

    /** A pattern that does not compile, with the [problem], and RE2/J's [message] saying why. */
    data class Invalid(val message: String, val problem: Problem = Problem.MISTAKE) : Compiled

    enum class Problem {
        /** A regular expression with a mistake in it. */
        MISTAKE,

        /** A regular expression with a feature RE2/J does not have. */
        UNSUPPORTED,

        /** A pattern longer than [SearchQuery.MAX_PATTERN]. */
        TOO_LONG,
    }
}

/**
 * A pattern compiled to search a document's bytes. Text without Regular Expression, whose case counts or that is all ASCII, is
 * matched against the UTF-8 bytes ([BytePattern]); anything else runs RE2/J over decoded text ([RegexPattern]), quoted unless it is
 * a regular expression.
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
        /** The longest pattern run over decoded text, so that compiling one never holds up the main thread. */
        const val MAX_PATTERN = 10_000

        /**
         * [pattern] compiled as [options] say, or null if it is empty, since an empty pattern searches for nothing. A pattern RE2/J
         * refuses is [Compiled.Invalid]: [Compiled.Problem.UNSUPPORTED] if `java.util.regex` accepts it, as it does a
         * backreference, lookaround, or a possessive quantifier, which RE2/J leaves out to match in linear time, and otherwise
         * [Compiled.Problem.MISTAKE]. One longer than [MAX_PATTERN] that would run over decoded text is [Compiled.Problem.TOO_LONG].
         */
        fun compile(pattern: String, options: SearchOptions): Compiled? {
            if (pattern.isEmpty()) return null
            if (!options.regex && (options.matchCase || pattern.all { it.code < 0x80 })) {
                return Compiled.Valid(BytePattern(pattern, options))
            }
            if (pattern.length > MAX_PATTERN) return Compiled.Invalid("Pattern too long", Compiled.Problem.TOO_LONG)
            var flags = Pattern.MULTILINE
            if (!options.matchCase) flags = flags or Pattern.CASE_INSENSITIVE
            val ends = if (options.regex) lineEnds(pattern) else null
            val source = ends?.first ?: Pattern.quote(pattern)
            return try {
                Compiled.Valid(RegexPattern(pattern, options, Pattern.compile(source, flags), ends?.second ?: IntArray(0)))
            } catch (e: PatternSyntaxException) {
                Compiled.Invalid(e.description, if (compilesInJava(pattern)) Compiled.Problem.UNSUPPORTED else Compiled.Problem.MISTAKE)
            } catch (e: Throwable) {
                // Such as a StackOverflowError from a pattern nested thousands deep: compiling runs on the main thread.
                Compiled.Invalid(e.toString(), Compiled.Problem.MISTAKE)
            }
        }

        // Only compiles: `java.util.regex` never matches, since a pattern can backtrack in it without end.
        private fun compilesInJava(pattern: String): Boolean = try {
            java.util.regex.Pattern.compile(pattern)
            true
        } catch (_: Throwable) {
            false
        }

        /**
         * [pattern] with each `$` that is an anchor, outside a character class and not escaped, made `(?:(\r)?$)`, and the numbers
         * of the groups added. RE2/J's `$` matches only before `\n`, so this makes it match at the end of a line that ends in CRLF
         * as well. The `\r` a group takes is trimmed off the match when the page is searched. The groups are numbered, not named, since
         * RE2/J forgets the names of groups inside a repetition such as `{1,2}`.
         */
        internal fun lineEnds(pattern: String): Pair<String, IntArray> {
            val out = StringBuilder(pattern.length + 16)
            val anchors = ArrayList<Int>()
            var groups = 0
            var inClass = false
            var quoted = false
            var i = 0
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    quoted -> {
                        if (c == '\\' && i + 1 < pattern.length && pattern[i + 1] == 'E') quoted = false
                        out.append(c)
                    }

                    c == '\\' && i + 1 < pattern.length -> {
                        if (pattern[i + 1] == 'Q') quoted = true
                        out.append(c).append(pattern[++i])
                    }

                    inClass -> {
                        val posix = if (c == '[' && i + 1 < pattern.length && pattern[i + 1] == ':') pattern.indexOf(":]", i + 2) else -1
                        if (posix >= 0) {
                            // A class such as `[:digit:]`, whose `]` does not end the class around it.
                            out.append(pattern, i, posix + 2)
                            i = posix + 1
                        } else {
                            if (c == ']') inClass = false
                            out.append(c)
                        }
                    }

                    c == '[' -> {
                        inClass = true
                        out.append(c)
                        // A `]` first in a class, after any `^`, is part of it.
                        if (i + 1 < pattern.length && pattern[i + 1] == '^') out.append(pattern[++i])
                        if (i + 1 < pattern.length && pattern[i + 1] == ']') out.append(pattern[++i])
                    }

                    c == '$' -> {
                        anchors.add(++groups)
                        out.append("(?:(\\r)?$)")
                    }

                    c == '(' -> {
                        if (capturing(pattern, i)) groups++
                        out.append(c)
                    }

                    else -> out.append(c)
                }
                i++
            }
            return out.toString() to anchors.toIntArray()
        }

        // Whether the `(` at [at] opens a group that captures, as a plain `(` does, and a named one, `(?P<name>` or `(?<name>`.
        private fun capturing(pattern: String, at: Int): Boolean {
            if (!pattern.startsWith("(?", at)) return true
            return pattern.startsWith("(?P<", at) || (pattern.startsWith("(?<", at) && !pattern.startsWith("(?<=", at) && !pattern.startsWith("(?<!", at))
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

/**
 * A regular expression, or text whose case is ignored and is not all ASCII, run over decoded text by RE2/J, which matches in time
 * linear in the text, whatever the pattern. Case is ignored by Unicode's simple case folding, under which the dotless i and the dotted
 * capital I fold only to themselves, where `java.util.regex`, and so [BytePattern], also takes them for i.
 */
class RegexPattern internal constructor(
    pattern: String,
    options: SearchOptions,
    internal val compiled: Pattern,
    /** The numbers of the groups in which each `$` takes the `\r` of a CRLF ([SearchQuery.lineEnds]). */
    internal val crGroups: IntArray = IntArray(0),
) : SearchQuery(pattern, options) {
    // Enough for what `\b` and `^` look back at, with room to spare.
    override val before: Int get() = 1024

    override fun after(overlap: Int): Int = overlap
}
