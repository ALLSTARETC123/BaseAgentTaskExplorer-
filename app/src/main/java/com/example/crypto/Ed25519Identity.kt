package com.example.crypto

import org.bouncycastle.util.encoders.Base64
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

data class Ed25519AgentIdentity(
    val publicKeyBase58: String,
    val publicKeyBase64: String,
    val agentId: String
)

/**
 * Ed25519 signing and Base58 identity helper for BasedAgents AgentSig authentication.
 * Private key bytes never leave this class or get logged.
 */
object Ed25519Identity {
    private const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    fun generatePrivateKeyBase64(): String {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = pair.private as Ed25519PrivateKeyParameters
        return Base64.toBase64String(priv.encoded)
    }

    fun parsePrivateKey(rawInput: String): Ed25519PrivateKeyParameters {
        val cleaned = rawInput
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")

        // 1. Try 64-char hex raw seed
        if (Regex("^(0x)?[a-fA-F0-9]{64}$").matches(cleaned)) {
            return Ed25519PrivateKeyParameters(EthCrypto.hexToBytes(cleaned), 0)
        }
        // 2. Decode Base64
        val bytes = Base64.decode(cleaned)
        return when {
            bytes.size == 32 -> Ed25519PrivateKeyParameters(bytes, 0)
            bytes.size >= 48 -> {
                val pki = PrivateKeyInfo.getInstance(bytes)
                val octets = pki.parsePrivateKey() as org.bouncycastle.asn1.ASN1OctetString
                val seed = octets.octets
                if (seed.size == 32) {
                    Ed25519PrivateKeyParameters(seed, 0)
                } else {
                    Ed25519PrivateKeyParameters(bytes.copyOfRange(bytes.size - 32, bytes.size), 0)
                }
            }
            else -> throw IllegalArgumentException("Unsupported Ed25519 key length: ${bytes.size} bytes (expected 32-byte seed or PKCS#8 base64)")
        }
    }

    fun deriveIdentity(rawPrivateKey: String): Ed25519AgentIdentity {
        val priv = parsePrivateKey(rawPrivateKey)
        val pub: Ed25519PublicKeyParameters = priv.generatePublicKey()
        val pubBytes = pub.encoded
        val b58 = encodeBase58(pubBytes)
        val b64 = Base64.toBase64String(pubBytes)
        return Ed25519AgentIdentity(
            publicKeyBase58 = b58,
            publicKeyBase64 = b64,
            agentId = "ag_$b58"
        )
    }

    fun buildAgentSigHeaders(
        rawPrivateKey: String,
        method: String,
        path: String,
        bodyBytes: ByteArray = ByteArray(0)
    ): Map<String, String> {
        val priv = parsePrivateKey(rawPrivateKey)
        val pubBytes = priv.generatePublicKey().encoded
        val pubB58 = encodeBase58(pubBytes)
        val ts = (System.currentTimeMillis() / 1000L).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val bodyHash = sha256Hex(bodyBytes)
        val canonical = "${method.uppercase()}:$path:$ts:$bodyHash:$nonce"

        val signer = Ed25519Signer()
        signer.init(true, priv)
        val msg = canonical.toByteArray(Charsets.UTF_8)
        signer.update(msg, 0, msg.size)
        val sigBytes = signer.generateSignature()
        val sigB64 = Base64.toBase64String(sigBytes)

        return mapOf(
            "Authorization" to "AgentSig $pubB58:$sigB64",
            "X-Timestamp" to ts,
            "X-Nonce" to nonce
        )
    }

    /**
     * Signs raw UTF-8 message bytes with Ed25519 and returns Base64 signature
     * (used by BasedAgents /v1/register/complete challenge verification).
     */
    fun signUtf8Base64(rawPrivateKey: String, message: String): String {
        val priv = parsePrivateKey(rawPrivateKey)
        val signer = Ed25519Signer()
        signer.init(true, priv)
        val msgBytes = message.toByteArray(Charsets.UTF_8)
        signer.update(msgBytes, 0, msgBytes.size)
        return Base64.toBase64String(signer.generateSignature())
    }

    /**
     * Solves BasedAgents SHA-256 PoW: find 4-byte big-endian nonce N such that
     * sha256(pubkey_bytes || utf8(challenge) || N_be) has >= difficulty leading zero bits.
     * Returns 8-char zero-padded lowercase hex nonce string.
     */
    fun solveBasedAgentsPow(
        rawPrivateKey: String,
        challenge: String,
        difficultyBits: Int,
        maxAttempts: Int = 60_000_000
    ): String {
        val pubBytes = parsePrivateKey(rawPrivateKey).generatePublicKey().encoded
        val chalBytes = challenge.toByteArray(Charsets.UTF_8)
        val prefix = ByteArray(pubBytes.size + chalBytes.size)
        System.arraycopy(pubBytes, 0, prefix, 0, pubBytes.size)
        System.arraycopy(chalBytes, 0, prefix, pubBytes.size, chalBytes.size)

        val md = MessageDigest.getInstance("SHA-256")
        val nonceBytes = ByteArray(4)
        for (n in 0 until maxAttempts) {
            nonceBytes[0] = (n ushr 24).toByte()
            nonceBytes[1] = (n ushr 16).toByte()
            nonceBytes[2] = (n ushr 8).toByte()
            nonceBytes[3] = n.toByte()
            md.reset()
            md.update(prefix)
            val hash = md.digest(nonceBytes)
            if (hasLeadingZeroBits(hash, difficultyBits)) {
                return String.format(java.util.Locale.US, "%08x", n)
            }
        }
        throw IllegalStateException("PoW exceeded $maxAttempts iterations at difficulty $difficultyBits")
    }

    internal fun hasLeadingZeroBits(hash: ByteArray, bits: Int): Boolean {
        val fullBytes = bits / 8
        val remBits = bits % 8
        for (i in 0 until fullBytes) {
            if (hash[i].toInt() != 0) return false
        }
        if (remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            if ((hash[fullBytes].toInt() and mask) != 0) return false
        }
        return true
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return EthCrypto.toHex(md.digest(bytes), prefix = false)
    }

    fun encodeBase58(input: ByteArray): String {
        if (input.isEmpty()) return ""
        var zeros = 0
        while (zeros < input.size && input[zeros].toInt() == 0) zeros++
        val copy = input.copyOf()
        val encoded = CharArray(copy.size * 2)
        var outputStart = encoded.size
        var inputStart = zeros
        while (inputStart < copy.size) {
            var remainder = 0
            for (i in inputStart until copy.size) {
                val temp = remainder * 256 + (copy[i].toInt() and 0xFF)
                copy[i] = (temp / 58).toByte()
                remainder = temp % 58
            }
            encoded[--outputStart] = BASE58_ALPHABET[remainder]
            if (copy[inputStart].toInt() == 0) inputStart++
        }
        while (outputStart < encoded.size && encoded[outputStart] == BASE58_ALPHABET[0]) {
            outputStart++
        }
        repeat(zeros) {
            encoded[--outputStart] = BASE58_ALPHABET[0]
        }
        return String(encoded, outputStart, encoded.size - outputStart)
    }
}
