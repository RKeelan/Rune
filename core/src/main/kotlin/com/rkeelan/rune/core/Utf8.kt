package com.rkeelan.rune.core

/** UTF-8 helpers that keep track of the correspondence between byte offsets and UTF-16 char indices. */
object Utf8 {
    fun isContinuation(b: Byte): Boolean = (b.toInt() and 0xC0) == 0x80

    /** The number of bytes that [text] from until to encodes to, matching String.toByteArray, which writes a lone surrogate as '?'. */
    fun length(text: CharSequence, from: Int = 0, to: Int = text.length): Long {
        var bytes = 0L
        var i = from
        while (i < to) {
            val c = text[i]
            when {
                c.code < 0x80 -> bytes += 1

                c.code < 0x800 -> bytes += 2

                c.isHighSurrogate() && i + 1 < to && text[i + 1].isLowSurrogate() -> {
                    bytes += 4
                    i++
                }

                c.isSurrogate() -> bytes += 1

                else -> bytes += 3
            }
            i++
        }
        return bytes
    }

    /** The index of the char of [text] that starts at [byteOffset], or that holds it if it falls inside a char. */
    fun charIndex(text: CharSequence, byteOffset: Long): Int {
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val step = if (text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) 2 else 1
            val next = bytes + length(text, i, i + step)
            if (next > byteOffset) return i
            bytes = next
            i += step
        }
        return text.length
    }

    /** Decoded text, with the byte offset at which each char starts; the last entry is the number of bytes. */
    class Decoded(val text: String, val charToByte: IntArray) {
        /** The index of the char that starts at, or holds, [byte]. */
        fun charAt(byte: Int): Int {
            var lo = 0
            var hi = text.length
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (charToByte[mid] <= byte) lo = mid else hi = mid - 1
            }
            return lo
        }
    }

    /** Decodes [bytes] from until to, replacing each byte of a malformed sequence with U+FFFD. */
    fun decode(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Decoded {
        val chars = StringBuilder(to - from)
        val map = IntArray(to - from + 1)
        var n = 0
        var i = from
        while (i < to) {
            val b0 = bytes[i].toInt() and 0xFF
            val need =
                when {
                    b0 < 0x80 -> 0
                    b0 in 0xC2..0xDF -> 1
                    b0 in 0xE0..0xEF -> 2
                    b0 in 0xF0..0xF4 -> 3
                    else -> -1
                }
            var cp = -1
            if (need == 0) {
                cp = b0
            } else if (need > 0) {
                var v = b0 and (0x3F shr need)
                var ok = i + need < to
                for (k in 1..need) {
                    if (!ok) break
                    val b = bytes[i + k].toInt() and 0xFF
                    if (b and 0xC0 != 0x80) ok = false else v = (v shl 6) or (b and 0x3F)
                }
                val min = intArrayOf(0, 0x80, 0x800, 0x10000)[need]
                if (ok && v >= min && v <= 0x10FFFF && v !in 0xD800..0xDFFF) cp = v
            }
            if (cp < 0) {
                map[n++] = i - from
                chars.append('�')
                i++
                continue
            }
            if (cp >= 0x10000) {
                map[n++] = i - from
                map[n++] = i - from
                chars.appendCodePoint(cp)
            } else {
                map[n++] = i - from
                chars.append(cp.toChar())
            }
            i += need + 1
        }
        map[n] = to - from
        return Decoded(chars.toString(), map.copyOf(n + 1))
    }
}

/**
 * The window of a document that the IME sees: text starting at document byte [start]. The IME's offsets are UTF-16 indices into
 * the window's text; these convert them to and from document byte offsets.
 */
class ImeWindow(val start: Long) {
    fun toDocument(text: CharSequence, charIndex: Int): Long = start + Utf8.length(text, 0, charIndex)

    /** The char index in the window of document offset [offset], or -1 if it is outside the window. */
    fun toWindow(text: CharSequence, offset: Long): Int {
        if (offset < start || offset > start + Utf8.length(text)) return -1
        return Utf8.charIndex(text, offset - start)
    }
}

/**
 * Where to place the IME's window, and when to move it (see the design's "The keyboard window"). A window spans up to [radius]
 * bytes either side of the cursor. It moves at once when the selection has left it, since the keyboard can then neither see nor
 * edit the text at the cursor. When the selection comes within [margin] chars of an edge that is not an end of the document, the
 * window moves once the keyboard has made no call for [quietMillis], because moving it restarts input, which drops any call the
 * keyboard has in flight: Gboard corrects a word in separate calls, and a restart between them would split it.
 */
data class ImeWindowPolicy(val radius: Int = 4096, val margin: Int = 512, val quietMillis: Long = 400) {
    sealed interface Move {
        /** The window stays where it is. */
        data object None : Move

        data object Now : Move

        /** Move at [time], on the clock the keyboard's calls were timed on, unless another call comes first. */
        data class At(val time: Long) : Move
    }

    /** The window around [cursor] as start until end, both on char boundaries. */
    fun span(cursor: Long, documentLength: Long, byteAt: (Long) -> Byte): LongRange {
        var start = maxOf(0, cursor - radius)
        var end = minOf(documentLength, cursor + radius)
        while (start < cursor && Utf8.isContinuation(byteAt(start))) start++
        while (end > cursor && end < documentLength && Utf8.isContinuation(byteAt(end))) end--
        // Nor between a CR and its LF, which the keyboard would take for half a line break.
        if (start in 1 until cursor && byteAt(start) == LineBreaks.LF && byteAt(start - 1) == LineBreaks.CR) start++
        if (end > cursor && end < documentLength && byteAt(end) == LineBreaks.LF && byteAt(end - 1) == LineBreaks.CR) end--
        return start until end
    }

    fun needsRebase(selectionStart: Int, selectionEnd: Int, textLength: Int, window: ImeWindow, windowBytes: Long, documentLength: Long): Boolean {
        val nearStart = window.start > 0 && minOf(selectionStart, selectionEnd) < margin
        val nearEnd = window.start + windowBytes < documentLength && textLength - maxOf(selectionStart, selectionEnd) < margin
        return nearStart || nearEnd
    }

    /**
     * What to do with the window, given whether the selection is [inWindow] at all, whether it is [nearEdge] (as [needsRebase]
     * says), and when the keyboard last called, [lastCall], at [now], both in milliseconds on the same clock.
     */
    fun decide(inWindow: Boolean, nearEdge: Boolean, lastCall: Long, now: Long): Move = when {
        !inWindow -> Move.Now
        !nearEdge -> Move.None
        now - lastCall >= quietMillis -> Move.Now
        else -> Move.At(lastCall + quietMillis)
    }
}
