package com.syncbridge.android.core

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto used by the SyncBridge tunnel. Pure JVM (no Android imports) so it can be unit-tested.
 *
 *  - Handshake: phone sends its RSA-2048 public key (X.509 DER, base64).
 *    PC answers with a random AES-256 key encrypted with RSA-OAEP (SHA-256, MGF1-SHA-256).
 *  - Tunnel: every frame is AES-256-GCM: 12-byte nonce || ciphertext || 16-byte tag.
 */
object Crypto {
    private val random = SecureRandom()

    private val OAEP = OAEPParameterSpec(
        "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT
    )

    fun newRsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun rsaDecrypt(data: ByteArray, privateKey: PrivateKey): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
        cipher.init(Cipher.DECRYPT_MODE, privateKey, OAEP)
        return cipher.doFinal(data)
    }

    fun aesGcmEncrypt(plain: ByteArray, key: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(plain)
    }

    fun aesGcmDecrypt(data: ByteArray, key: ByteArray): ByteArray {
        require(data.size > 12 + 16) { "frame too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, data, 0, 12)
        )
        return cipher.doFinal(data, 12, data.size - 12)
    }
}
