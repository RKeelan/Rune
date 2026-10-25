package com.rkeelan.rune.core.graph

import java.util.Base64

/**
 * OneDrive's quickXorHash, the only hash Graph gives for every file in a personal OneDrive, fed a file's bytes in order in any
 * number of pieces. Following Microsoft's reference implementation, each byte is XORed into a 160-bit value at a bit position
 * that moves on 11 bits for each byte, wrapping round, and the file's length is XORed into the value's last 8 bytes.
 */
class QuickXorHash {
    // The 160 bits, in two cells of 64 and a last cell of which only the low 32 count.
    private val cells = LongArray(3)
    private var length = 0L
    private var shiftSoFar = 0

    /** Feeds the hash [count] bytes of [bytes] from [offset], which follow those fed so far. */
    fun update(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
        var cell = shiftSoFar / 64
        var bit = shiftSoFar % 64
        val end = offset + count
        for (i in 0 until minOf(count, WIDTH_IN_BITS)) {
            val isLastCell = cell == cells.size - 1
            val bitsInCell = if (isLastCell) BITS_IN_LAST_CELL else 64
            if (bit <= bitsInCell - 8) {
                var j = offset + i
                while (j < end) {
                    cells[cell] = cells[cell] xor ((bytes[j].toLong() and 0xff) shl bit)
                    j += WIDTH_IN_BITS
                }
            } else {
                // The byte straddles this cell and the next, wrapping round to the first after the last.
                var xored = 0L
                var j = offset + i
                while (j < end) {
                    xored = xored xor (bytes[j].toLong() and 0xff)
                    j += WIDTH_IN_BITS
                }
                cells[cell] = cells[cell] xor (xored shl bit)
                val next = if (isLastCell) 0 else cell + 1
                cells[next] = cells[next] xor (xored ushr (bitsInCell - bit))
            }
            bit += SHIFT
            while (bit >= bitsInCell) {
                cell = if (isLastCell) 0 else cell + 1
                bit -= bitsInCell
            }
        }
        shiftSoFar = (shiftSoFar + SHIFT * (count % WIDTH_IN_BITS)) % WIDTH_IN_BITS
        length += count
    }

    /** The hash of the bytes fed so far, in base 64, as Graph gives it. */
    fun base64(): String = Base64.getEncoder().encodeToString(digest())

    /** The hash's 20 bytes. */
    fun digest(): ByteArray {
        val digest = ByteArray(WIDTH_IN_BITS / 8)
        for (i in digest.indices) digest[i] = (cells[i / 8] ushr (8 * (i % 8))).toByte()
        // The length, little-endian, XORed into the last 8 bytes.
        for (i in 0 until 8) digest[digest.size - 8 + i] = (digest[digest.size - 8 + i].toInt() xor (length ushr (8 * i)).toInt()).toByte()
        return digest
    }

    private companion object {
        const val WIDTH_IN_BITS = 160
        const val SHIFT = 11
        const val BITS_IN_LAST_CELL = 32
    }
}
