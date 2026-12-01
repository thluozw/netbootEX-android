package com.thluozw.netbootEX.lan

import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AesGcmTest {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `round trips a password`() {
        val sealed = AesGcm.seal(key, "p@ssw0rd · 中文")
        assertNotEquals("p@ssw0rd · 中文", sealed)
        assertEquals("p@ssw0rd · 中文", AesGcm.open(key, sealed))
    }

    @Test
    fun `uses a fresh iv per seal`() {
        assertNotEquals(AesGcm.seal(key, "same"), AesGcm.seal(key, "same"))
    }

    @Test
    fun `rejects a tampered payload`() {
        val sealed = AesGcm.seal(key, "secret")
        val bytes = java.util.Base64.getDecoder().decode(sealed)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x5A).toByte()
        val tampered = java.util.Base64.getEncoder().encodeToString(bytes)
        assertThrows(AEADBadTagException::class.java) { AesGcm.open(key, tampered) }
    }

    @Test
    fun `rejects truncated payloads`() {
        assertTrue(AesGcm.open(key, "AAAA") == null)
    }
}
