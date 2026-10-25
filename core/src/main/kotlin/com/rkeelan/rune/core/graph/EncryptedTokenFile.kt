package com.rkeelan.rune.core.graph

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The AES key that a refresh token is encrypted with. On the phone it is held in the Android Keystore, and never leaves it. */
interface TokenKey {
    /** The key, made first if there is none. */
    fun key(): SecretKey

    /** Deletes the key, so that the next [key] makes a new one. */
    fun delete()
}

/**
 * A [RefreshTokenStore] that keeps the refresh token in [file], encrypted with AES-GCM under [key]. It tells [changed] whether
 * it holds a token each time it saves one or stops holding one.
 *
 * The file holds a version byte, the 12-byte IV the cipher chose, and the ciphertext with its 16-byte tag. It is written beside
 * [file] and renamed into place, so it is never left half written. A token that cannot be read back, because the file is
 * damaged or the key has been lost or changed, counts as no sign-in: the file and the key are deleted, so that the next sign-in
 * starts afresh. So does a token that cannot be encrypted, and [save] then throws.
 */
class EncryptedTokenFile(private val file: File, private val key: TokenKey, private val changed: (Boolean) -> Unit = {}) : RefreshTokenStore {
    private val partial = File(file.parentFile, "${file.name}.partial")

    /** Whether there is a token, though it may turn out not to decrypt. This only looks for the file. */
    val exists: Boolean get() = file.exists()

    @Synchronized
    override fun load(): String? {
        if (!file.exists()) return null
        return try {
            decrypt(file.readBytes())
        } catch (_: Exception) {
            // The Keystore can throw a GeneralSecurityException or a ProviderException, and the file an IOException. The token is
            // lost whichever it is.
            discard()
            null
        }
    }

    @Synchronized
    override fun save(token: String) {
        val encrypted = try {
            encrypt(token)
        } catch (e: Exception) {
            discard()
            throw e
        }
        file.parentFile?.mkdirs()
        FileOutputStream(partial).use { out ->
            out.write(encrypted)
            out.fd.sync()
        }
        Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        changed(true)
    }

    @Synchronized
    override fun wipe() {
        partial.delete()
        file.delete()
        changed(false)
    }

    /** Deletes the file and the key. */
    private fun discard() {
        partial.delete()
        file.delete()
        try {
            key.delete()
        } catch (_: Exception) {
            // A key that cannot be deleted stays. If it is why the token was lost, the next save fails too, and tries again.
        }
        changed(false)
    }

    private fun encrypt(token: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The cipher chooses the IV, as the Android Keystore insists, so that no two encryptions share one.
        cipher.init(Cipher.ENCRYPT_MODE, key.key())
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "The cipher chose an IV of ${iv.size} bytes" }
        return byteArrayOf(VERSION) + iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
    }

    private fun decrypt(stored: ByteArray): String {
        require(stored.size > HEADER_BYTES && stored[0] == VERSION) { "Not a token file" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key.key(), GCMParameterSpec(TAG_BITS, stored, 1, IV_BYTES))
        return cipher.doFinal(stored, HEADER_BYTES, stored.size - HEADER_BYTES).toString(Charsets.UTF_8)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val HEADER_BYTES = 1 + IV_BYTES
    }
}
