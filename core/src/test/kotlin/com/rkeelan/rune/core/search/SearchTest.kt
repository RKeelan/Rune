package com.rkeelan.rune.core.search

import com.rkeelan.rune.core.Buffers
import com.rkeelan.rune.core.Document
import com.rkeelan.rune.core.PieceTree
import com.rkeelan.rune.core.Utf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.Pattern
import kotlin.random.Random
import com.google.re2j.Pattern as Re2

class SearchTest {
    private fun tree(text: String): PieceTree = PieceTree(Buffers(null)).let { if (text.isEmpty()) it else it.insert(0, text.toByteArray()) }

    private fun compile(pattern: String, options: SearchOptions): SearchQuery = (SearchQuery.compile(pattern, options) as Compiled.Valid).query

    private fun Search.finish() {
        while (step()) continue
    }

    /** Searches [version] to the end, in small pages, and returns every match. */
    private fun searchAll(search: Search, version: PieceTree): List<Match> {
        search.finish()
        assertTrue(search.status().complete)
        return search.matchesIn(0, version.length + 1)
    }

    private fun search(text: String, pattern: String, options: SearchOptions = SearchOptions(), cursor: Long = 0, overlap: Int = 4096): List<Match> {
        val version = tree(text)
        return searchAll(Search(compile(pattern, options), version, cursor, pageSize = 97, overlap = overlap), version)
    }

    /**
     * What [text] as a whole holds, with Whole Word and empty matches as [SearchQuery] says, in bytes: by `java.util.regex` for text
     * matched in bytes, whose case folding it follows, and otherwise by RE2/J scanning the whole string, as the pages do in pieces.
     * A `$`, which [SearchQuery] rewrites, is checked in [RegexLineEndTest] instead.
     */
    private fun reference(text: String, pattern: String, options: SearchOptions): List<Match> {
        val spans = ArrayList<Pair<Int, Int>>()
        if (compile(pattern, options) is BytePattern) {
            var flags = Pattern.MULTILINE or Pattern.LITERAL
            if (!options.matchCase) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            val matcher = Pattern.compile(pattern, flags).matcher(text)
            while (matcher.find()) spans.add(matcher.start() to matcher.end())
        } else {
            var flags = Re2.MULTILINE
            if (!options.matchCase) flags = flags or Re2.CASE_INSENSITIVE
            val matcher = Re2.compile(if (options.regex) pattern else Re2.quote(pattern), flags).matcher(text)
            while (matcher.find()) spans.add(matcher.start() to matcher.end())
        }
        return spans.filter { (from, to) -> from != to && (!options.wholeWord || wholeWord(text, from, to)) }
            .map { (from, to) -> Match(Utf8.length(text, 0, from), Utf8.length(text, 0, to)) }
    }

    private fun wholeWord(text: String, from: Int, to: Int): Boolean {
        fun word(cp: Int) = SearchQuery.isWordChar(cp)
        val starts = from == 0 || !word(text.codePointBefore(from)) || !word(text.codePointAt(from))
        val ends = to == text.length || !word(text.codePointAt(to)) || !word(text.codePointBefore(to))
        return starts && ends
    }

    // Letters that fold to ASCII ones (the Kelvin sign, long s, dotted capital I, and dotless i), other non-ASCII text, and the
    // marks that end words.
    private val alphabet =
        listOf(
            "a", "A", "b", "B", "k", "K", "s", "S", "i", "I", "_", "1", " ", " ", "\n", "\r\n",
            "é", "É", "€", "K", "ſ", "İ", "ı", "ß", "😀", "-", "ab", "ab ",
        )

    private fun randomText(random: Random, pieces: Int): String = buildString { repeat(pieces) { append(alphabet[random.nextInt(alphabet.size)]) } }

    private fun randomOptions(random: Random, regex: Boolean) = SearchOptions(matchCase = random.nextBoolean(), wholeWord = random.nextBoolean(), regex = regex)

    // A piece of [text] to find, with its ASCII letters' case changed at random.
    private fun randomPiece(random: Random, text: String): String {
        if (text.isEmpty()) return "a"
        var from = random.nextInt(text.length)
        if (text[from].isLowSurrogate()) from--
        var to = minOf(text.length, from + 1 + random.nextInt(4))
        if (to < text.length && text[to].isLowSurrogate()) to++
        return text.substring(from, to).map { if (it.code < 0x80 && random.nextBoolean()) it.uppercaseChar() else it }.joinToString("")
    }

    private val regexes =
        listOf(
            "a+", "[ab]k", "\\bab", "(?:a)b", "^a", "^b", "ab?", "a*", "k|s",
            "(a|b)+", "\\w+", ".", "\\s+", "[^\\n]{3}", "i\\b", "x?", "(?i)é", "ab \\S",
        )

