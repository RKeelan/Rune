package com.rkeelan.rune

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

/** Microsoft's sign-in and a fake Graph server's keep their refresh tokens apart, so neither reads the other's. */
class TokenPlaceTest {
    private val files = File("files")

    @Test
    fun `a fake's sign-in keeps its token in a file and under a key apart from Microsoft's`() {
        val microsoft = TokenPlace.of(files, null)
        val fake = TokenPlace.of(files, "http://10.0.2.2:18787")
        assertNotEquals(microsoft.file, fake.file)
        assertNotEquals(microsoft.alias, fake.alias)
    }

    @Test
    fun `Microsoft's sign-in keeps its token where a sign-in kept by an earlier build is found`() {
        assertEquals(File(files, "onedrive/refresh-token"), TokenPlace.of(files, null).file)
        assertEquals("onedrive-refresh-token", TokenPlace.of(files, null).alias)
    }
}
