package com.example.network

import com.example.core.ChainConstants
import com.example.crypto.DecodedPaymasterData
import com.example.crypto.EthCrypto
import com.example.crypto.UserOpV06
import com.example.data.SettingsEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

data class SmartAccountCheckResult(
    val ok: Boolean,
    val senderAddress: String,
    val ownerOnchain: String,
    val derivedOwner: String?,
    val entryPointOnchain: String,
    val isDeployed: Boolean,
    val usdcBalance: Double,
    val matchesExisting: Boolean,
    val detail: String
)

data class PaymasterHealthResult(
    val ok: Boolean,
    val localUserOpHash: String,
    val onchainUserOpHash: String?,
    val callGasRaw: String,
    val callGasPadded: String,
    val verificationGasRaw: String,
    val verificationGasPadded: String,
    val preVerificationGasRaw: String,
    val preVerificationGasPadded: String,
    val maxFeeGwei: String,
    val decodedPaymaster: DecodedPaymasterData?,
    val error: String?
)

data class SettlementReceiptResult(
    val confirmed: Boolean,
    val matchedAmountUsd: Double,
    val reason: String
)

data class UserOpSendResult(
    val ok: Boolean,
    val userOpHash: String? = null,
    val txHash: String? = null,
    val gasUsed: Long = 0L,
    val sponsoredGasUsd: Double = 0.0,
    val sponsoredCostUsd: Double = 0.0,
    val sponsorshipRefused: Boolean = false,
    val error: String? = null
)

class BaseRpcClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun validateExternalUrl(url: String): Boolean {
        return try {
            val uri = URI(url)
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "https") return false
            val host = uri.host?.lowercase() ?: return false
            if (host == "localhost" || host.endsWith(".local")) return false
            val addr = InetAddress.getByName(host)
            !(addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress)
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun rpcCall(url: String, method: String, params: JSONArray): JSONObject = withContext(Dispatchers.IO) {
        if (!validateExternalUrl(url)) {
            throw IllegalArgumentException("RPC endpoint must be a public HTTPS URL.")
        }
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", method)
            put("params", params)
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${bodyStr.take(300)}")
            }
            JSONObject(bodyStr)
        }
    }

    suspend fun getChainId(rpcUrl: String): Long {
        val res = rpcCall(rpcUrl, "eth_chainId", JSONArray())
        val hex = res.optString("result")
        return if (hex.startsWith("0x")) hex.removePrefix("0x").toLong(16) else -1L
    }

    suspend fun getCode(rpcUrl: String, address: String): String {
        val res = rpcCall(rpcUrl, "eth_getCode", JSONArray().put(address).put("latest"))
        return res.optString("result", "0x")
    }

    suspend fun ethCall(rpcUrl: String, to: String, dataHex: String): String {
        val callObj = JSONObject().apply {
            put("to", to)
            put("data", dataHex)
        }
        val res = rpcCall(rpcUrl, "eth_call", JSONArray().put(callObj).put("latest"))
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_call reverted"))
        }
        return res.optString("result", "0x")
    }

    suspend fun getUsdcBalance(rpcUrl: String, account: String): Double {
        val rawHex = ethCall(rpcUrl, ChainConstants.USDC_ADDRESS, EthCrypto.encodeErc20BalanceOf(account))
        val clean = rawHex.removePrefix("0x").ifBlank { "0" }
        val atomic = BigInteger(clean, 16)
        return BigDecimal(atomic).divide(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS), 6, RoundingMode.DOWN).toDouble()
    }

    suspend fun getEthBalance(rpcUrl: String, account: String): Double {
        if (!ChainConstants.isValidEthAddress(account)) return 0.0
        val res = rpcCall(rpcUrl, "eth_getBalance", JSONArray().put(account).put("latest"))
        val clean = res.optString("result", "0x0").removePrefix("0x").ifBlank { "0" }
        val wei = BigInteger(clean, 16)
        return BigDecimal(wei).divide(BigDecimal.TEN.pow(18), 8, RoundingMode.DOWN).toDouble()
    }

    suspend fun getAgentNonce(rpcUrl: String, sender: String): BigInteger {
        val rawHex = ethCall(rpcUrl, ChainConstants.ENTRYPOINT_V06_ADDRESS, EthCrypto.encodeGetNonce(sender))
        return BigInteger(rawHex.removePrefix("0x").ifBlank { "0" }, 16)
    }

    suspend fun getEntryPointUserOpHash(rpcUrl: String, op: UserOpV06): String? {
        return try {
            val data = EthCrypto.encodeGetUserOpHashV06(op)
            val res = ethCall(rpcUrl, ChainConstants.ENTRYPOINT_V06_ADDRESS, data)
            if (res.startsWith("0x") && res.length >= 66) res.lowercase() else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun verifySmartAccount(
        rpcUrl: String,
        smartAccount: String,
        ownerPrivateKeyHex: String?,
        expectedOwnerAddress: String?
    ): SmartAccountCheckResult {
        if (!ChainConstants.isValidEthAddress(smartAccount)) {
            return SmartAccountCheckResult(false, smartAccount, "", null, "", false, 0.0, false, "Invalid SMART_ACCOUNT_ADDRESS format")
        }
        return try {
            val chainId = getChainId(rpcUrl)
            if (chainId != ChainConstants.CHAIN_ID) {
                return SmartAccountCheckResult(false, smartAccount, "", null, "", false, 0.0, false, "Refused: RPC chainId=$chainId (expected Base mainnet 8453)")
            }
            val code = getCode(rpcUrl, smartAccount)
            val deployed = code.length > 4 && code != "0x"
            if (!deployed) {
                return SmartAccountCheckResult(false, smartAccount, "", null, "", false, 0.0, false, "Smart account not deployed (getCode empty); agent never deploys accounts")
            }
            val ownerHex = ethCall(rpcUrl, smartAccount, ChainConstants.SELECTOR_OWNER)
            val ownerOnchain = if (ownerHex.length >= 66) "0x" + ownerHex.takeLast(40) else ""
            val epHex = ethCall(rpcUrl, smartAccount, ChainConstants.SELECTOR_ENTRY_POINT)
            val entryPointOnchain = if (epHex.length >= 66) "0x" + epHex.takeLast(40) else ""
            val epOk = entryPointOnchain.equals(ChainConstants.ENTRYPOINT_V06_ADDRESS, ignoreCase = true)
            val balance = getUsdcBalance(rpcUrl, smartAccount)

            var keyParseError: String? = null
            val derived = ownerPrivateKeyHex?.takeIf { it.isNotBlank() }?.let {
                try {
                    EthCrypto.deriveEthAddress(it)
                } catch (e: Exception) {
                    keyParseError = e.message ?: "Invalid private key format"
                    null
                }
            }
            val expectedMatches = expectedOwnerAddress.isNullOrBlank() ||
                (derived != null && derived.equals(expectedOwnerAddress.trim(), ignoreCase = true))
            val ownerMatches = derived != null && derived.equals(ownerOnchain, ignoreCase = true)

            val detail = when {
                !epOk -> "EntryPoint mismatch: found $entryPointOnchain (expected v0.6 ${ChainConstants.ENTRYPOINT_V06_ADDRESS})"
                keyParseError != null -> "Invalid AGENT_OWNER_PRIVATE_KEY: $keyParseError"
                derived == null -> "Read-only verified (EntryPoint v0.6). Import AGENT_OWNER_PRIVATE_KEY to unlock sends."
                !ownerMatches -> "Owner mismatch: derived $derived != onchain owner() $ownerOnchain"
                !expectedMatches -> "Derived signer does not match EXPECTED_OWNER_ADDRESS"
                else -> "Verified: deployed SimpleAccount on EntryPoint v0.6, signer matches owner()"
            }

            SmartAccountCheckResult(
                ok = epOk && ownerMatches && expectedMatches,
                senderAddress = smartAccount,
                ownerOnchain = ownerOnchain,
                derivedOwner = derived,
                entryPointOnchain = entryPointOnchain,
                isDeployed = deployed,
                usdcBalance = balance,
                matchesExisting = epOk && (derived == null || ownerMatches),
                detail = detail
            )
        } catch (e: Exception) {
            SmartAccountCheckResult(false, smartAccount, "", null, "", false, 0.0, false, "RPC check failed: ${e.message}")
        }
    }

    /**
     * Runs Appendix A full prepare flow for a 0-USDC transfer to SMART_ACCOUNT_ADDRESS
     * through pm_getPaymasterStubData -> eth_estimateUserOperationGas -> gas floors/ceilings
     * -> pm_getPaymasterData -> pre-send validation, then STOPS WITHOUT SENDING.
     */
    suspend fun runPaymasterDryRunHealthCheck(
        rpcUrl: String,
        paymasterUrl: String,
        smartAccount: String,
        ownerPrivateKeyHex: String?,
        settings: SettingsEntity
    ): PaymasterHealthResult {
        try {
            val innerTransfer = EthCrypto.encodeErc20Transfer(smartAccount, BigInteger.ZERO)
            val callData = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.USDC_ADDRESS), listOf(innerTransfer))
            val batchCheck = EthCrypto.decodeAndVerifyExecuteBatch(callData)
            if (!batchCheck.valid) {
                return failHealth("Pre-send batch check failed: ${batchCheck.error}")
            }

            val nonce = getAgentNonce(rpcUrl, smartAccount)
            val gasPriceHex = rpcCall(rpcUrl, "eth_gasPrice", JSONArray()).optString("result", "0x989680")
            val baseFee = BigInteger(gasPriceHex.removePrefix("0x").ifBlank { "1000000" }, 16)
            val maxPriority = BigInteger.valueOf(1_000_000L) // 0.001 gwei
            val maxFee = baseFee.multiply(BigInteger.valueOf(12L)).divide(BigInteger.TEN).max(maxPriority.add(baseFee))
            val maxFeeGweiDec = BigDecimal(maxFee).divide(BigDecimal.TEN.pow(9), 6, RoundingMode.HALF_UP)
            if (maxFeeGweiDec.toDouble() > settings.maxFeeGwei) {
                return failHealth("maxFeePerGas $maxFeeGweiDec gwei exceeds settings.max_fee_gwei (${settings.maxFeeGwei})")
            }

            val baseOp = UserOpV06(
                sender = smartAccount,
                nonce = nonce,
                initCode = "0x",
                callData = callData,
                callGasLimit = BigInteger.valueOf(settings.callGasFloor),
                verificationGasLimit = BigInteger.valueOf(settings.verificationGasFloor),
                preVerificationGas = BigInteger.valueOf(settings.preVerificationGasFloor),
                maxFeePerGas = maxFee,
                maxPriorityFeePerGas = maxPriority,
                paymasterAndData = "0x",
                signature = ChainConstants.STUB_SIGNATURE_HEX
            )

            // Step 3: pm_getPaymasterStubData
            val stubParams = JSONArray()
                .put(userOpToJson(baseOp))
                .put(ChainConstants.ENTRYPOINT_V06_ADDRESS)
                .put(ChainConstants.CHAIN_ID_HEX)
                .put(JSONObject())
            val stubRes = rpcCall(paymasterUrl, "pm_getPaymasterStubData", stubParams)
            if (stubRes.has("error")) {
                return failHealth("pm_getPaymasterStubData error: ${stubRes.getJSONObject("error").optString("message")}")
            }
            val stubPmData = stubRes.optJSONObject("result")?.optString("paymasterAndData") ?: "0x"
            val stubbedOp = baseOp.copy(paymasterAndData = stubPmData)

            // Step 4: eth_estimateUserOperationGas + Appendix A gas floors/ceilings
            val estRes = rpcCall(
                paymasterUrl,
                "eth_estimateUserOperationGas",
                JSONArray().put(userOpToJson(stubbedOp)).put(ChainConstants.ENTRYPOINT_V06_ADDRESS)
            )
            if (estRes.has("error")) {
                return failHealth("eth_estimateUserOperationGas error: ${estRes.getJSONObject("error").optString("message")}")
            }
            val estObj = estRes.getJSONObject("result")
            val rawCall = parseHexBigInt(estObj.optString("callGasLimit", "0x0"))
            val rawVer = parseHexBigInt(estObj.optString("verificationGasLimit", "0x0"))
            val rawPre = parseHexBigInt(estObj.optString("preVerificationGas", "0x0"))

            val paddedCall = rawCall.multiply(BigInteger.valueOf(15)).divide(BigInteger.TEN)
                .max(BigInteger.valueOf(settings.callGasFloor))
            val paddedVer = rawVer.multiply(BigInteger.valueOf(15)).divide(BigInteger.TEN)
                .max(BigInteger.valueOf(settings.verificationGasFloor))
            val paddedPre = rawPre.multiply(BigInteger.valueOf(2))
                .max(BigInteger.valueOf(settings.preVerificationGasFloor))

            if (paddedCall > BigInteger.valueOf(settings.callGasCeiling) ||
                paddedVer > BigInteger.valueOf(settings.verificationGasCeiling) ||
                paddedPre > BigInteger.valueOf(settings.preVerificationGasCeiling)
            ) {
                return failHealth("Padded gas exceeds hard ceiling (call=$paddedCall ver=$paddedVer pre=$paddedPre)")
            }

            val gasReadyOp = stubbedOp.copy(
                callGasLimit = paddedCall,
                verificationGasLimit = paddedVer,
                preVerificationGas = paddedPre
            )

            // Step 5: pm_getPaymasterData (nothing may be modified after this except signature!)
            val finalPmRes = rpcCall(
                paymasterUrl,
                "pm_getPaymasterData",
                JSONArray()
                    .put(userOpToJson(gasReadyOp))
                    .put(ChainConstants.ENTRYPOINT_V06_ADDRESS)
                    .put(ChainConstants.CHAIN_ID_HEX)
                    .put(JSONObject())
            )
            if (finalPmRes.has("error")) {
                return failHealth("pm_getPaymasterData error: ${finalPmRes.getJSONObject("error").optString("message")}")
            }
            val finalPmData = finalPmRes.optJSONObject("result")?.optString("paymasterAndData") ?: "0x"
            val decoded = EthCrypto.decodePaymasterAndData(finalPmData)
            val signedReadyOp = gasReadyOp.copy(paymasterAndData = finalPmData)
            val localHash = EthCrypto.computeUserOpHashV06(signedReadyOp)
            val onchainHash = getEntryPointUserOpHash(rpcUrl, signedReadyOp)
            val hashMismatch = onchainHash != null && !onchainHash.equals(localHash, ignoreCase = true)

            // Optional local signature test (does NOT send)
            if (!ownerPrivateKeyHex.isNullOrBlank()) {
                val hashBytes = EthCrypto.hexToBytes(localHash)
                val sig = EthCrypto.personalSign(ownerPrivateKeyHex, hashBytes)
                val recovered = EthCrypto.recoverPersonalSigner(hashBytes, sig)
                val expected = EthCrypto.deriveEthAddress(ownerPrivateKeyHex)
                if (!recovered.equals(expected, ignoreCase = true)) {
                    return failHealth("Local signature recovery mismatch")
                }
            }

            val windowOk = decoded?.isWindowValid == true
            val error = when {
                decoded == null -> "Invalid paymasterAndData (< 32 bytes)"
                decoded.byteLength != 194 -> "Unexpected paymasterAndData length: ${decoded.byteLength} (expected 194)"
                !windowOk -> "Paymaster validity window invalid/expired"
                hashMismatch -> "UserOpHash mismatch: local=$localHash vs EntryPoint=$onchainHash"
                else -> null
            }

            return PaymasterHealthResult(
                ok = error == null,
                localUserOpHash = localHash,
                onchainUserOpHash = onchainHash,
                callGasRaw = rawCall.toString(),
                callGasPadded = paddedCall.toString(),
                verificationGasRaw = rawVer.toString(),
                verificationGasPadded = paddedVer.toString(),
                preVerificationGasRaw = rawPre.toString(),
                preVerificationGasPadded = paddedPre.toString(),
                maxFeeGwei = maxFeeGweiDec.toPlainString(),
                decodedPaymaster = decoded,
                error = error
            )
        } catch (e: Exception) {
            return failHealth("Dry-run failed: ${e.message}")
        }
    }

    /**
     * Verifies a settlement tx receipt on Base contains a Base USDC Transfer log
     * to the bound payout address for at least the expected amount.
     */
    suspend fun verifyUsdcSettlementReceipt(
        rpcUrl: String,
        txHash: String,
        payoutAddress: String,
        expectedUsd: Double
    ): SettlementReceiptResult {
        return try {
            val res = rpcCall(rpcUrl, "eth_getTransactionReceipt", JSONArray().put(txHash))
            val receipt = res.optJSONObject("result")
                ?: return SettlementReceiptResult(false, 0.0, "Receipt not found yet")
            if (receipt.optString("status") != "0x1") {
                return SettlementReceiptResult(false, 0.0, "Transaction reverted")
            }
            val logs = receipt.optJSONArray("logs") ?: JSONArray()
            val targetTopic = "0x" + EthCrypto.toHex(EthCrypto.encodeAddress(payoutAddress), prefix = false)
            var matchedAtomic = BigInteger.ZERO
            for (i in 0 until logs.length()) {
                val log = logs.getJSONObject(i)
                val logAddr = log.optString("address").lowercase()
                if (logAddr != ChainConstants.USDC_ADDRESS.lowercase()) continue
                val topics = log.optJSONArray("topics") ?: continue
                if (topics.length() < 3) continue
                if (topics.optString(0).lowercase() != ChainConstants.TOPIC_ERC20_TRANSFER) continue
                if (topics.optString(2).lowercase() != targetTopic.lowercase()) continue
                val valueAtomic = parseHexBigInt(log.optString("data", "0x0"))
                matchedAtomic = matchedAtomic.add(valueAtomic)
            }
            val matchedUsd = BigDecimal(matchedAtomic).divide(BigDecimal.TEN.pow(6), 6, RoundingMode.DOWN).toDouble()
            if (matchedUsd >= expectedUsd * 0.99 && matchedUsd > 0.0) {
                SettlementReceiptResult(true, matchedUsd, "Verified Base USDC Transfer log")
            } else {
                SettlementReceiptResult(false, matchedUsd, "Transfer log amount ($matchedUsd USDC) below expected ($expectedUsd USDC)")
            }
        } catch (e: Exception) {
            SettlementReceiptResult(false, 0.0, "Receipt check error: ${e.message}")
        }
    }

    /**
     * Live sponsored ERC-4337 v0.6 USDC transfer sweep following Appendix A strictly:
     * 1) callData (executeBatch 0x18dfb3c7), dedicated 2D nonce, fees
     * 2) stub signature -> pm_getPaymasterStubData
     * 3) eth_estimateUserOperationGas + gas floors & ceilings
     * 4) pm_getPaymasterData (nothing modified after this except signature!)
     * 5) pre-send checks (194B paymasterAndData, validUntil >= now+15s, blocked targets)
     * 6) EIP-191 sign + local recovery check == owner()
     * 7) eth_sendUserOperation -> poll eth_getUserOperationReceipt
     */
    suspend fun sendSponsoredUsdcSweep(
        rpcUrl: String,
        paymasterUrl: String,
        smartAccount: String,
        ownerPrivateKeyHex: String,
        destination: String,
        amountUsd: Double,
        settings: SettingsEntity
    ): UserOpSendResult {
        try {
            if (!ChainConstants.isValidEthAddress(destination)) {
                return UserOpSendResult(false, error = "Invalid sweep destination")
            }
            if (destination.equals(smartAccount, true)) {
                return UserOpSendResult(false, error = "Destination cannot equal sender SMART_ACCOUNT_ADDRESS")
            }
            val atomic = BigDecimal.valueOf(amountUsd).multiply(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS)).toBigInteger()
            if (atomic <= BigInteger.ZERO) {
                return UserOpSendResult(false, error = "Sweep amount must be > 0")
            }
            val innerTransfer = EthCrypto.encodeErc20Transfer(destination, atomic)
            val callData = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.USDC_ADDRESS), listOf(innerTransfer))
            val batchCheck = EthCrypto.decodeAndVerifyExecuteBatch(callData)
            if (!batchCheck.valid) return UserOpSendResult(false, error = batchCheck.error)

            val nonce = getAgentNonce(rpcUrl, smartAccount)
            val gasPriceHex = rpcCall(rpcUrl, "eth_gasPrice", JSONArray()).optString("result", "0x989680")
            val baseFee = parseHexBigInt(gasPriceHex)
            val maxPriority = BigInteger.valueOf(1_000_000L)
            val maxFee = baseFee.multiply(BigInteger.valueOf(12L)).divide(BigInteger.TEN).max(maxPriority.add(baseFee))
            if (maxPriority <= BigInteger.ZERO || maxFee <= BigInteger.ZERO || maxPriority > maxFee) {
                return UserOpSendResult(false, error = "Invalid EIP-1559 fees (maxFee=$maxFee, maxPriority=$maxPriority)")
            }
            val maxFeeGweiDec = BigDecimal(maxFee).divide(BigDecimal.TEN.pow(9), 6, RoundingMode.HALF_UP)
            if (maxFeeGweiDec.toDouble() > settings.maxFeeGwei) {
                return UserOpSendResult(false, error = "maxFeePerGas $maxFeeGweiDec gwei exceeds cap ${settings.maxFeeGwei}")
            }

            // Appendix A: verify onchain owner() before building live send
            val ownerHex = ethCall(rpcUrl, smartAccount, ChainConstants.SELECTOR_OWNER)
            val ownerOnchain = if (ownerHex.length >= 66) "0x" + ownerHex.takeLast(40) else ""
            if (!ChainConstants.isValidEthAddress(ownerOnchain)) {
                return UserOpSendResult(false, error = "Could not read valid onchain owner() on $smartAccount")
            }

            val baseOp = UserOpV06(
                sender = smartAccount,
                nonce = nonce,
                callData = callData,
                callGasLimit = BigInteger.valueOf(settings.callGasFloor),
                verificationGasLimit = BigInteger.valueOf(settings.verificationGasFloor),
                preVerificationGas = BigInteger.valueOf(settings.preVerificationGasFloor),
                maxFeePerGas = maxFee,
                maxPriorityFeePerGas = maxPriority
            )
            val stubRes = rpcCall(
                paymasterUrl,
                "pm_getPaymasterStubData",
                JSONArray().put(userOpToJson(baseOp)).put(ChainConstants.ENTRYPOINT_V06_ADDRESS).put(ChainConstants.CHAIN_ID_HEX).put(JSONObject())
            )
            if (stubRes.has("error")) {
                val err = stubRes.getJSONObject("error").optString("message")
                return UserOpSendResult(false, error = "pm_getPaymasterStubData: $err", sponsorshipRefused = isPaymasterRefusal(err))
            }
            val stubbedOp = baseOp.copy(paymasterAndData = stubRes.optJSONObject("result")?.optString("paymasterAndData") ?: "0x")

            val estRes = rpcCall(
                paymasterUrl,
                "eth_estimateUserOperationGas",
                JSONArray().put(userOpToJson(stubbedOp)).put(ChainConstants.ENTRYPOINT_V06_ADDRESS)
            )
            if (estRes.has("error")) return UserOpSendResult(false, error = "eth_estimateUserOperationGas: ${estRes.getJSONObject("error").optString("message")}")
            val estObj = estRes.getJSONObject("result")
            val paddedCall = parseHexBigInt(estObj.optString("callGasLimit")).multiply(BigInteger.valueOf(15)).divide(BigInteger.TEN).max(BigInteger.valueOf(settings.callGasFloor))
            val paddedVer = parseHexBigInt(estObj.optString("verificationGasLimit")).multiply(BigInteger.valueOf(15)).divide(BigInteger.TEN).max(BigInteger.valueOf(settings.verificationGasFloor))
            val paddedPre = parseHexBigInt(estObj.optString("preVerificationGas")).multiply(BigInteger.valueOf(2)).max(BigInteger.valueOf(settings.preVerificationGasFloor))
            if (paddedCall > BigInteger.valueOf(settings.callGasCeiling) || paddedVer > BigInteger.valueOf(settings.verificationGasCeiling) || paddedPre > BigInteger.valueOf(settings.preVerificationGasCeiling)) {
                return UserOpSendResult(false, error = "Padded gas exceeds hard ceiling (call=$paddedCall ver=$paddedVer pre=$paddedPre)")
            }

            val gasReadyOp = stubbedOp.copy(callGasLimit = paddedCall, verificationGasLimit = paddedVer, preVerificationGas = paddedPre)
            val finalPmRes = rpcCall(
                paymasterUrl,
                "pm_getPaymasterData",
                JSONArray().put(userOpToJson(gasReadyOp)).put(ChainConstants.ENTRYPOINT_V06_ADDRESS).put(ChainConstants.CHAIN_ID_HEX).put(JSONObject())
            )
            if (finalPmRes.has("error")) {
                val err = finalPmRes.getJSONObject("error").optString("message")
                return UserOpSendResult(false, error = "pm_getPaymasterData: $err", sponsorshipRefused = isPaymasterRefusal(err))
            }
            val finalPmData = finalPmRes.optJSONObject("result")?.optString("paymasterAndData") ?: "0x"
            val decoded = EthCrypto.decodePaymasterAndData(finalPmData)
                ?: return UserOpSendResult(false, error = "Invalid paymasterAndData")
            if (decoded.byteLength != 194 || !decoded.isWindowValid) {
                return UserOpSendResult(false, error = "paymasterAndData pre-send check failed (len=${decoded.byteLength}, windowValid=${decoded.isWindowValid})")
            }

            val readyOp = gasReadyOp.copy(paymasterAndData = finalPmData)
            val userOpHashHex = EthCrypto.computeUserOpHashV06(readyOp)
            val onchainHash = getEntryPointUserOpHash(rpcUrl, readyOp)
                ?: return UserOpSendResult(false, userOpHash = userOpHashHex, error = "Refused: EntryPoint getUserOpHash eth_call failed (cannot verify hash before send)")
            if (!onchainHash.equals(userOpHashHex, ignoreCase = true)) {
                return UserOpSendResult(false, userOpHash = userOpHashHex, error = "Refused: EntryPoint getUserOpHash mismatch ($onchainHash != $userOpHashHex)")
            }
            val hashBytes = EthCrypto.hexToBytes(userOpHashHex)
            val signature = EthCrypto.personalSign(ownerPrivateKeyHex, hashBytes)
            val sigBytes = EthCrypto.hexToBytes(signature)
            if (sigBytes.size != 65) {
                return UserOpSendResult(false, error = "Invalid signature length: ${sigBytes.size} (expected 65)")
            }
            val recovered = EthCrypto.recoverPersonalSigner(hashBytes, signature)
            val expectedSigner = EthCrypto.deriveEthAddress(ownerPrivateKeyHex)
            if (!recovered.equals(expectedSigner, ignoreCase = true) || !recovered.equals(ownerOnchain, ignoreCase = true)) {
                return UserOpSendResult(false, error = "Signer recovery mismatch before send (recovered=$recovered owner=$ownerOnchain)")
            }

            val signedOp = readyOp.copy(signature = signature)
            val sendRes = rpcCall(
                paymasterUrl,
                "eth_sendUserOperation",
                JSONArray().put(userOpToJson(signedOp)).put(ChainConstants.ENTRYPOINT_V06_ADDRESS)
            )
            if (sendRes.has("error")) {
                val errObj = sendRes.getJSONObject("error")
                val errCode = errObj.optInt("code", 0)
                val errMsg = errObj.optString("message", "eth_sendUserOperation error")
                return UserOpSendResult(
                    ok = false,
                    userOpHash = userOpHashHex,
                    error = "[$errCode] $errMsg",
                    sponsorshipRefused = isPaymasterRefusal(errMsg, errCode)
                )
            }
            val opHash = sendRes.optString("result", userOpHashHex)

            // Bounded poll for receipt (up to 6 x 2s = 12s)
            var txHash: String? = null
            var gasUsed = 0L
            for (attempt in 0 until 6) {
                kotlinx.coroutines.delay(2_000L)
                val recRes = rpcCall(paymasterUrl, "eth_getUserOperationReceipt", JSONArray().put(opHash))
                val recObj = recRes.optJSONObject("result")
                if (recObj != null) {
                    txHash = recObj.optJSONObject("receipt")?.optString("transactionHash")
                    gasUsed = parseHexBigInt(recObj.optString("actualGasUsed", "0x0")).toLong()
                    break
                }
            }
            // Rough USD estimate (actual gasCost / ETH @ ~$3000 conservative placeholder for tracking; reconciled against CDP invoice)
            val sponsoredGasUsd = (gasUsed.toDouble() * maxFee.toDouble() / 1e18) * 3000.0
            return UserOpSendResult(
                ok = true,
                userOpHash = opHash,
                txHash = txHash,
                gasUsed = gasUsed,
                sponsoredGasUsd = sponsoredGasUsd,
                sponsoredCostUsd = sponsoredGasUsd * 1.07
            )
        } catch (e: Exception) {
            return UserOpSendResult(false, error = e.message)
        }
    }

    private fun userOpToJson(op: UserOpV06): JSONObject = JSONObject().apply {
        put("sender", op.sender)
        put("nonce", "0x" + op.nonce.toString(16))
        put("initCode", op.initCode)
        put("callData", op.callData)
        put("callGasLimit", "0x" + op.callGasLimit.toString(16))
        put("verificationGasLimit", "0x" + op.verificationGasLimit.toString(16))
        put("preVerificationGas", "0x" + op.preVerificationGas.toString(16))
        put("maxFeePerGas", "0x" + op.maxFeePerGas.toString(16))
        put("maxPriorityFeePerGas", "0x" + op.maxPriorityFeePerGas.toString(16))
        put("paymasterAndData", op.paymasterAndData)
        put("signature", op.signature)
    }

    private fun parseHexBigInt(hex: String): BigInteger {
        val clean = hex.trim().removePrefix("0x").ifBlank { "0" }
        return BigInteger(clean, 16)
    }

    private fun isPaymasterRefusal(message: String, code: Int = 0): Boolean {
        val m = message.lowercase()
        return code == -32001 ||
            "denied" in m ||
            "sponsor" in m ||
            "not in allowed contracts" in m ||
            "not in allowed methods" in m ||
            "spend limit" in m ||
            "aa32" in m ||
            "aa34" in m ||
            "paymaster" in m
    }

    private fun failHealth(msg: String) = PaymasterHealthResult(
        ok = false,
        localUserOpHash = "",
        onchainUserOpHash = null,
        callGasRaw = "0",
        callGasPadded = "0",
        verificationGasRaw = "0",
        verificationGasPadded = "0",
        preVerificationGasRaw = "0",
        preVerificationGasPadded = "0",
        maxFeeGwei = "0",
        decodedPaymaster = null,
        error = msg
    )
}