    @Test
    fun textMatchesAsAScanOfTheWholeTextFindsItWherePagesStartAndEnd() {
        val random = Random(1)
        repeat(400) {
            val text = randomText(random, random.nextInt(0, 600))
            val pattern = randomPiece(random, text)
            val options = randomOptions(random, regex = false)
            val cursor = random.nextLong(0, text.toByteArray().size + 1L)
            val overlap = if (random.nextBoolean()) 4096 else 256
            assertEquals("$pattern $options in ${text.length}", reference(text, pattern, options), search(text, pattern, options, cursor, overlap))
        }
    }

    @Test
    fun regularExpressionsMatchAsOverTheWholeDocument() {
        val random = Random(2)
        repeat(400) {
            val text = randomText(random, random.nextInt(0, 600))
            val pattern = regexes[random.nextInt(regexes.size)]
            val options = randomOptions(random, regex = true)
            val cursor = random.nextLong(0, text.toByteArray().size + 1L)
            val overlap = if (random.nextBoolean()) 4096 else 256
            assertEquals("$pattern $options", reference(text, pattern, options), search(text, pattern, options, cursor, overlap))
        }
    }

    @Test
    fun plainTextIsMatchedInBytesWhenItsCaseCountsOrItIsAscii() {
        assertTrue(compile("ab", SearchOptions()) is BytePattern)
        assertTrue(compile("é", SearchOptions(matchCase = true)) is BytePattern)
        assertTrue(compile("é", SearchOptions()) is RegexPattern)
        assertTrue(compile("ab", SearchOptions(regex = true)) is RegexPattern)
    }

    @Test
    fun ignoringCaseFindsLettersThatFoldToAscii() {
        assertEquals(listOf(Match(0, 3), Match(4, 5)), search("K k", "K"))
        assertEquals(listOf(Match(0, 2), Match(2, 3)), search("ſs", "S"))
        assertEquals(listOf(Match(0, 3)), search("K", "k"))
        assertEquals(emptyList<Match>(), search("K", "k", SearchOptions(matchCase = true)))
    }

    @Test
    fun wholeWordNeedsEachEndBesideAWordsEdge() {
        val options = SearchOptions(wholeWord = true)
        assertEquals(emptyList<Match>(), search("concat catalogue", "cat", options))
        assertEquals(listOf(Match(0, 3)), search("cat's", "cat", options))
        assertEquals(listOf(Match(5, 8)), search("éa_ cat", "cat", options))
        // An end that is not a word's character is an edge of its own.
        assertEquals(listOf(Match(3, 5)), search("abc-d", "-d", options))
    }

    @Test
    fun aMatchOfNoCharactersDoesNotCount() {
        assertEquals(listOf(Match(1, 3)), search("baa", "a*", SearchOptions(regex = true)))
    }

    @Test
    fun anInvalidPatternSaysWhyAndAnUnsupportedOneSaysSo() {
        val invalid = SearchQuery.compile("(ab", SearchOptions(regex = true)) as Compiled.Invalid
        assertEquals(Compiled.Problem.MISTAKE, invalid.problem)
        for (unsupported in listOf("(a)\\1", "(?<=a)b", "a(?!b)", "a*+")) {
            val compiled = SearchQuery.compile(unsupported, SearchOptions(regex = true))
            assertTrue(unsupported, compiled is Compiled.Invalid && compiled.problem == Compiled.Problem.UNSUPPORTED)
        }
        assertNull(SearchQuery.compile("", SearchOptions()))
    }

    @Test
    fun textWithRegularExpressionsCharactersIsFoundAsWritten() {
        assertEquals(listOf(Match(4, 11)), search("x.y (é|a)+ ", "(É|A)+", SearchOptions()))
    }

    @Test
    fun ignoringCaseInARegularExpressionFoldsUnicodeSimpleCase() {
        val options = SearchOptions(regex = true)
        assertEquals(listOf(Match(0, 2), Match(2, 4)), search("éÉ", "é", options))
        assertEquals(listOf(Match(0, 3), Match(3, 4), Match(4, 5)), search("\u212Akk", "k", options))
        // The dotless i and the dotted capital I fold only to themselves, unlike in `java.util.regex` and plain ASCII text.
        assertEquals(listOf(Match(2, 3)), search("ıi", "i", options))
        assertEquals(listOf(Match(0, 2), Match(2, 3)), search("ıi", "i", SearchOptions()))
    }

