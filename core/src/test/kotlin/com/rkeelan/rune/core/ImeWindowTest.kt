package com.rkeelan.rune.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ImeWindowTest {
    private val samples = listOf("a", "é", "€", "😀", "\n", "z")

    private fun randomText(random: Random, length: Int) = buildString { repeat(length) { append(samples[random.nextInt(samples.size)]) } }

    @Test
    fun decodeMatchesTheJdkAndMapsEveryChar() {
        val random = Random(7)
        repeat(200) {
            val text = randomText(random, random.nextInt(0, 50))
            val bytes = text.toByteArray()
            val decoded = Utf8.decode(bytes)
            assertEquals(text, decoded.text)
            assertEquals(bytes.size.toLong(), Utf8.length(text))
            for (i in 0..text.length) {
                // An index between the halves of a surrogate pair is not a char boundary.
                if (i in 1 until text.length && text[i].isLowSurrogate()) continue
                assertEquals(Utf8.length(text, 0, i), decoded.charToByte[i].toLong())
            }
        }
    }

    @Test
    fun malformedBytesDecodeOneReplacementPerByte() {
        val bytes = byteArrayOf('a'.code.toByte(), 0xE2.toByte(), 0x82.toByte(), 'b'.code.toByte(), 0xFF.toByte())
        val decoded = Utf8.decode(bytes)
        assertEquals("a��b�", decoded.text)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), decoded.charToByte.toList())
    }

    @Test
    fun windowOffsetsRoundTrip() {
        val random = Random(11)
        repeat(100) {
            val text = randomText(random, 40)
            val window = ImeWindow(start = 1000)
            var i = 0
            while (i <= text.length) {
                val offset = window.toDocument(text, i)
                assertEquals(i, window.toWindow(text, offset))
                i += if (i < text.length && text[i].isHighSurrogate()) 2 else 1
            }
            assertEquals(-1, window.toWindow(text, 999))
            assertEquals(-1, window.toWindow(text, 1001L + text.toByteArray().size))
        }
    }

    @Test
    fun spansStopOnCharBoundaries() {
        val bytes = "€€€€€€€€€€".toByteArray()
        val policy = ImeWindowPolicy(radius = 7, margin = 1)
        val span = policy.span(15, bytes.size.toLong()) { bytes[it.toInt()] }
        assertFalse(Utf8.isContinuation(bytes[span.first.toInt()]))
        assertTrue(span.last + 1 == bytes.size.toLong() || !Utf8.isContinuation(bytes[(span.last + 1).toInt()]))
        assertTrue(15 in span)
    }

    @Test
    fun rebasesOnlyNearAnInnerEdge() {
        val policy = ImeWindowPolicy(radius = 100, margin = 10)
        // A window at the start of the document never rebases for the start edge.
        assertFalse(policy.needsRebase(2, 2, 200, ImeWindow(0), 200, 1000))
        assertTrue(policy.needsRebase(2, 2, 200, ImeWindow(50), 200, 1000))
        assertTrue(policy.needsRebase(195, 195, 200, ImeWindow(0), 200, 1000))
        assertFalse(policy.needsRebase(195, 195, 200, ImeWindow(800), 200, 1000))
    }
}
