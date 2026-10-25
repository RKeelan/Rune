package com.rkeelan.rune.core.graph

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

/** quickXorHash matches Microsoft's reference, by test vectors from rclone's port of it, however its bytes are fed to it. */
class QuickXorHashTest {
    // Each input in base 64, and its hash, from rclone's backend/onedrive/quickxorhash/quickxorhash_test.go.
    private val vectors = listOf(
        "" to "AAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "Sg==" to "SgAAAAAAAAAAAAAAAQAAAAAAAAA=",
        "tbQ=" to "taAFAAAAAAAAAAAAAgAAAAAAAAA=",
        "/aNzzCFPS/A=" to "/RjFHJgRgicsAR4ACAAAAAAAAAA=",
        "J9iPGCbfZSTNyw==" to "J8DGIzBggm+UgQTNUgYAAAAAAAA=",
        "2fuxhBJXtpWFe8dOfdGeHw==" to "O9tHLAghgSvYohKFyMMxnNCHaHg=",
        "T6LYJIfDh81JrAK309H2JMJTXis=" to "zBTHrspn3mEcohlJdIUAbjGNaNg=",
        "DWAAX5/CIfrmErgZa8ot6ZraeSbu" to "LR2Z0PjuRYGKQB/mhQAuMrAGZbQ=",
        "NbYXsp5/K6mR+NmHwExjvWeWDJFnXTKWVlzYHoesp2E=" to "wjuAuWDiq04qDt1R8hHWDDcwVoQ=",
        "Mb7EGva2rEE5fENDL85P+BsapHEEjv2/siVhKjvAQe02feExVOQSkfmuYzU/kTF1MaKjPmKF/w+cbvwfdWL8aQ==" to "n1anP5NfvD4XDYWIeRPW3ZkPv1Y=",
        "ikwCorI7PKWz17EI50jZCGbV9JU2E8bXVfxNMg5zdmqSZ2NlsQPp0kqYIPjzwTg1MBtfWPg53k0h0P2naJNEVgrqpoHTfV2b3pJ4m0zYPTJmUX4Bg/lOxcnC" +
            "xAYKU29Y5F0U8Quz7ZXFBEweftXxJ7RS4r6N7BzJrPsLhY7hgck=" to "imAoFvCWlDn4yVw3/oq1PDbbm6U=",
        "qwGf2ESubE5jOUHHyc94ORczFYYbc2OmEzo+hBIyzJiNwAzC8PvJqtTzwkWkSslgHFGWQZR2BV5+uYTrYT7HVwRM40vqfj0dBgeDENyTenIOL1LHkjtDKoXE" +
            "nQ0mXAHoJ8PjbNC93zi5TovVRXTNzfGEs5dpWVqxUzb5lc7dwkyvOluBw482mQ4xrzYyIY1t+//OrNi1ObGXuUw2jBQOFfJVj2Y6BOyYmfB1y36eBxi3zxeG" +
            "5d5NYjm2GSh6e08QMAwu3zrINcqIzLOuNIiGXBtl7DjKt7b5wqi4oFiRpZsCyx2smhSrdrtK/CkdU6nDN+34vSR/M8rZpWQdBE7a8g==" to "WYT9JY3JIo/pEBp+tIM6Gt2nyTM=",
    )

    @Test
    fun `matches the reference's test vectors`() {
        for ((input, hash) in vectors) {
            val bytes = Base64.getDecoder().decode(input)
            assertEquals("Hash of ${bytes.size} bytes", hash, QuickXorHash().apply { update(bytes) }.base64())
        }
    }

    @Test
    fun `gives the same hash however the bytes are split`() {
        val bytes = Random(7).nextBytes(1_000_003)
        val whole = QuickXorHash().apply { update(bytes) }.base64()
        for (piece in listOf(1, 7, 160, 161, 4096, 327_680)) {
            val hash = QuickXorHash()
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(piece, bytes.size - offset)
                hash.update(bytes, offset, count)
                offset += count
            }
            assertEquals("Pieces of $piece", whole, hash.base64())
        }
    }
}
