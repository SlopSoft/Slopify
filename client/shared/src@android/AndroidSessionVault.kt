package slopsoft.slopify

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object AndroidSessionVault : SessionVault {
    private const val ALIAS = "slopify.session"
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey? = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as SecretKey?

    private fun generateKey(): SecretKey {
        val spec =
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    override fun store(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key() ?: generateKey())
        return cipher.iv.toHexString() + "." + cipher.doFinal(value.encodeToByteArray()).toHexString()
    }

    override fun read(reference: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val iv = reference.substringBefore('.').hexToByteArray()
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(key()), GCMParameterSpec(128, iv))
        return cipher.doFinal(reference.substringAfter('.').hexToByteArray()).decodeToString()
    }

    // The encrypted value lives entirely in connection.json and is removed by its atomic replacement.
    override fun remove(reference: String) = Unit
}
