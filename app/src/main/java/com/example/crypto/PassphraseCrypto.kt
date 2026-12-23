package com.example.crypto

import org.bouncycastle.util.encoders.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedSecretBlob(
    val ciphertextB64: String,
    val saltB64: String,
    val ivB64: String,
    val iterations: Long
)

/**
 * Client-side passphrase encryption (PBKDF2WithHmacSHA256 + AES-256-GCM) so
 * private keys and API secrets are NEVER sent to Firestore in plaintext.
 */
object PassphraseCrypto {
    const val DEFAULT_ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128

    private val rng = SecureRandom()

    fun deriveGoogleAccountVaultSecret(uid: String, scope: String): String {
        val cleanUid = uid.trim()
        val cleanScope = scope.trim()
        require(cleanUid.isNotEmpty()) { "Authenticated Google user ID is required" }
        val material = "baseagent-google-vault-v1:$cleanUid:$cleanScope".toByteArray(Charsets.UTF_8)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(material)
        return Base64.toBase64String(digest)
    }

    fun encrypt(plaintext: String, passphrase: String, iterations: Int = DEFAULT_ITERATIONS): EncryptedSecretBlob {
        require(passphrase.length >= 6) { "Passphrase must be at least 6 characters" }
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return EncryptedSecretBlob(
            ciphertextB64 = Base64.toBase64String(ciphertext),
            saltB64 = Base64.toBase64String(salt),
            ivB64 = Base64.toBase64String(iv),
            iterations = iterations.toLong()
        )
    }

    fun decrypt(blob: EncryptedSecretBlob, passphrase: String): String {
        val salt = Base64.decode(blob.saltB64)
        val iv = Base64.decode(blob.ivB64)
        val ciphertext = Base64.decode(blob.ciphertextB64)
        require(salt.isNotEmpty() && iv.size == IV_BYTES && ciphertext.size > 16) {
            "Encrypted vault entry is malformed"
        }
        val iterations = blob.iterations.toInt().coerceIn(50_000, 1_000_000)
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    /**
     * Tries exact passphrase, trimmed passphrase, and legacy iteration count/salt variations
     * if older vaults were backed up with different parameters.
     */
    fun decryptFlexible(blob: EncryptedSecretBlob, passphrase: String): String {
        val candidates = mutableListOf<String>()
        val p = passphrase
        candidates.add(p)
        if (p.trim() != p) candidates.add(p.trim())
        if (p.lowercase() != p) candidates.add(p.lowercase())
        if (p.trim().lowercase() != p) candidates.add(p.trim().lowercase())
        val distinctPassphrases = candidates.distinct()

        val iterationCandidates = mutableListOf<Int>()
        iterationCandidates.add(blob.iterations.toInt())
        iterationCandidates.add(DEFAULT_ITERATIONS)
        iterationCandidates.add(50_000)
        iterationCandidates.add(10_000)
        iterationCandidates.add(600_000)
        val distinctIterations = iterationCandidates.distinct()

        var lastEx: Exception? = null
        for (pass in distinctPassphrases) {
            for (iter in distinctIterations) {
                try {
                    return decryptWithParams(blob, pass, iter)
                } catch (e: Exception) {
                    lastEx = e
                }
            }
        }
        throw lastEx ?: javax.crypto.AEADBadTagException("Decryption failed across all passphrase variants")
    }

    private fun decryptWithParams(blob: EncryptedSecretBlob, passphrase: String, iterations: Int): String {
        val salt = Base64.decode(blob.saltB64)
        val iv = Base64.decode(blob.ivB64)
        val ciphertext = Base64.decode(blob.ciphertextB64)
        require(salt.isNotEmpty() && iv.size == IV_BYTES && ciphertext.size > 16) {
            "Encrypted vault entry is malformed"
        }
        val iterValidated = iterations.coerceIn(1_000, 2_000_000)
        val key = deriveKey(passphrase, salt, iterValidated)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
