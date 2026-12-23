package com.example.crypto

import com.example.core.ChainConstants
import org.bouncycastle.asn1.x9.X9ECParameters
import org.bouncycastle.crypto.digests.KeccakDigest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.math.ec.ECAlgorithms
import org.bouncycastle.math.ec.ECPoint
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer

data class DecodedPaymasterData(
    val paymasterAddress: String,
    val validUntilSec: Long,
    val validAfterSec: Long,
    val sponsorUuidHex: String,
    val byteLength: Int,
    val isExpectedAddress: Boolean,
    val isWindowValid: Boolean,
    val allowAnyBundler: Boolean = false,
    val precheckBalance: Boolean = false,
    val prepaymentRequired: Boolean = false,
    val tokenAddress: String = "",
    val receiverAddress: String = "",
    val postOpGas: Long = 0L,
    val paymasterSigBytes: Int = 0
)

data class VerifiedBatchCall(
    val valid: Boolean,
    val targets: List<String>,
    val error: String? = null
)

data class UserOpV06(
    val sender: String,
    val nonce: BigInteger,
    val initCode: String = "0x",
    val callData: String,
    val callGasLimit: BigInteger,
    val verificationGasLimit: BigInteger,
    val preVerificationGas: BigInteger,
    val maxFeePerGas: BigInteger,
    val maxPriorityFeePerGas: BigInteger,
    val paymasterAndData: String = "0x",
    val signature: String = ChainConstants.STUB_SIGNATURE_HEX
)

data class SignedEip1559Tx(
    val rawTxHex: String,
    val txHashHex: String,
    val senderAddress: String,
    val yParity: Int
)

object EthCrypto {
    private val curveParams: X9ECParameters = CustomNamedCurves.getByName("secp256k1")
    private val domainParams = ECDomainParameters(curveParams.curve, curveParams.g, curveParams.n, curveParams.h)
    private val HALF_CURVE_ORDER: BigInteger = curveParams.n.shiftRight(1)

    fun keccak256(input: ByteArray): ByteArray {
        val digest = KeccakDigest(256)
        digest.update(input, 0, input.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }

    fun toHex(bytes: ByteArray, prefix: Boolean = true): String {
        val chars = "0123456789abcdef".toCharArray()
        val sb = StringBuilder(bytes.size * 2 + if (prefix) 2 else 0)
        if (prefix) sb.append("0x")
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(chars[v ushr 4])
            sb.append(chars[v and 0x0F])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().trim('"', '\'').replace("\\s".toRegex(), "").removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty()) return ByteArray(0)
        val normalized = if (clean.length % 2 == 1) "0$clean" else clean
        val out = ByteArray(normalized.length / 2)
        for (i in out.indices) {
            val idx = i * 2
            out[i] = normalized.substring(idx, idx + 2).toInt(16).toByte()
        }
        return out
    }

    fun padLeft32(bytes: ByteArray): ByteArray {
        val out = ByteArray(32)
        val copyLen = minOf(bytes.size, 32)
        System.arraycopy(bytes, bytes.size - copyLen, out, 32 - copyLen, copyLen)
        return out
    }

    fun encodeUint256(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        return padLeft32(unsigned)
    }

    fun encodeAddress(address: String): ByteArray {
        val bytes = hexToBytes(address)
        require(bytes.size == 20) { "Invalid address length: ${bytes.size}" }
        return padLeft32(bytes)
    }

    fun encodeBytesDynamic(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(encodeUint256(BigInteger.valueOf(data.size.toLong())))
        out.write(data)
        val rem = data.size % 32
        if (rem != 0) {
            out.write(ByteArray(32 - rem))
        }
        return out.toByteArray()
    }

    fun agentNonceKey(): BigInteger {
        val hash = keccak256(ChainConstants.NONCE_KEY_LABEL.toByteArray(Charsets.UTF_8))
        // uint192 = 24 bytes
        return BigInteger(1, hash.copyOfRange(0, 24))
    }

