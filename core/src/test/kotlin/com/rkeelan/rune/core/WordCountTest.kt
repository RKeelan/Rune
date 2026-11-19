package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class WordCountTest {
    /** The words and characters in [text], as a pair. */
    private fun count(text: String): Pair<Long, Long> = WordCount.of(text).let { it.words to it.characters }

    @Test
    fun wordsAreRunsBetweenSpacesThatHoldALetterOrDigit() {
        assertEquals(2L to 11L, count("Hello world"))
        assertEquals(2L, count("  Hello \t world  ").first)
        assertEquals(1L, count("2026").first)
        assertEquals(0L, count("").first)
        assertEquals(0L, count("   ").first)
    }

    @Test
    fun markdownMarksOnTheirOwnAreNoWords() {
        assertEquals(1L, count("# Heading").first)
        assertEquals(1L, count("- item").first)
        assertEquals(1L, count("> quoted").first)
        // A number is a word, so an ordered list's number counts, as it does in Word.
        assertEquals(3L, count("1. first item").first)
        assertEquals(1L, count("**bold**").first)
        assertEquals(0L, count("--- *** | --- |").first)
        assertEquals(1L, count("[Rune](https://example.com)").first)
        assertEquals(1L, count("well-known").first)
        assertEquals(2L, count("it's — fine").first)
    }

    @Test
    fun charactersAreCodePointsOtherThanLineBreaks() {
        assertEquals(4L, count("a b\nc").second)
        assertEquals(2L to 2L, count("a\r\nb"))
        assertEquals(0L to 0L, count("\n\r\n\n"))
        assertEquals(1L to 1L, count("é"))
        assertEquals(1L to 2L, count("é"))
        assertEquals(0L to 2L, count("👍🏽"))
        assertEquals(2L to 3L, count("a\tb"))
    }

    @Test
    fun unicodeSpacesSeparateWords() {
        assertEquals(2L, count("a b").first)
        assertEquals(2L, count("a b").first)
        assertEquals(2L, count("a　b").first)
    }

    @Test
    fun eachChineseCharacterAndKanaIsAWord() {
        assertEquals(3L to 3L, count("日本語"))
        assertEquals(5L, count("Rune是编辑器").first)
        assertEquals(4L, count("カタカナ").first)
        assertEquals(4L to 5L, count("ひらがな。"))
        assertEquals(2L, count("한국어 단어").first)
    }

    @Test
    fun bytesThatAreNotUtf8CountAsACharacterEach() {
        val counter = WordCount()
        counter.feed(byteArrayOf(0xFF.toByte(), 'a'.code.toByte(), 0xC3.toByte()))
        val counted = counter.count()
        assertEquals(1L, counted.words)
        assertEquals(3L, counted.characters)
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun countBytes(bytes: ByteArray): TextCount = WordCount().apply { feed(bytes) }.count()

    @Test
    fun eachMaximalSubpartOfAnIllFormedSequenceIsOneCharacter() {
        // Beyond U+10FFFF.
        assertEquals(4L, countBytes(bytes(0xF4, 0x90, 0x80, 0x80)).characters)
        assertEquals(1L to 5L, countBytes(bytes(0xF4, 0xB9, 0x91, 0xA6, 0x49)).let { it.words to it.characters })
        // A surrogate's lead byte alone, then its continuation alone, as Unicode's maximal subparts have it.
        assertEquals(2L, countBytes(bytes(0xED, 0xA4)).characters)
        // Overlong, and a surrogate.
        assertEquals(3L, countBytes(bytes(0xE0, 0x80, 0x80)).characters)
        assertEquals(3L, countBytes(bytes(0xED, 0xA0, 0x80)).characters)
        // Cut short by a byte that cannot continue it, and cut short by the end.
        assertEquals(2L, countBytes(bytes(0xE2, 0x82, 0x41)).characters)
        assertEquals(1L, countBytes(bytes(0xE2, 0x82)).characters)
        assertEquals(1L, countBytes(bytes(0xF4, 0x8F, 0xBF, 0xBF)).characters)
    }

    @Test
    fun anyBytesCountWithoutFailingAndAlikeInChunks() {
        val random = Random(4)
        repeat(20_000) {
            val bytes = random.nextBytes(random.nextInt(16))
            val whole = countBytes(bytes)
            val counter = WordCount()
            var at = 0
            while (at < bytes.size) {
                val n = minOf(bytes.size - at, 1 + random.nextInt(4))
                counter.feed(bytes, at, n)
                at += n
            }
            assertEquals(bytes.joinToString(" ") { "%02x".format(it) }, whole, counter.count())
        }
    }

    /** The words and characters in [text], counted plainly from its code points, as a check on [WordCount]. */
    private fun reference(text: String): Pair<Long, Long> {
        fun separates(c: Int) = c == '\n'.code || c == '\r'.code || Character.isWhitespace(c) || Character.isSpaceChar(c)
        fun cjk(c: Int) = Character.UnicodeScript.of(c).let {
            it == Character.UnicodeScript.HAN || it == Character.UnicodeScript.HIRAGANA || it == Character.UnicodeScript.KATAKANA
        }
        var words = 0L
        var letter = false
        for (c in text.codePoints().toArray()) {
            when {
                separates(c) -> {
                    if (letter) words++
                    letter = false
                }

                cjk(c) -> {
                    if (letter) words++
                    letter = false
                    words++
                }

                Character.isLetterOrDigit(c) -> letter = true
            }
        }
        if (letter) words++
        return words to text.codePoints().filter { it != '\n'.code && it != '\r'.code }.count()
    }

    @Test
    fun countsAgreeWithAPlainCountOfCodePoints() {
        val random = Random(1)
        repeat(20_000) {
            val text = randomText(random)
            assertEquals(text, reference(text), count(text))
        }
    }

    @Test
    fun aCodePointSplitBetweenChunksCountsOnce() {
        val text = "naïve 日本 👍🏽 done"
        val bytes = text.toByteArray()
        val counter = WordCount()
        for (b in bytes) counter.feed(byteArrayOf(b))
        assertEquals(WordCount.of(text), counter.count())
    }

    private val alphabet = listOf("a", "Z", "7", " ", "\t", "\n", "\r\n", "-", "#", "*", "é", "é", "日", "カ", "한", "👍", " ", "—", "[x](y)")

    private fun randomText(random: Random): String = buildString { repeat(random.nextInt(40)) { append(alphabet[random.nextInt(alphabet.size)]) } }

    @Test
    fun countingInChunksOfAnySizeGivesTheCountOfTheWhole() {
        val random = Random(7)
        repeat(5_000) {
            val text = randomText(random)
            val bytes = text.toByteArray()
            val counter = WordCount()
            var at = 0
            while (at < bytes.size) {
                val n = minOf(bytes.size - at, 1 + random.nextInt(8))
                counter.feed(bytes, at, n)
                at += n
            }
            assertEquals(text, WordCount.of(text), counter.count())
        }
    }

    /** [text] cut at code point boundaries into [parts] stretches. */
    private fun cut(text: String, parts: Int, random: Random): List<String> {
        val points = text.codePoints().toArray()
        val cuts = List(parts - 1) { random.nextInt(points.size + 1) }.sorted()
        val bounds = listOf(0) + cuts + points.size
        return bounds.zipWithNext { a, b -> String(points, a, b - a) }
    }

    @Test
    fun stretchesCountedAloneAndJoinedGiveTheCountOfTheWhole() {
        val random = Random(11)
        repeat(5_000) {
            val text = randomText(random)
            val parts = cut(text, 1 + random.nextInt(4), random)
            val joined = parts.map(WordCount::of).reduce(TextCount::join)
            assertEquals("$parts", WordCount.of(text), joined)
        }
    }

    @Test
    fun aWordCutByASelectionCountsOnEachSide() {
        val before = WordCount.of("one tw")
        val selection = WordCount.of("o thr")
        val after = WordCount.of("ee four")
        assertEquals(2L, before.words)
        assertEquals(2L, selection.words)
        assertEquals(2L, after.words)
        assertEquals(4L, before.join(selection).join(after).words)
        assertEquals(WordCount.of("one two three four"), before.join(selection).join(after))
    }

    @Test
    fun aMarkCutFromItsWordJoinsItAgain() {
        assertEquals(1L, WordCount.of("**").join(WordCount.of("bold**")).words)
        assertEquals(1L, WordCount.of("bold").join(WordCount.of("**")).words)
        assertEquals(1L, WordCount.of("*").join(WordCount.of("*")).join(WordCount.of("b")).words)
        assertEquals(2L, WordCount.of("a").join(WordCount.of("\n")).join(WordCount.of("b")).words)
        assertEquals(1L, WordCount.of("a").join(WordCount.of("")).join(WordCount.of("b")).words)
    }
}
