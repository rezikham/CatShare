package moe.reimu.catshare

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object BleSecurity {
    private var localPrivateKey: ECPrivateKey
    private var localPublicKey: ECPublicKey

    init {
        val kg = KeyPairGenerator.getInstance("EC")
        kg.initialize(256)
        val kp = kg.generateKeyPair()
        localPublicKey = kp.public as ECPublicKey
        localPrivateKey = kp.private as ECPrivateKey
    }

    fun deriveSessionKey(publicKey: String): SessionCipher {
        val kf = KeyFactory.getInstance("EC")
        val otherPublicKey =
            kf.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(localPrivateKey)
        agreement.doPhase(otherPublicKey, true)
        val secret = agreement.generateSecret("TlsPremasterSecret")
        return SessionCipher(SecretKeySpec(secret.encoded, "AES"))
    }

    fun getEncodedPublicKey(): String {
        return Base64.getEncoder().encodeToString(localPublicKey.encoded)
    }

    /** Generate a fresh BLE ephemeral key pair (called when a receiver starts). */
    @Synchronized
    fun rotateKeyPair() {
        val kg = KeyPairGenerator.getInstance("EC")
        kg.initialize(256)
        val kp = kg.generateKeyPair()
        localPublicKey = kp.public as ECPublicKey
        localPrivateKey = kp.private as ECPrivateKey
    }


    class SessionCipher(private val key: SecretKeySpec) {
        // Wire format: 12-byte random nonce || AES-256-GCM ciphertext+tag.
        fun decrypt(encodedData: String): String {
            val data = Base64.getDecoder().decode(encodedData)
            if (data.size < 12 + 16) throw IllegalArgumentException("encrypted field too short")
            val nonce = data.copyOfRange(0, 12)
            val ciphertext = data.copyOfRange(12, data.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            return cipher.doFinal(ciphertext).decodeToString()
        }

        fun encrypt(data: String): String {
            val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val ciphertext = cipher.doFinal(data.toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(nonce + ciphertext)
        }
    }
}