    @Test
    fun editsThenSearchingAgainFindWhatAFreshSearchFinds() {
        val random = Random(3)
        repeat(150) {
            var text = randomText(random, random.nextInt(0, 500))
            val regex = random.nextBoolean()
            val pattern = if (regex) regexes[random.nextInt(regexes.size)] else randomPiece(random, text)
            val options = randomOptions(random, regex)
            var version = tree(text)
            val search = Search(compile(pattern, options), version, random.nextLong(0, version.length + 1), pageSize = 61, overlap = 256)
            repeat(random.nextInt(1, 8)) {
                repeat(random.nextInt(0, 6)) { search.step() }
                // An edit at characters' edges, as the editor makes.
                val from = random.nextInt(text.length + 1).let { if (it < text.length && text[it].isLowSurrogate()) it - 1 else it }
                var to = minOf(text.length, from + random.nextInt(0, 30))
                if (to < text.length && text[to].isLowSurrogate()) to++
                val inserted = randomText(random, random.nextInt(0, 5))
                val offset = Utf8.length(text, 0, from)
                val removed = Utf8.length(text, from, to)
                val bytes = inserted.toByteArray()
                version = version.replace(offset, removed, bytes)
                text = text.substring(0, from) + inserted + text.substring(to)
                search.edited(Document.Change(offset, removed, bytes.size.toLong()), version)
            }
            assertEquals("$pattern $options", reference(text, pattern, options), searchAll(search, version))
        }
    }

    @Test
    fun editsWhileAPageIsBeingSearchedLeaveTheSameMatches() {
        val random = Random(4)
        var text = randomText(random, 20_000)
        var version = tree(text)
        val options = SearchOptions(regex = true)
        val search = Search(compile("a\\w*b", options), version, 0, pageSize = 512, overlap = 1024)
        val thread = Thread(search::run).apply { start() }
        try {
            repeat(200) {
                val from = random.nextInt(text.length + 1).let { if (it < text.length && text[it].isLowSurrogate()) it - 1 else it }
                val inserted = randomText(random, random.nextInt(0, 4))
                val offset = Utf8.length(text, 0, from)
                val bytes = inserted.toByteArray()
                version = version.insert(offset, bytes)
                text = text.substring(0, from) + inserted + text.substring(from)
                search.edited(Document.Change(offset, 0, bytes.size.toLong()), version)
            }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!search.status().complete && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(reference(text, "a\\w*b", options), search.matchesIn(0, version.length + 1))
        } finally {
            search.cancel()
            thread.join(1000)
        }
    }

    @Test
    fun aPatternThatBacktracksWithoutEndInJavaFinishesInTime() {
        // `java.util.regex` tries every way of splitting the run before failing at each start, and would never finish.
        val version = tree("a".repeat(100_000) + "\n")
        val search = Search(compile("(a|aa)+b", SearchOptions(regex = true)), version, 0)
        val started = System.nanoTime()
        search.finish()
        assertTrue(search.status().complete)
        assertEquals(0L, search.status().found)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
    }

    @Test
    fun cancellingStopsALongScanOfOnePage() {
        // One page of 16 MB, which RE2/J takes far longer than a moment to scan.
        val length = 16 shl 20
        val version = tree("ab".repeat(length / 2))
        val search = Search(compile("(a|b|ab)+c", SearchOptions(regex = true)), version, 0, pageSize = length, overlap = 4096)
        val thread = Thread(search::run).apply { start() }
        Thread.sleep(100)
        assertTrue("The page should still be being searched", thread.isAlive && !search.status().complete)
        val cancelled = System.nanoTime()
        search.cancel()
        thread.join(1000)
        assertFalse(thread.isAlive)
        assertTrue((System.nanoTime() - cancelled) / 1_000_000 < 500)
    }

    @Test
    fun nextAndPreviousWrapAndTheRankCountsFromTheStart() {
        val text = "ab x ab x ab"
        val version = tree(text)
        val search = Search(compile("ab", SearchOptions()), version, cursor = 5, pageSize = 4, overlap = 16)
        fun ask(forward: Boolean, from: Long): Match? {
            var answer: Match? = Match(-1, -1)
            if (forward) search.next(from) { m, _ -> answer = m } else search.previous(from) { m, _ -> answer = m }
            while (answer == Match(-1, -1)) assertTrue(search.step())
            return answer
        }
        assertEquals(Match(5, 7), ask(forward = true, 5))
        assertEquals(Match(0, 2), ask(forward = true, 11))
        assertEquals(Match(10, 12), ask(forward = false, 0))
        assertEquals(Match(0, 2), ask(forward = false, 5))
        search.finish()
        assertEquals(2L, search.rank(Match(5, 7)))
        assertEquals(SearchStatus(3, complete = true, searched = 12, length = 12), search.status())
    }

