package com.rkeelan.rune.onedrive

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.rkeelan.rune.core.graph.TokenKey
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The AES-256 key in the Android Keystore, under [alias], that the refresh token is encrypted with. It never leaves the Keystore.
 * It needs no fingerprint or unlock, so a refresh works while the phone is locked: a key that refused then would count as a
 * lost token (see [com.rkeelan.rune.core.graph.EncryptedTokenFile]), and sign Rune out.
 */
class KeystoreTokenKey(private val alias: String) : TokenKey {
    override fun key(): SecretKey {
        (keyStore().getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun delete() = keyStore().deleteEntry(alias)

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
    }
}