    fun encodeGetNonce(sender: String, key: BigInteger = agentNonceKey()): String {
        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_GET_NONCE))
        out.write(encodeAddress(sender))
        out.write(encodeUint256(key))
        return toHex(out.toByteArray())
    }

    fun encodeErc20BalanceOf(account: String): String {
        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_ERC20_BALANCE_OF))
        out.write(encodeAddress(account))
        return toHex(out.toByteArray())
    }

    fun encodeErc20Transfer(to: String, amountAtomic: BigInteger): String {
        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_ERC20_TRANSFER))
        out.write(encodeAddress(to))
        out.write(encodeUint256(amountAtomic))
        return toHex(out.toByteArray())
    }

    fun encodeErc20Allowance(owner: String, spender: String): String {
        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_ERC20_ALLOWANCE))
        out.write(encodeAddress(owner))
        out.write(encodeAddress(spender))
        return toHex(out.toByteArray())
    }

    fun encodeErc20Approve(spender: String, amountAtomic: BigInteger): String {
        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_ERC20_APPROVE))
        out.write(encodeAddress(spender))
        out.write(encodeUint256(amountAtomic))
        return toHex(out.toByteArray())
    }

    /**
     * Encodes SimpleAccount executeBatch(address[] dest, bytes[] func) -> selector 0x18dfb3c7.
     * NO values array (Appendix A).
     */
    fun encodeExecuteBatch(dests: List<String>, calls: List<String>): String {
        require(dests.size == calls.size && dests.isNotEmpty()) { "dests and calls must be non-empty and equal length" }
        val encodedDestArray = ByteArrayOutputStream().apply {
            write(encodeUint256(BigInteger.valueOf(dests.size.toLong())))
            dests.forEach { write(encodeAddress(it)) }
        }.toByteArray()

        val callChunks = calls.map { encodeBytesDynamic(hexToBytes(it)) }
        val encodedBytesArray = ByteArrayOutputStream().apply {
            write(encodeUint256(BigInteger.valueOf(calls.size.toLong())))
            var offset = calls.size * 32
            for (chunk in callChunks) {
                write(encodeUint256(BigInteger.valueOf(offset.toLong())))
                offset += chunk.size
            }
            callChunks.forEach { write(it) }
        }.toByteArray()

        val out = ByteArrayOutputStream()
        out.write(hexToBytes(ChainConstants.SELECTOR_EXECUTE_BATCH))
        out.write(encodeUint256(BigInteger.valueOf(64L)))
        out.write(encodeUint256(BigInteger.valueOf((64 + encodedDestArray.size).toLong())))
        out.write(encodedDestArray)
        out.write(encodedBytesArray)
        return toHex(out.toByteArray())
    }

    /**
     * Decodes executeBatch(address[],bytes[]) back and verifies selector 0x18dfb3c7.
     */
    fun decodeAndVerifyExecuteBatch(callDataHex: String): VerifiedBatchCall {
        val bytes = hexToBytes(callDataHex)
        if (bytes.size < 4 + 64) {
            return VerifiedBatchCall(false, emptyList(), "callData too short")
        }
        val selector = toHex(bytes.copyOfRange(0, 4))
        if (selector != ChainConstants.SELECTOR_EXECUTE_BATCH) {
            return VerifiedBatchCall(false, emptyList(), "Forbidden selector $selector (expected ${ChainConstants.SELECTOR_EXECUTE_BATCH})")
        }
        val body = bytes.copyOfRange(4, bytes.size)
        return try {
            val destOffset = BigInteger(1, body.copyOfRange(0, 32)).toInt()
            if (destOffset < 64 || destOffset + 32 > body.size) {
                return VerifiedBatchCall(false, emptyList(), "Invalid dest offset")
            }
            val destCount = BigInteger(1, body.copyOfRange(destOffset, destOffset + 32)).toInt()
            if (destCount <= 0 || destCount > 16 || destOffset + 32 + destCount * 32 > body.size) {
                return VerifiedBatchCall(false, emptyList(), "Invalid dest array count: $destCount")
            }
            val targets = mutableListOf<String>()
            for (i in 0 until destCount) {
                val start = destOffset + 32 + i * 32
                val addr = toHex(body.copyOfRange(start + 12, start + 32)).lowercase()
                targets += addr
            }
            VerifiedBatchCall(true, targets)
        } catch (e: Exception) {
            VerifiedBatchCall(false, emptyList(), "ABI decode error: ${e.message}")
        }
    }

    /**
     * Exact EntryPoint v0.6 getUserOpHash computation.
     */
    fun computeUserOpHashV06(
        op: UserOpV06,
        entryPoint: String = ChainConstants.ENTRYPOINT_V06_ADDRESS,
        chainId: Long = ChainConstants.CHAIN_ID
    ): String {
        val pack = ByteArrayOutputStream().apply {
            write(encodeAddress(op.sender))
            write(encodeUint256(op.nonce))
            write(keccak256(hexToBytes(op.initCode)))
            write(keccak256(hexToBytes(op.callData)))
            write(encodeUint256(op.callGasLimit))
            write(encodeUint256(op.verificationGasLimit))
            write(encodeUint256(op.preVerificationGas))
            write(encodeUint256(op.maxFeePerGas))
            write(encodeUint256(op.maxPriorityFeePerGas))
            write(keccak256(hexToBytes(op.paymasterAndData)))
        }.toByteArray()
        val innerHash = keccak256(pack)
        val outer = ByteArrayOutputStream().apply {
            write(innerHash)
            write(encodeAddress(entryPoint))
            write(encodeUint256(BigInteger.valueOf(chainId)))
        }.toByteArray()
        return toHex(keccak256(outer))
    }

    /**
     * ABI-encodes EntryPoint v0.6 getUserOpHash(UserOperation) for live eth_call cross-check.
     * Selector is computed dynamically via keccak256 to guarantee accuracy.
     */
    fun encodeGetUserOpHashV06(op: UserOpV06): String {
        val sig = "getUserOpHash((address,uint256,bytes,bytes,uint256,uint256,uint256,uint256,uint256,bytes,bytes))"
        val selector = keccak256(sig.toByteArray(Charsets.UTF_8)).copyOfRange(0, 4)

        val initBytes = hexToBytes(op.initCode)
        val callBytes = hexToBytes(op.callData)
        val pmBytes = hexToBytes(op.paymasterAndData)
        val sigBytes = hexToBytes(op.signature)

        val initEnc = encodeBytesDynamic(initBytes)
        val callEnc = encodeBytesDynamic(callBytes)
        val pmEnc = encodeBytesDynamic(pmBytes)
        val sigEnc = encodeBytesDynamic(sigBytes)

        val headSize = 11 * 32
        val initOffset = headSize
        val callOffset = initOffset + initEnc.size
        val pmOffset = callOffset + callEnc.size
        val sigOffset = pmOffset + pmEnc.size

        val tupleBody = ByteArrayOutputStream().apply {
            write(encodeAddress(op.sender))
            write(encodeUint256(op.nonce))
            write(encodeUint256(BigInteger.valueOf(initOffset.toLong())))
            write(encodeUint256(BigInteger.valueOf(callOffset.toLong())))
            write(encodeUint256(op.callGasLimit))
            write(encodeUint256(op.verificationGasLimit))
            write(encodeUint256(op.preVerificationGas))
            write(encodeUint256(op.maxFeePerGas))
            write(encodeUint256(op.maxPriorityFeePerGas))
            write(encodeUint256(BigInteger.valueOf(pmOffset.toLong())))
            write(encodeUint256(BigInteger.valueOf(sigOffset.toLong())))
            write(initEnc)
            write(callEnc)
            write(pmEnc)
            write(sigEnc)
        }.toByteArray()

        // Outer param 0 is a single dynamic struct tuple -> offset 0x20 followed by tupleBody
        val out = ByteArrayOutputStream().apply {
            write(selector)
            write(encodeUint256(BigInteger.valueOf(32L)))
            write(tupleBody)
        }
        return toHex(out.toByteArray())
    }

    fun generateSecp256k1PrivateKeyHex(): String {
        val rng = java.security.SecureRandom()
        val buf = ByteArray(32)
        while (true) {
            rng.nextBytes(buf)
            val candidate = BigInteger(1, buf)
            if (candidate > BigInteger.ZERO && candidate < domainParams.n) {
                return toHex(buf, prefix = true)
            }
        }
    }

    fun deriveEthAddress(privateKeyHex: String): String {
        val priv = BigInteger(1, hexToBytes(privateKeyHex))
        require(priv > BigInteger.ZERO && priv < domainParams.n) { "Invalid secp256k1 private key" }
        val pubPoint: ECPoint = domainParams.g.multiply(priv).normalize()
        val uncompressed = pubPoint.getEncoded(false) // 65 bytes: 0x04 || X || Y
        val hash = keccak256(uncompressed.copyOfRange(1, 65))
        return toHex(hash.copyOfRange(12, 32))
    }

    fun personalSignMessageHash(message: ByteArray): ByteArray {
        val prefix = "\u0019Ethereum Signed Message:\n${message.size}".toByteArray(Charsets.UTF_8)
        return keccak256(prefix + message)
    }

    fun personalSign(privateKeyHex: String, message: ByteArray): String {
        val digest = personalSignMessageHash(message)
        val priv = BigInteger(1, hexToBytes(privateKeyHex))
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        signer.init(true, ECPrivateKeyParameters(priv, domainParams))
        val sig = signer.generateSignature(digest)
        val r = sig[0]
        var s = sig[1]
        if (s > HALF_CURVE_ORDER) {
            s = domainParams.n.subtract(s)
        }
        val expectedAddr = deriveEthAddress(privateKeyHex).lowercase()
        var recId = -1
        for (i in 0..3) {
            val recovered = recoverAddress(digest, r, s, i)
            if (recovered?.lowercase() == expectedAddr) {
                recId = i
                break
            }
        }
        require(recId in 0..1) { "Failed to recover secp256k1 signer parity" }
        val out = ByteArray(65)
        System.arraycopy(encodeUint256(r), 0, out, 0, 32)
        System.arraycopy(encodeUint256(s), 0, out, 32, 32)
        out[64] = (recId + 27).toByte()
        return toHex(out)
    }

    fun recoverPersonalSigner(message: ByteArray, signatureHex: String): String? {
        val sigBytes = hexToBytes(signatureHex)
        if (sigBytes.size != 65) return null
        val r = BigInteger(1, sigBytes.copyOfRange(0, 32))
        val s = BigInteger(1, sigBytes.copyOfRange(32, 64))
        val v = sigBytes[64].toInt() and 0xFF
        val recId = if (v >= 27) v - 27 else v
        if (recId !in 0..3) return null
        val digest = personalSignMessageHash(message)
        return recoverAddress(digest, r, s, recId)
    }

    private fun recoverAddress(hash32: ByteArray, r: BigInteger, s: BigInteger, recId: Int): String? {
        if (r.signum() <= 0 || s.signum() <= 0 || r >= domainParams.n || s >= domainParams.n) return null
        val i = BigInteger.valueOf(recId.toLong() / 2)
        val x = r.add(i.multiply(domainParams.n))
        val prime = curveParams.curve.field.characteristic
        if (x >= prime) return null
        val compressed = ByteArray(33)
        compressed[0] = if (recId % 2 == 1) 0x03 else 0x02
        val xBytes = encodeUint256(x)
        System.arraycopy(xBytes, 0, compressed, 1, 32)
        val rPoint = try {
            curveParams.curve.decodePoint(compressed)
        } catch (_: Exception) {
            return null
        }
        if (!rPoint.multiply(domainParams.n).isInfinity) return null
        val e = BigInteger(1, hash32)
        val eInv = BigInteger.ZERO.subtract(e).mod(domainParams.n)
        val rInv = r.modInverse(domainParams.n)
        val srInv = rInv.multiply(s).mod(domainParams.n)
        val eInvrInv = rInv.multiply(eInv).mod(domainParams.n)
        val q = ECAlgorithms.sumOfTwoMultiplies(domainParams.g, eInvrInv, rPoint, srInv).normalize()
        val pubBytes = q.getEncoded(false)
        return toHex(keccak256(pubBytes.copyOfRange(1, 65)).copyOfRange(12, 32))
    }

    /**
     * Decodes 194-byte Coinbase VerifyingPaymaster v0.6 paymasterAndData (Appendix A).
     */
    fun decodePaymasterAndData(paymasterAndDataHex: String, nowSec: Long = System.currentTimeMillis() / 1000L): DecodedPaymasterData? {
        val bytes = hexToBytes(paymasterAndDataHex)
        if (bytes.size < 32) return null
        val pmAddr = toHex(bytes.copyOfRange(0, 20))
        val validUntil = readUint48(bytes, 20)
        val validAfter = readUint48(bytes, 26)
        val sponsorUuid = if (bytes.size >= 48) toHex(bytes.copyOfRange(32, 48)) else "0x"
        val isExpected = pmAddr.equals(ChainConstants.EXPECTED_PAYMASTER_ADDRESS, ignoreCase = true)
        val windowOk = bytes.size >= 129 && validUntil >= nowSec + 15L && validAfter <= nowSec
        val allowAnyBundler = bytes.size >= 49 && (bytes[48].toInt() and 0xFF) != 0
        val precheckBalance = bytes.size >= 50 && (bytes[49].toInt() and 0xFF) != 0
        val prepaymentRequired = bytes.size >= 51 && (bytes[50].toInt() and 0xFF) != 0
        val tokenAddr = if (bytes.size >= 71) toHex(bytes.copyOfRange(51, 71)) else ""
        val receiverAddr = if (bytes.size >= 91) toHex(bytes.copyOfRange(71, 91)) else ""
        val postOpGas = if (bytes.size >= 129) readUint48(bytes, 123) else 0L
        val sigBytes = if (bytes.size > 129) bytes.size - 129 else 0
        return DecodedPaymasterData(
            paymasterAddress = pmAddr,
            validUntilSec = validUntil,
            validAfterSec = validAfter,
            sponsorUuidHex = sponsorUuid,
            byteLength = bytes.size,
            isExpectedAddress = isExpected,
            isWindowValid = windowOk,
            allowAnyBundler = allowAnyBundler,
            precheckBalance = precheckBalance,
            prepaymentRequired = prepaymentRequired,
            tokenAddress = tokenAddr,
            receiverAddress = receiverAddr,
            postOpGas = postOpGas,
            paymasterSigBytes = sigBytes
        )
    }

    private fun readUint48(bytes: ByteArray, offset: Int): Long {
        val buf = ByteBuffer.allocate(8)
        buf.put(0.toByte())
        buf.put(0.toByte())
        buf.put(bytes, offset, 6)
        buf.flip()
        return buf.long
    }

    fun bigIntToMinimalBytes(value: BigInteger): ByteArray {
        require(value.signum() >= 0) { "Negative BigInteger not allowed in RLP" }
        if (value.signum() == 0) return ByteArray(0)
        val raw = value.toByteArray()
        return if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
    }

    private fun rlpEncodeLength(len: Int, offset: Int): ByteArray {
        return when {
            len < 56 -> byteArrayOf((len + offset).toByte())
            else -> {
                val lenBytes = bigIntToMinimalBytes(BigInteger.valueOf(len.toLong()))
                val out = ByteArray(1 + lenBytes.size)
                out[0] = (lenBytes.size + offset + 55).toByte()
                System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
                out
            }
        }
    }

    fun rlpEncodeBytes(input: ByteArray): ByteArray {
        return if (input.size == 1 && (input[0].toInt() and 0xFF) < 0x80) {
            input
        } else {
            val prefix = rlpEncodeLength(input.size, 0x80)
            prefix + input
        }
    }

    fun rlpEncodeList(encodedItems: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in encodedItems) {
            out.write(item)
        }
        val payload = out.toByteArray()
        return rlpEncodeLength(payload.size, 0xC0) + payload
    }

    /**
     * Signs an EIP-1559 (type 0x02) Ethereum transaction using deterministic RFC6979 ECDSA
     * with canonical low-s and verifies yParity recovers the exact sender address.
     */
    fun signEip1559Tx(
        chainId: Long,
        nonce: BigInteger,
        maxPriorityFeePerGas: BigInteger,
        maxFeePerGas: BigInteger,
        gasLimit: BigInteger,
        toAddress: String,
        valueWei: BigInteger = BigInteger.ZERO,
        dataBytes: ByteArray = ByteArray(0),
        privateKeyHex: String
    ): SignedEip1559Tx {
        val toBytes = if (toAddress.isBlank()) ByteArray(0) else hexToBytes(toAddress)
        require(toBytes.isEmpty() || toBytes.size == 20) { "Invalid toAddress length: ${toBytes.size}" }
        val accessListRlp = rlpEncodeList(emptyList())
        val baseFields = listOf(
            rlpEncodeBytes(bigIntToMinimalBytes(BigInteger.valueOf(chainId))),
            rlpEncodeBytes(bigIntToMinimalBytes(nonce)),
            rlpEncodeBytes(bigIntToMinimalBytes(maxPriorityFeePerGas)),
            rlpEncodeBytes(bigIntToMinimalBytes(maxFeePerGas)),
            rlpEncodeBytes(bigIntToMinimalBytes(gasLimit)),
            rlpEncodeBytes(toBytes),
            rlpEncodeBytes(bigIntToMinimalBytes(valueWei)),
            rlpEncodeBytes(dataBytes),
            accessListRlp
        )
        val unsignedPayload = byteArrayOf(0x02) + rlpEncodeList(baseFields)
        val sigHash = keccak256(unsignedPayload)

        val priv = BigInteger(1, hexToBytes(privateKeyHex))
        require(priv > BigInteger.ZERO && priv < domainParams.n) { "Invalid secp256k1 private key" }
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        signer.init(true, ECPrivateKeyParameters(priv, domainParams))
        val sig = signer.generateSignature(sigHash)
        val r = sig[0]
        var s = sig[1]
        if (s > HALF_CURVE_ORDER) {
            s = domainParams.n.subtract(s)
        }
        val expectedAddr = deriveEthAddress(privateKeyHex)
        var yParity = -1
        for (i in 0..1) {
            val recovered = recoverAddress(sigHash, r, s, i)
            if (recovered?.equals(expectedAddr, ignoreCase = true) == true) {
                yParity = i
                break
            }
        }
        require(yParity in 0..1) { "EIP-1559 signer recovery failed" }

        val signedFields = baseFields + listOf(
            rlpEncodeBytes(bigIntToMinimalBytes(BigInteger.valueOf(yParity.toLong()))),
            rlpEncodeBytes(bigIntToMinimalBytes(r)),
            rlpEncodeBytes(bigIntToMinimalBytes(s))
        )
        val rawTx = byteArrayOf(0x02) + rlpEncodeList(signedFields)
        val txHash = keccak256(rawTx)
        return SignedEip1559Tx(
            rawTxHex = toHex(rawTx),
            txHashHex = toHex(txHash),
            senderAddress = expectedAddr,
            yParity = yParity
        )
    }

    /** Recovers sender address from a signed EIP-1559 tx hash + raw r, s, yParity (used in verification tests). */
    fun recoverRawDigestSigner(digest32: ByteArray, r: BigInteger, s: BigInteger, yParity: Int): String? {
        return recoverAddress(digest32, r, s, yParity)
    }
}
