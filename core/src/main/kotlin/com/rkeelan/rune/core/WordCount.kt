package com.rkeelan.rune.core

/**
 * The words and characters in a stretch of text, counted as [WordCount] counts them, with what [join] needs to count two stretches
 * as one: whether the stretch starts and ends within a run of text between spaces, and whether those runs hold a word.
 */
data class TextCount(
    val words: Long,
    val characters: Long,
    /** Whether the stretch starts within a run, which a run ending the stretch before it would continue. */
    internal val startsInRun: Boolean = false,
    /** Whether the run the stretch starts within holds a letter or digit within the stretch. */
    internal val firstRunCounted: Boolean = false,
    /** Whether the stretch ends within a run, which a run starting the stretch after it would continue. */
    internal val endsInRun: Boolean = false,
    /** Whether the run the stretch ends within holds a letter or digit within the stretch. */
    internal val lastRunCounted: Boolean = false,
    /** Whether the whole stretch is one run, so that the run it starts within is the one it ends within. */
    internal val oneRun: Boolean = false,
    /** Whether the stretch holds no text at all, not even a line break. */
    internal val empty: Boolean = false,
) {
    /**
     * This stretch and [next], the stretch that follows it, counted as one: a run cut between them is one word, not two.
     */
    fun join(next: TextCount): TextCount {
        if (empty) return next
        if (next.empty) return this
        val joined = endsInRun && next.startsInRun
        val words = words + next.words - if (joined && lastRunCounted && next.firstRunCounted) 1 else 0
        val runCounted = lastRunCounted || next.firstRunCounted
        return TextCount(
            words,
            characters + next.characters,
            startsInRun = startsInRun,
            firstRunCounted = if (oneRun && joined) runCounted else firstRunCounted,
            endsInRun = next.endsInRun,
            lastRunCounted = if (next.oneRun && joined) runCounted else next.lastRunCounted,
            oneRun = oneRun && next.oneRun && joined,
        )
    }
}

/**
 * Counts the words and characters in UTF-8 text fed to it in chunks of any size, as the word count in the editor's menu shows them.
 *
 * A word is a run of text between spaces and line breaks that holds at least one letter or digit, so that a Markdown mark on its
 * own, such as `#`, `-`, or `>`, is no word, and `**bold**`, `well-known`, and `[Rune](https://example.com)` are one each. Each
 * Chinese character and each kana is a word of its own, as Word and Google Docs count them, since those scripts put no spaces
 * between words. A character is a Unicode code point other than a line break, so spaces and tabs count, and an emoji made of
 * several code points counts as several. Bytes that are not UTF-8 count as Unicode's decoders replace them, each maximal subpart
 * of an ill-formed sequence as one character: an overlong form, a surrogate, a code point beyond U+10FFFF, a stray continuation
 * byte, or a sequence cut short by a byte that cannot continue it, which is then counted afresh.
 */
class WordCount {
    private var words = 0L
    private var characters = 0L

    // Whether the last code point was within a run, whether that run holds a letter or digit yet, and whether it began the text.
    private var inRun = false
    private var runCounted = false
    private var runIsFirst = false

    private var started = false
    private var startsInRun = false
    private var firstRunCounted = false
    private var oneRun = true

    // A code point whose bytes are split between chunks: its bits so far, how many continuation bytes it still needs, and the
    // range the next of them must fall in, which rules out overlong forms, surrogates, and code points beyond U+10FFFF.
    private var pending = 0
    private var needed = 0
    private var lower = 0x80
    private var upper = 0xBF

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        val end = offset + length
        var i = offset
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            i++
            if (needed > 0) {
                if (b in lower..upper) {
                    pending = (pending shl 6) or (b and 0x3F)
                    lower = 0x80
                    upper = 0xBF
                    if (--needed == 0) codePoint(pending)
                    continue
                }
                // The sequence so far is one character, and the byte that cannot continue it starts afresh.
                needed = 0
                lower = 0x80
                upper = 0xBF
                codePoint(REPLACEMENT)
            }
            when {
                b < 0x80 -> ascii(b)
                b in 0xC2..0xDF -> start(b and 0x1F, 1)
                b in 0xE0..0xEF -> start(b and 0x0F, 2, if (b == 0xE0) 0xA0 else 0x80, if (b == 0xED) 0x9F else 0xBF)
                b in 0xF0..0xF4 -> start(b and 0x07, 3, if (b == 0xF0) 0x90 else 0x80, if (b == 0xF4) 0x8F else 0xBF)
                else -> codePoint(REPLACEMENT)
            }
        }
    }

    /** The count of the text fed so far, a code point cut off at its end counting as one character. */
    fun count(): TextCount {
        if (needed > 0) {
            needed = 0
            lower = 0x80
            upper = 0xBF
            codePoint(REPLACEMENT)
        }
        return TextCount(
            words,
            characters,
            startsInRun = startsInRun,
            firstRunCounted = firstRunCounted,
            endsInRun = inRun,
            lastRunCounted = inRun && runCounted,
            oneRun = started && oneRun && inRun,
            empty = !started,
        )
    }

    private fun start(bits: Int, continuation: Int, first: Int = 0x80, last: Int = 0xBF) {
        pending = bits
        needed = continuation
        lower = first
        upper = last
    }

    private fun ascii(b: Int) {
        when (CLASSES[b].toInt()) {
            BREAK -> {
                begin(false)
                endRun()
            }

            SPACE -> {
                begin(false)
                characters++
                endRun()
            }

            WORD -> {
                characters++
                inWord(true)
            }

            else -> {
                characters++
                inWord(false)
            }
        }
    }

    private fun codePoint(c: Int) {
        if (c < 0x80) return ascii(c)
        characters++
        when {
            Character.isWhitespace(c) || Character.isSpaceChar(c) -> {
                begin(false)
                endRun()
            }

            isCjk(c) -> {
                // A word of its own, which ends any run before it, and is no run that the next stretch could continue.
                begin(false)
                endRun()
                words++
            }

            else -> inWord(Character.isLetterOrDigit(c))
        }
    }

    /** Notes whether the text starts within a run, at its first code point. */
    private fun begin(run: Boolean) {
        if (started) return
        started = true
        startsInRun = run
    }

    private fun inWord(letter: Boolean) {
        val first = !started
        begin(true)
        if (!inRun) {
            inRun = true
            runCounted = false
            runIsFirst = first
        }
        if (letter && !runCounted) {
            runCounted = true
            words++
            if (runIsFirst) firstRunCounted = true
        }
    }

    private fun endRun() {
        oneRun = false
        inRun = false
        runCounted = false
        runIsFirst = false
    }

    companion object {
        private const val REPLACEMENT = 0xFFFD
        private const val BREAK = 0
        private const val SPACE = 1
        private const val WORD = 2
        private const val OTHER = 3

        private val CLASSES =
            ByteArray(128) { c ->
                when {
                    c == '\n'.code || c == '\r'.code -> BREAK
                    Character.isWhitespace(c) -> SPACE
                    Character.isLetterOrDigit(c) -> WORD
                    else -> OTHER
                }.toByte()
            }

        private fun isCjk(c: Int): Boolean {
            if (c < 0x2E80) return false
            val script = Character.UnicodeScript.of(c)
            return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA
        }

        /** Counts [text] whole. */
        fun of(text: String): TextCount = WordCount().apply { feed(text.toByteArray()) }.count()
    }
}
