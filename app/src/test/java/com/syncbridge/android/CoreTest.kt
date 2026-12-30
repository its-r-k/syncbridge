package com.syncbridge.android

import com.syncbridge.android.core.Crypto
import com.syncbridge.android.ui.parseHostPort
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

class CoreTest {
    @Test
    fun aesGcmRoundTrip() {
        val key = ByteArray(32) { it.toByte() }
        val plain = "hello from the phone".toByteArray()
        val enc = Crypto.aesGcmEncrypt(plain, key)
        assertEquals(12 + plain.size + 16, enc.size)
        assertArrayEquals(plain, Crypto.aesGcmDecrypt(enc, key))
    }

    @Test
    fun aesGcmRejectsTampering() {
        val key = ByteArray(32) { 7 }
        val enc = Crypto.aesGcmEncrypt("x".repeat(20).toByteArray(), key)
        enc[enc.size - 1] = (enc[enc.size - 1].toInt() xor 1).toByte()
        assertThrows(Exception::class.java) { Crypto.aesGcmDecrypt(enc, key) }
    }

    @Test
    fun rsaOaepSha256RoundTrip() {
        val pair = Crypto.newRsaKeyPair()
        val secret = ByteArray(32) { (it * 3).toByte() }
        val c = Cipher.getInstance("RSA/ECB/OAEPPadding")
        c.init(Cipher.ENCRYPT_MODE, pair.public,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        assertArrayEquals(secret, Crypto.rsaDecrypt(c.doFinal(secret), pair.private))
    }

    @Test
    fun hostPortParsing() {
        assertEquals("192.168.1.5" to 37400, parseHostPort("192.168.1.5"))
        assertEquals("192.168.1.5" to 4000, parseHostPort(" 192.168.1.5:4000 "))
        assertEquals("mypc.local" to 37400, parseHostPort("mypc.local"))
    }
}
