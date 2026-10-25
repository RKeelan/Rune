package com.rkeelan.rune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

/** Microsoft's sign-in and a fake Graph server's keep their refresh tokens apart, so neither reads the other's. */
class TokenPlaceTest {
    private val files = File("files")

    @Test
    fun `a fake's sign-in keeps its token in a file and under a key of its own`() {
        val microsoft = TokenPlace.of(files, null)
        for (fake in listOf("http://10.0.2.2:18787", "http://10.0.2.2:9000")) {
            val place = TokenPlace.of(files, fake)
            assertNotEquals(microsoft.file, place.file)
            assertNotEquals(microsoft.alias, place.alias)
        }
    }

    @Test
    fun `Microsoft's sign-in keeps its token where a sign-in kept by an earlier build is found`() {
        assertEquals(File(files, "onedrive/refresh-token"), TokenPlace.of(files, null).file)
        assertEquals("onedrive-refresh-token", TokenPlace.of(files, null).alias)
    }
}
