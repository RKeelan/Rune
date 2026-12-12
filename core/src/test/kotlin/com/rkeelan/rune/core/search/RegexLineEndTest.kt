package com.rkeelan.rune.core.search

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import java.util.regex.Pattern as JavaPattern

/** `$` in a regular expression, which matches at the end of a line whether it ends in LF or CRLF, and how patterns are compiled. */
class RegexLineEndTest {
    private fun tree(text: String): PieceTree = PieceTree(Buffers(null)).let { if (text.isEmpty()) it else it.insert(0, text.toByteArray()) }

    private fun search(text: String, pattern: String, options: SearchOptions = SearchOptions(matchCase = true, regex = true), pageSize: Int = 2): List<Match> {
        val query = (SearchQuery.compile(pattern, options) as Compiled.Valid).query
        val version = tree(text)
        val search = Search(query, version, 0, pageSize = pageSize, overlap = 4096)
        while (search.step()) continue
        return search.matchesIn(0, version.length + 1)
    }

    // A pattern as the user types it, and as `java.util.regex` matches it under UNIX_LINES, with the `\r` that each `$` takes, when a
    // line feed or the end of the text follows it, in a group of its own, `cr0`, `cr1`, and so on, numbered by [anchors].
    private class Piece(val user: String, val java: String)

    private var anchors = 0

    private fun atom(random: Random, depth: Int): Piece = when (random.nextInt(if (depth > 2) 14 else 17)) {
        0 -> Piece("a", "a")

        1 -> Piece("b", "b")

        2 -> Piece(" ", " ")

        3 -> Piece(".", ".")

        4 -> Piece("\\r", "\\r")

        5 -> Piece("\\n", "\\n")

        6 -> Piece("\\$", "\\$")

        7 -> Piece("[a$]", "[a$]")

        8 -> Piece("[^a$]", "[^a$]")

        9 -> Piece("\\\\", "\\\\")

        10, 11 -> Piece("$", "(?:(?<cr${anchors++}>\\r)(?=\\n|\\z)|$)")

        12 -> Piece("^", "^")

        13 -> Piece("[\\r ]", "[\\r ]")

        else -> {
            val inner = sequence(random, depth + 1)
            if (random.nextBoolean()) {
                Piece("(?:${inner.user})", "(?:${inner.java})")
            } else {
                val other = sequence(random, depth + 1)
                Piece("(${inner.user}|${other.user})", "(${inner.java}|${other.java})")
            }
        }
    }

    private fun quantified(random: Random, depth: Int): Piece {
        val atom = atom(random, depth)
        // A group is repeated at most once: Perl, and so RE2/J, and `java.util.regex` differ in when a loop whose body can match
        // nothing stops, which has nothing to do with `$`.
        val quantifiers = if (atom.user.startsWith("(")) listOf("?", "", "") else listOf("*", "+", "?", "*?", "{1,2}", "", "", "")
        val quantifier = quantifiers[random.nextInt(quantifiers.size)]
        return if (quantifier.isEmpty()) atom else Piece("(?:${atom.user})$quantifier", "(?:${atom.java})$quantifier")
    }

    private fun sequence(random: Random, depth: Int): Piece {
        val parts = List(1 + random.nextInt(3)) { quantified(random, depth) }
        return Piece(parts.joinToString("") { it.user }, parts.joinToString("") { it.java })
    }

    private fun text(random: Random): String = buildString {
        val pieces = listOf("a", "b", " ", "\r\n", "\n", "\r", "$", "\\", "é")
        repeat(random.nextInt(40)) { append(pieces[random.nextInt(pieces.size)]) }
        // `java.util.regex` does not match `^` after a line feed that ends the text, and RE2/J does.
        if (endsWith('\n')) append('b')
    }

    /** What `java.util.regex` finds, in bytes, or null if it reads too much of [text] to finish soon. */
    private fun javaMatches(text: String, pattern: String, anchors: Int): List<Match>? {
        var reads = 0
        val limited =
            object : CharSequence {
                override val length get() = text.length

                override fun get(index: Int): Char {
                    if (++reads > 200_000) throw IllegalStateException()
                    return text[index]
                }

                override fun subSequence(startIndex: Int, endIndex: Int) = text.subSequence(startIndex, endIndex)

                override fun toString() = text
            }
        val matcher = JavaPattern.compile(pattern, JavaPattern.MULTILINE or JavaPattern.UNIX_LINES).matcher(limited)
        val result = ArrayList<Match>()
        try {
            var found = matcher.find()
            while (found) {
                val from = matcher.start()
                var to = matcher.end()
                var resume = -1
                if (to > from && (0 until anchors).any { matcher.end("cr$it") == to }) {
                    to = if (to < text.length && text[to] == '\n') to - 1 else from
                    if (to > from) resume = to
                }
                if (to > from) result.add(Match(Utf8.length(text, 0, from), Utf8.length(text, 0, to)))
                found = if (resume >= 0) matcher.find(resume) else matcher.find()
            }
        } catch (_: IllegalStateException) {
            return null
        }
        return result
    }