    @Test
    fun nextWithNoMatchesAnswersNull() {
        val search = Search(compile("zz", SearchOptions()), tree("ab x ab"), 0, pageSize = 4, overlap = 16)
        var answered = false
        var answer: Match? = Match(0, 0)
        search.next(0) { m, _ ->
            answered = true
            answer = m
        }
        search.finish()
        assertTrue(answered)
        assertNull(answer)
    }

    @Test
    fun theRankIsUnknownUntilEveryPageIsSearched() {
        val version = tree("ab ".repeat(100))
        val search = Search(compile("ab", SearchOptions()), version, cursor = 150, pageSize = 30, overlap = 30)
        search.step()
        assertNull(search.rank(Match(150, 152)))
        assertFalse(search.status().complete)
    }

    @Test
    fun positionsBeyondTheBudgetAreFoundAgainWhenNeeded() {
        val text = "ab ".repeat(1000)
        val version = tree(text)
        val search = Search(compile("ab", SearchOptions()), version, 0, pageSize = 30, overlap = 30, budget = 40)
        search.show(0, 30)
        search.finish()
        assertEquals(1000L, search.status().found)
        assertEquals(10, search.matchesIn(0, 30).size)
        assertEquals(0, search.matchesIn(2700, 2730).size)
        var answer: Match? = null
        search.next(2700) { m, _ -> answer = m }
        while (answer == null) assertTrue(search.step())
        assertEquals(Match(2700, 2702), answer)
        search.show(2700, 2730)
        search.finish()
        assertEquals(10, search.matchesIn(2700, 2730).size)
        assertEquals(901L, search.rank(Match(2700, 2702)))
    }

    @Test
    fun aPatternThatWouldRecurseDeeplyInJavaFinishesWithoutFailing() {
        val search = Search(compile("(a|b)*c", SearchOptions(regex = true)), tree("ab".repeat(20_000)), 0)
        var uncaught: Throwable? = null
        val thread =
            Thread(search::run).apply {
                setUncaughtExceptionHandler { _, e -> uncaught = e }
                start()
            }
        val deadline = System.nanoTime() + 10_000_000_000
        while (!search.status().complete && System.nanoTime() < deadline) Thread.sleep(10)
        search.cancel()
        thread.join(1000)
        assertNull(uncaught)
        assertNull(search.failure)
        assertTrue(search.status().complete)
        assertEquals(0L, search.status().found)
    }

    @Test
    fun aMatchStartingInAShortPageAboveARangeIsFound() {
        var version = tree(".".repeat(27) + "abcde" + ".".repeat(28))
        val search = Search(compile("abcde", SearchOptions()), version, 0, pageSize = 10, overlap = 10)
        version = version.insert(15, "x".toByteArray())
        search.edited(Document.Change(15, 0, 1), version)
        search.finish()
        assertEquals(listOf(Match(28, 33)), search.matchesIn(32, 35))
    }

    @Test
    fun aRequestMovesOnWhenThePagesItNeedsDropEachOthersPositions() {
        // Each of the first two pages holds two matches, and the budget only one page's, so searching either drops the other's.
        val version = tree("B.B.......B.B......." + ".".repeat(10))
        val search = Search(compile("B", SearchOptions(matchCase = true)), version, 0, pageSize = 10, overlap = 10, budget = 3)
        search.finish()
        var answer: Match? = null
        search.next(5) { m, _ -> answer = m }
        var steps = 0
        while (answer == null && steps++ < 100) search.step()
        assertEquals(Match(10, 11), answer)
    }

    @Test
    fun anAnswerCountsTheChangesItsOffsetsFollow() {
        var version = tree("ab ab")
        val search = Search(compile("ab", SearchOptions()), version, 0)
        search.finish()
        var answer: Pair<Match?, Long>? = null
        search.next(1) { m, at -> answer = m to at }
        search.finish()
        assertEquals(Match(3, 5) to 0L, answer)
        search.edited(Document.Change.SAME, version)
        version = version.insert(0, "x".toByteArray())
        search.edited(Document.Change(0, 0, 1), version)
        search.next(2) { m, at -> answer = m to at }
        search.finish()
        assertEquals(Match(4, 6) to 1L, answer)
    }

    @Test
    fun ticksMarkTheSlicesThatHoldMatches() {
        val version = tree("ab" + " ".repeat(96) + "ab")
        val search = Search(compile("ab", SearchOptions()), version, 0, pageSize = 30, overlap = 30)
        search.finish()
        val ticks = search.ticks(10)
        assertEquals(listOf(0, 9), ticks.indices.filter { ticks[it] })
    }
}
