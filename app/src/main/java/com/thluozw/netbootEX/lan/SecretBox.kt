package com.thluozw.netbootEX.lan

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Seals saved LAN passwords so the settings file never holds plaintext. */
@Singleton
class SecretBox @Inject constructor() {
    /** Returns an empty string when the Keystore is unusable; callers then keep the password unsaved. */
    fun seal(plain: String): String = if (plain.isEmpty()) "" else runCatching { AesGcm.seal(key(), plain) }.getOrDefault("")

    fun open(sealed: String): String =
        if (sealed.isEmpty()) "" else runCatching { AesGcm.open(key(), sealed) }.getOrNull().orEmpty()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(AndroidKeyStore).apply { load(null) }
        (store.getEntry(Alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, AndroidKeyStore)
        generator.init(
            KeyGenParameterSpec.Builder(Alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val AndroidKeyStore = "AndroidKeyStore"
        const val Alias = "netboot-lan-secret"
    }
}

/** AES/GCM framing shared with the JVM tests; the Keystore only supplies the key. */
internal object AesGcm {
    private const val Transformation = "AES/GCM/NoPadding"
    private const val IvLength = 12
    private const val TagBits = 128

    fun seal(key: SecretKey, plain: String): String {
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val payload = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(cipher.iv + payload)
    }

    fun open(key: SecretKey, sealed: String): String? {
        val bytes = Base64.getDecoder().decode(sealed)
        if (bytes.size <= IvLength) return null
        val cipher = Cipher.getInstance(Transformation)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TagBits, bytes, 0, IvLength))
        return String(cipher.doFinal(bytes, IvLength, bytes.size - IvLength), Charsets.UTF_8)
    }
}