    @Test
    fun patternsWithDollarMatchAsJavaMatchesThemWithDollarBeforeEitherLineEnding() {
        val random = Random(2)
        repeat(20000) {
            anchors = 0
            val pattern = sequence(random, 0)
            val text = text(random)
            val expected = javaMatches(text, pattern.java, anchors) ?: return@repeat
            for (pageSize in intArrayOf(1 shl 20, 7)) {
                val shown = text.replace("\r", "\\r").replace("\n", "\\n")
                assertEquals("${pattern.user} in $shown, pages of $pageSize", expected, search(text, pattern.user, pageSize = pageSize))
            }
        }
    }

    @Test
    fun dollarMatchesAtTheEndOfALineWhateverItEndsIn() {
        // The match is the b, not the carriage return after it.
        assertEquals(listOf(Match(1, 2), Match(4, 5), Match(6, 7)), search("ab\r\nb\nb", "b$"))
        assertEquals(listOf(Match(0, 2)), search("ab\r\n", "\\w+$"))
        assertEquals(listOf(Match(0, 2)), search("ab\r\n", "ab$", SearchOptions(wholeWord = true, regex = true)))
        // `^` follows the line feed of a CRLF.
        assertEquals(listOf(Match(0, 1), Match(4, 5)), search("ab\r\nb\n", "^\\w"))
        // Matching goes on from before the carriage return, with what comes before it in view.
        assertEquals(listOf(Match(0, 1), Match(1, 2)), search("a\r\n", "a$|\\b\\r"))
        assertEquals(listOf(Match(0, 1), Match(1, 2)), search("\r\r\n", "\\r$"))
        // A carriage return the `$` takes stays in the match where more of the pattern follows.
        assertEquals(listOf(Match(0, 3)), search("a\r\nb", "a$\\n"))
        assertEquals(emptyList<Match>(), search("a\r\nb", "a$\\r\\n"))
    }

    @Test
    fun aMatchOfOnlyTheCarriageReturnBeforeALineFeedDoesNotCount() {
        assertEquals(emptyList<Match>(), search("a\r\nb", "$"))
        assertEquals(emptyList<Match>(), search("a\r\n\r\nb", "^$"))
    }

    @Test
    fun aCarriageReturnThePatternItselfMatchesIsKept() {
        assertEquals(listOf(Match(1, 2)), search("a\r\n", "\\r$"))
        assertEquals(listOf(Match(0, 2)), search("\\\r\n", "\\\\[^a]$"))
    }

    @Test
    fun aCarriageReturnAtTheEndOfTheDocumentEndsNoLine() {
        assertEquals(emptyList<Match>(), search("a\r", "a$"))
        assertEquals(listOf(Match(0, 1)), search("a\r", "a"))
    }

    @Test
    fun onlyADollarThatIsAnAnchorIsRewritten() {
        val anchor = "(?:(\\r)?$)"
        fun rewritten(pattern: String) = SearchQuery.lineEnds(pattern).first
        assertEquals("a$anchor|b$anchor", rewritten("a$|b$"))
        assertEquals("\\$[$]", rewritten("\\$[$]"))
        assertEquals("[]$]$anchor", rewritten("[]$]$"))
        assertEquals("[^]$]", rewritten("[^]$]"))
        assertEquals("\\Q$\\E$anchor", rewritten("\\Q$\\E$"))
        assertEquals("\\Qa$", rewritten("\\Qa$"))
        assertEquals("[\\Q]$\\E]", rewritten("[\\Q]$\\E]"))
        assertEquals("[a\\]$]$anchor", rewritten("[a\\]$]$"))
        assertEquals("$anchor+", rewritten("$+"))
        assertEquals("[[:digit:]$]", rewritten("[[:digit:]$]"))
        assertEquals("[[:^alpha:]$]x$anchor", rewritten("[[:^alpha:]$]x$"))
        assertEquals(listOf(Match(1, 3)), search("x\$1 y", "[[:digit:]$]+"))
        // The groups added are numbered after those before them, named or not, even inside a repetition.
        assertEquals(listOf(2, 4), SearchQuery.lineEnds("(a)$(?:b)(?P<n>c)$").second.toList())
        assertEquals(listOf(Match(0, 1)), search("a\r\nb", "(?:(a)$){1,2}"))
    }

    @Test
    fun aPatternTooDeepOrTooLongToCompileIsRefusedQuickly() {
        val options = SearchOptions(regex = true)
        val deep = "(".repeat(4_999) + "a" + ")".repeat(4_999)
        val started = System.nanoTime()
        // Too deep for RE2/J, `java.util.regex`, or both, on a thread's usual stack, which must not throw.
        for (depth in listOf(1_000, 3_000, 4_999)) {
            SearchQuery.compile("(".repeat(depth) + "a" + ")".repeat(depth) + "(?<=x)", options)
        }
        SearchQuery.compile(deep, options)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        val long = SearchQuery.compile("a".repeat(SearchQuery.MAX_PATTERN + 1), options)
        assertEquals(Compiled.Problem.TOO_LONG, (long as Compiled.Invalid).problem)
        // Plain text whose case counts is matched in bytes, at any length.
        assertTrue(SearchQuery.compile("a".repeat(SearchQuery.MAX_PATTERN + 1), SearchOptions(matchCase = true)) is Compiled.Valid)
    }
}
