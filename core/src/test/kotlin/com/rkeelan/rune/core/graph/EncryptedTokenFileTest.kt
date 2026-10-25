package com.rkeelan.rune.core.graph

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** An AES key made in software, as the Android Keystore would make one, which a test can lose or break. */
class SoftwareKey : TokenKey {
    var current: SecretKey? = null
    var deletions = 0

    /** Whether [key] throws, as a Keystore that cannot reach its key does. */
    var broken = false

    override fun key(): SecretKey {
        if (broken) throw KeyStoreException("The Keystore failed")
        return current ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { current = it }
    }

    override fun delete() {
        current = null
        deletions++
    }
}

/**
 * The refresh token encrypted in a file: read back as it was saved, never in the clear, and counted as no sign-in, with the file
 * and key deleted, when it cannot be read back.
 */
class EncryptedTokenFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = SoftwareKey()
    private val changes = ArrayList<Boolean>()
    private val file: File by lazy { File(folder.root, "onedrive/refresh-token") }
    private val store by lazy { EncryptedTokenFile(file, key) { changes += it } }
    private val fake = FakeGraph()

    @After
    fun tearDown() = fake.close()

    @Test
    fun `a saved token reads back, and the file never holds it in the clear`() {
        assertFalse(store.exists)
        store.save("refresh-secret")
        assertTrue(store.exists)
        assertEquals("refresh-secret", store.load())
        assertFalse(file.readBytes().decodeToString().contains("refresh-secret"))
        assertEquals(listOf(true), changes)
        assertFalse(File(file.parentFile, "refresh-token.partial").exists())
    }

    @Test
    fun `each save encrypts with an IV of its own`() {
        store.save("refresh-secret")
        val first = file.readBytes()
        store.save("refresh-secret")
        val second = file.readBytes()
        assertEquals(first.size, second.size)
        assertFalse(first.contentEquals(second))
        assertFalse(first.copyOfRange(1, 13).contentEquals(second.copyOfRange(1, 13)))
    }

    @Test
    fun `a new token replaces the old`() {
        store.save("refresh-1")
        store.save("refresh-2")
        assertEquals("refresh-2", store.load())
    }

    @Test
    fun `no file is no sign-in, and leaves the key alone`() {
        assertNull(store.load())
        assertEquals(0, key.deletions)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `a token under a key since lost is no sign-in, and the file and the key are deleted`() {
        store.save("refresh-secret")
        key.current = null
        assertNull(store.load())
        assertFalse(file.exists())
        assertEquals(1, key.deletions)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun `a damaged file is no sign-in, and is deleted`() {
        val damages = listOf<(ByteArray) -> ByteArray>(
            { it.copyOf(it.size - 1) },
            { it.copyOf(13) },
            { ByteArray(0) },
            { it.copyOf().also { bytes -> bytes[0] = 2 } },
            { it.copyOf().also { bytes -> bytes[5] = (bytes[5] + 1).toByte() } },
            { it.copyOf().also { bytes -> bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte() } },
        )
        for ((i, damage) in damages.withIndex()) {
            store.save("refresh-secret")
            file.writeBytes(damage(file.readBytes()))
            assertNull("damage $i", store.load())
            assertFalse("damage $i", file.exists())
        }
    }

    @Test
    fun `a key the Keystore cannot reach loses the token on loading`() {
        store.save("refresh-secret")
        key.broken = true
        assertNull(store.load())
        assertFalse(file.exists())
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun `a token that cannot be encrypted is not kept, and the save throws`() {
        store.save("refresh-1")
        key.broken = true
        try {
            store.save("refresh-2")
            fail("The save should throw")
        } catch (_: KeyStoreException) {
            // As expected.
        }
        assertFalse(file.exists())
        assertEquals(1, key.deletions)
        key.broken = false
        assertNull(store.load())
    }

    @Test
    fun `wiping deletes the file and keeps the key`() {
        store.save("refresh-secret")
        val kept = key.current!!.encoded
        store.wipe()
        assertFalse(file.exists())
        assertNull(store.load())
        assertArrayEquals(kept, key.current!!.encoded)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun `a refresh refused with invalid_grant deletes the file`() {
        store.save(fake.signIn())
        val client = GraphClient(AccessTokens(fake.clientId, store, fake.endpoints), fake.endpoints)
        assertTrue(client.root(Cancellation()) is GraphResult.Success)
        assertTrue(fake.isRefreshTokenValid(store.load()!!))

        fake.refusal = "invalid_grant"
        fake.expireAccessTokens()
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertFalse(file.exists())
        assertEquals(listOf(true, true, false), changes)
    }

    @Test
    fun `a token that cannot be read back needs sign-in without asking the token endpoint`() {
        store.save(fake.signIn())
        key.current = null
        val client = GraphClient(AccessTokens(fake.clientId, store, fake.endpoints), fake.endpoints)
        assertEquals(GraphResult.SignInNeeded, client.root(Cancellation()))
        assertTrue(fake.requests.isEmpty())
        assertFalse(file.exists())
    }
}
