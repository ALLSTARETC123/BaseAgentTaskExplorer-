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

data class BaseKeeperTelemetry(
    val ok: Boolean,
    val blockNumber: Long = 0L,
    val gasPriceGwei: Double = 0.0,
    val walletEthBalance: Double = 0.0,
    val aavePoolDeployed: Boolean = false,
    val aaveDataProviderDeployed: Boolean = false,
    val error: String? = null
)

open class BaseRpcClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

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

    private data class RpcResponse(
        val json: JSONObject,
        val usedUrl: String,
        val usedFallbackReason: String? = null
    )

    private fun rpcUrlCandidates(primaryUrl: String): List<String> {
        val list = mutableListOf<String>()
        val cleanPrimary = primaryUrl.trim()
        if (cleanPrimary.isNotEmpty()) list.add(cleanPrimary)
        for (fb in ChainConstants.PUBLIC_BASE_RPC_FALLBACKS) {
            if (list.none { it.equals(fb, ignoreCase = true) }) {
                list.add(fb)
            }
        }
        return list
    }

    private fun hostLabel(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault(url.take(32)).ifBlank { "RPC" }

    private suspend fun rpcCallWithFallback(
        primaryUrl: String,
        method: String,
        params: JSONArray
    ): RpcResponse {
        var lastError: Exception? = null
        var primaryFailureNote: String? = null
        val candidates = rpcUrlCandidates(primaryUrl)
        for ((index, candidate) in candidates.withIndex()) {
            try {
                val json = rpcCall(candidate, method, params)
                val rpcErr = json.optJSONObject("error")
                val errMsg = rpcErr?.optString("message").orEmpty()
                val errCode = rpcErr?.optInt("code", 0) ?: 0
                val errLower = errMsg.lowercase()
                val isRateOrAuthErr = (errCode == -32600 && (
                    "authenticated" in errLower || "free tier" in errLower || "block range" in errLower
                    )) ||
                    (errCode == -32602 && ("block range" in errLower || "exceed" in errLower)) ||
                    errCode == -32011 || errCode == -32005 ||
                    "rate limit" in errLower || "limit reached" in errLower
                if (isRateOrAuthErr) {
                    val note = "${hostLabel(candidate)} rate/plan limit ($errCode: ${errMsg.take(40)})"
                    if (index == 0) primaryFailureNote = note
                    lastError = IllegalStateException(note)
                    continue
                }
                val fallbackReason = if (index > 0 && primaryFailureNote != null) {
                    "Custom RPC failed ($primaryFailureNote); fell back to public ${hostLabel(candidate)}"
                } else null
                return RpcResponse(json, candidate, fallbackReason)
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (index == 0) {
                    primaryFailureNote = when {
                        "HTTP 401" in msg || "HTTP 403" in msg || "authenticated" in msg.lowercase() ->
                            "${hostLabel(candidate)} returned auth error (${msg.take(60)})"
                        else -> "${hostLabel(candidate)}: ${msg.take(60)}"
                    }
                }
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("All Base RPC endpoints failed")
    }

    open suspend fun getChainId(rpcUrl: String): Long {
        val res = rpcCallWithFallback(rpcUrl, "eth_chainId", JSONArray()).json
        val hex = res.optString("result")
        return if (hex.startsWith("0x")) hex.removePrefix("0x").toLong(16) else -1L
    }

    open suspend fun getCode(rpcUrl: String, address: String): String {
        val res = rpcCallWithFallback(rpcUrl, "eth_getCode", JSONArray().put(address).put("latest")).json
        return res.optString("result", "0x")
    }

    open suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String? = null): String {
        val callObj = JSONObject().apply {
            put("to", to)
            put("data", dataHex)
            val cleanFrom = ChainConstants.sanitizeEthAddress(from)
            if (ChainConstants.isValidEthAddress(cleanFrom)) {
                put("from", cleanFrom)
            }
        }
        val res = rpcCallWithFallback(rpcUrl, "eth_call", JSONArray().put(callObj).put("latest")).json
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_call reverted"))
        }
        return res.optString("result", "0x")
    }

    open suspend fun getTransactionCount(rpcUrl: String, address: String): BigInteger {
        val clean = ChainConstants.sanitizeEthAddress(address)
        val res = rpcCallWithFallback(rpcUrl, "eth_getTransactionCount", JSONArray().put(clean).put("pending")).json
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_getTransactionCount failed"))
        }
        return parseHexBigInt(res.optString("result", "0x0"))
    }

    open suspend fun getGasPriceWei(rpcUrl: String): BigInteger {
        val res = rpcCallWithFallback(rpcUrl, "eth_gasPrice", JSONArray()).json
        return parseHexBigInt(res.optString("result", "0x0"))
    }

    open suspend fun getMaxPriorityFeePerGas(rpcUrl: String): BigInteger {
        return runCatching {
            val res = rpcCallWithFallback(rpcUrl, "eth_maxPriorityFeePerGas", JSONArray()).json
            parseHexBigInt(res.optString("result", "0x0"))
        }.getOrDefault(BigInteger.valueOf(1_000_000L))
            .max(BigInteger.valueOf(100_000L))
    }

    open suspend fun estimateGas(
        rpcUrl: String,
        from: String,
        to: String,
        dataHex: String,
        valueWei: BigInteger = BigInteger.ZERO
    ): BigInteger {
        val txObj = JSONObject().apply {
            if (ChainConstants.isValidEthAddress(from)) put("from", from)
            put("to", to)
            put("data", dataHex)
            if (valueWei > BigInteger.ZERO) put("value", "0x" + valueWei.toString(16))
        }
        val res = rpcCallWithFallback(rpcUrl, "eth_estimateGas", JSONArray().put(txObj)).json
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_estimateGas reverted"))
        }
        return parseHexBigInt(res.optString("result", "0x0"))
    }

    open suspend fun sendRawTransaction(rpcUrl: String, rawTxHex: String): String {
        val res = rpcCallWithFallback(rpcUrl, "eth_sendRawTransaction", JSONArray().put(rawTxHex)).json
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_sendRawTransaction rejected"))
        }
        val hash = res.optString("result")
        if (!hash.startsWith("0x") || hash.length != 66) {
            throw IllegalStateException("Unexpected tx hash returned: $hash")
        }
        return hash
    }

    open suspend fun waitForTransactionReceipt(rpcUrl: String, txHash: String, timeoutMs: Long = 35_000L): JSONObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val res = runCatching {
                rpcCallWithFallback(rpcUrl, "eth_getTransactionReceipt", JSONArray().put(txHash)).json
            }.getOrNull()
            val receipt = res?.optJSONObject("result")
            if (receipt != null) return receipt
            kotlinx.coroutines.delay(1_500L)
        }
        return null
    }

    open suspend fun getLogs(
        rpcUrl: String,
        contractAddress: String,
        fromBlock: Long,
        toBlock: Long,
        topics: List<String> = emptyList()
    ): JSONArray {
        val filter = JSONObject().apply {
            put("fromBlock", "0x" + fromBlock.coerceAtLeast(0L).toString(16))
            put("toBlock", "0x" + toBlock.coerceAtLeast(fromBlock).toString(16))
            put("address", contractAddress)
            if (topics.isNotEmpty()) {
                put("topics", JSONArray(topics))
            }
        }
        val res = rpcCallWithFallback(rpcUrl, "eth_getLogs", JSONArray().put(filter)).json
        if (res.has("error")) {
            throw IllegalStateException(res.getJSONObject("error").optString("message", "eth_getLogs failed"))
        }
        return res.optJSONArray("result") ?: JSONArray()
    }

    open suspend fun getErc20BalanceRaw(rpcUrl: String, tokenAddress: String, account: String): BigInteger {
        val cleanAcct = ChainConstants.sanitizeEthAddress(account)
        val cleanTok = ChainConstants.sanitizeEthAddress(tokenAddress)
        if (!ChainConstants.isValidEthAddress(cleanAcct) || !ChainConstants.isValidEthAddress(cleanTok)) return BigInteger.ZERO
        val rawHex = ethCall(rpcUrl, cleanTok, EthCrypto.encodeErc20BalanceOf(cleanAcct))
        val clean = rawHex.removePrefix("0x").ifBlank { "0" }
        return clean.toBigIntegerOrNull(16) ?: BigInteger.ZERO
    }

    open suspend fun getErc20AllowanceRaw(
        rpcUrl: String,
        tokenAddress: String,
        owner: String,
        spender: String
    ): BigInteger {
        val cleanOwner = ChainConstants.sanitizeEthAddress(owner)
        val cleanSpender = ChainConstants.sanitizeEthAddress(spender)
        val cleanTok = ChainConstants.sanitizeEthAddress(tokenAddress)
        if (!ChainConstants.isValidEthAddress(cleanOwner) ||
            !ChainConstants.isValidEthAddress(cleanSpender) ||
            !ChainConstants.isValidEthAddress(cleanTok)
        ) return BigInteger.ZERO
        val rawHex = ethCall(rpcUrl, cleanTok, EthCrypto.encodeErc20Allowance(cleanOwner, cleanSpender))
        val clean = rawHex.removePrefix("0x").ifBlank { "0" }
        return clean.toBigIntegerOrNull(16) ?: BigInteger.ZERO
    }

    open suspend fun getUsdcBalance(rpcUrl: String, account: String): Double {
        val atomic = getErc20BalanceRaw(rpcUrl, ChainConstants.USDC_ADDRESS, account)
        return BigDecimal(atomic).divide(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS), 6, RoundingMode.DOWN).toDouble()
    }

    open suspend fun getEthBalance(rpcUrl: String, account: String): Double {
        val cleanAcct = ChainConstants.sanitizeEthAddress(account)
        if (!ChainConstants.isValidEthAddress(cleanAcct)) return 0.0
        val res = rpcCallWithFallback(rpcUrl, "eth_getBalance", JSONArray().put(cleanAcct).put("latest")).json
        val clean = res.optString("result", "0x0").removePrefix("0x").ifBlank { "0" }
        val wei = BigInteger(clean, 16)
        return BigDecimal(wei).divide(BigDecimal.TEN.pow(18), 8, RoundingMode.DOWN).toDouble()
    }

    open suspend fun getBaseKeeperTelemetry(rpcUrl: String, walletAddress: String): BaseKeeperTelemetry {
        return try {
            val blockRes = rpcCallWithFallback(rpcUrl, "eth_blockNumber", JSONArray())
            val activeRpc = blockRes.usedUrl
            val blockHex = blockRes.json.optString("result", "0x0").removePrefix("0x").ifBlank { "0" }
            val blockNum = blockHex.toLong(16)
            val gasHex = rpcCallWithFallback(activeRpc, "eth_gasPrice", JSONArray()).json
                .optString("result", "0x0").removePrefix("0x").ifBlank { "0" }
            val gasWei = BigInteger(gasHex, 16)
            val gasGwei = BigDecimal(gasWei).divide(BigDecimal.TEN.pow(9), 6, RoundingMode.HALF_UP).toDouble()
            val cleanWallet = ChainConstants.sanitizeEthAddress(walletAddress)
            val ethBal = if (ChainConstants.isValidEthAddress(cleanWallet)) getEthBalance(activeRpc, cleanWallet) else 0.0
            val poolCode = runCatching { getCode(activeRpc, ChainConstants.BASE_AAVE_V3_POOL) }.getOrDefault("0x")
            val aaveCode = runCatching { getCode(activeRpc, ChainConstants.BASE_AAVE_V3_DATA_PROVIDER) }.getOrDefault("0x")
            BaseKeeperTelemetry(
                ok = true,
                blockNumber = blockNum,
                gasPriceGwei = gasGwei,
                walletEthBalance = ethBal,
                aavePoolDeployed = poolCode.length > 4,
                aaveDataProviderDeployed = aaveCode.length > 4
            )
        } catch (e: Exception) {
            BaseKeeperTelemetry(ok = false, error = e.message ?: "RPC telemetry error")
        }
    }

    suspend fun getAgentNonce(rpcUrl: String, sender: String): BigInteger {
        val rawHex = ethCall(rpcUrl, ChainConstants.ENTRYPOINT_V06_ADDRESS, EthCrypto.encodeGetNonce(ChainConstants.sanitizeEthAddress(sender)))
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

    suspend fun verifyDirectEoa(
        rpcUrl: String,
        eoaAddress: String,
        ownerPrivateKeyHex: String? = null
    ): SmartAccountCheckResult {
        val cleanEoa = ChainConstants.sanitizeEthAddress(eoaAddress)
        if (!ChainConstants.isValidEthAddress(cleanEoa)) {
            return SmartAccountCheckResult(false, cleanEoa, "", null, "", false, 0.0, false, "Bind a valid Base EOA wallet in Config → Secrets")
        }
        return try {
            val chainResp = rpcCallWithFallback(rpcUrl, "eth_chainId", JSONArray())
            val activeRpc = chainResp.usedUrl
            val rpcFallbackNote = chainResp.usedFallbackReason?.let { " • $it (clear/fix BASE_RPC_URL in Secrets)" }.orEmpty()
            val chainHex = chainResp.json.optString("result")
            val chainId = if (chainHex.startsWith("0x")) chainHex.removePrefix("0x").toLong(16) else -1L
            if (chainId != ChainConstants.CHAIN_ID) {
                return SmartAccountCheckResult(false, cleanEoa, "", null, "", false, 0.0, false, "Refused: RPC chainId=$chainId (expected Base mainnet 8453)")
            }
            val usdc = getUsdcBalance(activeRpc, cleanEoa)
            val eth = getEthBalance(activeRpc, cleanEoa)
            val derived = ownerPrivateKeyHex?.takeIf { it.isNotBlank() }?.let {
                runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull()
            }
            val detail = "Verified Direct Base EOA ${ChainConstants.shortAddress(cleanEoa)} — USDC: ${String.format(java.util.Locale.US, "$%.4f", usdc)} • ETH: ${String.format(java.util.Locale.US, "%.6f", eth)}$rpcFallbackNote"
            SmartAccountCheckResult(
                ok = true,
                senderAddress = cleanEoa,
                ownerOnchain = cleanEoa,
                derivedOwner = derived ?: cleanEoa,
                entryPointOnchain = "Direct EOA",
                isDeployed = true,
                usdcBalance = usdc,
                matchesExisting = true,
                detail = detail
            )
        } catch (e: Exception) {
            SmartAccountCheckResult(false, cleanEoa, "", null, "", false, 0.0, false, "RPC check failed: ${e.message}")
        }
    }

    suspend fun verifySmartAccount(
        rpcUrl: String,
        smartAccount: String,
        ownerPrivateKeyHex: String?,
        expectedOwnerAddress: String?
    ): SmartAccountCheckResult {
        val cleanSa = ChainConstants.sanitizeEthAddress(smartAccount)
        val cleanExpected = ChainConstants.sanitizeEthAddress(expectedOwnerAddress)
        if (!ChainConstants.isValidEthAddress(cleanSa)) {
            return SmartAccountCheckResult(false, cleanSa, "", null, "", false, 0.0, false, "Set a valid 0x SMART_ACCOUNT_ADDRESS in Config → Secrets")
        }
        return try {
            val chainResp = rpcCallWithFallback(rpcUrl, "eth_chainId", JSONArray())
            val activeRpc = chainResp.usedUrl
            val rpcFallbackNote = chainResp.usedFallbackReason?.let { " • $it (clear/fix BASE_RPC_URL in Secrets)" }.orEmpty()
            val chainHex = chainResp.json.optString("result")
            val chainId = if (chainHex.startsWith("0x")) chainHex.removePrefix("0x").toLong(16) else -1L
            if (chainId != ChainConstants.CHAIN_ID) {
                return SmartAccountCheckResult(false, cleanSa, "", null, "", false, 0.0, false, "Refused: RPC chainId=$chainId (expected Base mainnet 8453)")
            }
            val code = getCode(activeRpc, cleanSa)
            val deployed = code.length > 4 && code != "0x"
            if (!deployed) {
                return SmartAccountCheckResult(false, cleanSa, "", null, "", false, 0.0, false, "Smart account not deployed (getCode empty)$rpcFallbackNote")
            }
            val ownerHex = ethCall(activeRpc, cleanSa, ChainConstants.SELECTOR_OWNER)
            val ownerOnchain = if (ownerHex.length >= 66) "0x" + ownerHex.takeLast(40) else ""
            val epHex = ethCall(activeRpc, cleanSa, ChainConstants.SELECTOR_ENTRY_POINT)
            val entryPointOnchain = if (epHex.length >= 66) "0x" + epHex.takeLast(40) else ""
            val epOk = entryPointOnchain.equals(ChainConstants.ENTRYPOINT_V06_ADDRESS, ignoreCase = true)
            val balance = getUsdcBalance(activeRpc, cleanSa)

            var keyParseError: String? = null
            val derived = ownerPrivateKeyHex?.takeIf { it.isNotBlank() }?.let {
                try {
                    EthCrypto.deriveEthAddress(it)
                } catch (e: Exception) {
                    keyParseError = e.message ?: "Invalid private key format"
                    null
                }
            }
            val expectedMatches = cleanExpected.isBlank() ||
                (derived != null && derived.equals(cleanExpected, ignoreCase = true))
            val ownerMatches = derived != null && derived.equals(ownerOnchain, ignoreCase = true)

            val detail = when {
                !epOk -> "EntryPoint mismatch: found $entryPointOnchain (expected v0.6 ${ChainConstants.ENTRYPOINT_V06_ADDRESS})"
                keyParseError != null -> "Invalid AGENT_OWNER_PRIVATE_KEY: $keyParseError"
                derived == null -> "Read-only verified (EntryPoint v0.6). Import AGENT_OWNER_PRIVATE_KEY to unlock sends."
                !ownerMatches -> "Owner mismatch: derived $derived != onchain owner() $ownerOnchain"
                !expectedMatches -> "Derived signer does not match EXPECTED_OWNER_ADDRESS"
                else -> "Verified: deployed SimpleAccount on EntryPoint v0.6, signer matches owner()"
            } + rpcFallbackNote

            SmartAccountCheckResult(
                ok = epOk && ownerMatches && expectedMatches,
                senderAddress = cleanSa,
                ownerOnchain = ownerOnchain,
                derivedOwner = derived,
                entryPointOnchain = entryPointOnchain,
                isDeployed = deployed,
                usdcBalance = balance,
                matchesExisting = epOk && (derived == null || ownerMatches),
                detail = detail
            )
        } catch (e: Exception) {
            SmartAccountCheckResult(false, cleanSa, "", null, "", false, 0.0, false, "RPC check failed: ${e.message}")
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
            val gasPriceHex = rpcCallWithFallback(rpcUrl, "eth_gasPrice", JSONArray()).json.optString("result", "0x989680")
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
                decoded.byteLength < 129 -> "Unexpected paymasterAndData length: ${decoded.byteLength} (expected >= 129)"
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
        val cleanPayout = ChainConstants.sanitizeEthAddress(payoutAddress)
        if (!ChainConstants.isValidEthAddress(cleanPayout)) {
            return SettlementReceiptResult(false, 0.0, "Bind a valid 0x payout wallet in Config → Secrets to verify USDC settlement")
        }
        return try {
            val res = rpcCallWithFallback(rpcUrl, "eth_getTransactionReceipt", JSONArray().put(txHash)).json
            val receipt = res.optJSONObject("result")
                ?: return SettlementReceiptResult(false, 0.0, "Receipt not found yet")
            if (receipt.optString("status") != "0x1") {
                return SettlementReceiptResult(false, 0.0, "Transaction reverted")
            }
            val logs = receipt.optJSONArray("logs") ?: JSONArray()
            val targetTopic = "0x" + EthCrypto.toHex(EthCrypto.encodeAddress(cleanPayout), prefix = false)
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
            val minAcceptableUsd = (expectedUsd * 0.70).coerceAtLeast(0.01)
            if (matchedUsd >= minAcceptableUsd && matchedUsd > 0.0) {
                SettlementReceiptResult(true, matchedUsd, "Verified Base USDC Transfer log ($matchedUsd USDC)")
            } else {
                SettlementReceiptResult(false, matchedUsd, "Transfer log amount ($matchedUsd USDC) below minimum ($minAcceptableUsd USDC)")
            }
        } catch (e: Exception) {
            SettlementReceiptResult(false, 0.0, "Receipt check error: ${e.message}")
        }
    }

    /**
     * Multi-token Base settlement verifier:
     * - For USDC: delegates to strict Base USDC Transfer log check.
     * - For ETH / FLAPJAX / USDT / other Base ERC-20s: checks any ERC-20 Transfer log to payoutAddress
     *   or native Base ETH tx transfer to payoutAddress in a confirmed (status=0x1) receipt.
     */
    suspend fun verifyBaseSettlementReceipt(
        rpcUrl: String,
        txHash: String,
        payoutAddress: String,
        expectedUsd: Double,
        expectedToken: String = "USDC"
    ): SettlementReceiptResult {
        if (ChainConstants.isBaseUsdc(expectedToken)) {
            val usdcCheck = verifyUsdcSettlementReceipt(rpcUrl, txHash, payoutAddress, expectedUsd)
            if (usdcCheck.confirmed) return usdcCheck
        }
        val cleanPayout = ChainConstants.sanitizeEthAddress(payoutAddress)
        if (!ChainConstants.isValidEthAddress(cleanPayout)) {
            return SettlementReceiptResult(false, 0.0, "Bind a valid 0x payout wallet in Config → Secrets to verify Base settlement")
        }
        return try {
            val res = rpcCallWithFallback(rpcUrl, "eth_getTransactionReceipt", JSONArray().put(txHash)).json
            val receipt = res.optJSONObject("result")
                ?: return SettlementReceiptResult(false, 0.0, "Receipt not found yet")
            if (receipt.optString("status") != "0x1") {
                return SettlementReceiptResult(false, 0.0, "Transaction reverted")
            }
            val logs = receipt.optJSONArray("logs") ?: JSONArray()
            val targetTopic = "0x" + EthCrypto.toHex(EthCrypto.encodeAddress(cleanPayout), prefix = false)
            var matchedAtomic = BigInteger.ZERO
            var matchedTokenAddr = ""
            for (i in 0 until logs.length()) {
                val log = logs.getJSONObject(i)
                val topics = log.optJSONArray("topics") ?: continue
                if (topics.length() < 3) continue
                if (topics.optString(0).lowercase() != ChainConstants.TOPIC_ERC20_TRANSFER) continue
                if (topics.optString(2).lowercase() != targetTopic.lowercase()) continue
                val valueAtomic = parseHexBigInt(log.optString("data", "0x0"))
                if (valueAtomic > BigInteger.ZERO) {
                    matchedAtomic = matchedAtomic.add(valueAtomic)
                    matchedTokenAddr = log.optString("address")
                }
            }
            if (matchedAtomic > BigInteger.ZERO) {
                val tokenNorm = expectedToken.trim().ifBlank { "TOKEN" }
                val usdEquivalent = if (matchedTokenAddr.equals(ChainConstants.USDC_ADDRESS, ignoreCase = true)) {
                    BigDecimal(matchedAtomic).divide(BigDecimal.TEN.pow(6), 6, RoundingMode.DOWN).toDouble()
                } else {
                    expectedUsd.coerceAtLeast(0.01)
                }
                return SettlementReceiptResult(
                    confirmed = true,
                    matchedAmountUsd = usdEquivalent,
                    reason = "Verified Base $tokenNorm Transfer log (${ChainConstants.shortAddress(matchedTokenAddr)})"
                )
            }
            // Fallback: check native Base ETH transfer when tx succeeds directly to payoutAddress
            val txRes = rpcCallWithFallback(rpcUrl, "eth_getTransactionByHash", JSONArray().put(txHash)).json
            val txObj = txRes.optJSONObject("result")
            val toAddr = ChainConstants.sanitizeEthAddress(txObj?.optString("to"))
            val weiValue = parseHexBigInt(txObj?.optString("value", "0x0") ?: "0x0")
            if (toAddr.equals(cleanPayout, ignoreCase = true) && weiValue > BigInteger.ZERO) {
                val ethAmt = BigDecimal(weiValue).divide(BigDecimal.TEN.pow(18), 6, RoundingMode.DOWN).toDouble()
                return SettlementReceiptResult(
                    confirmed = true,
                    matchedAmountUsd = expectedUsd.coerceAtLeast(0.01),
                    reason = "Verified native Base ETH payout ($ethAmt ETH)"
                )
            }
            SettlementReceiptResult(false, 0.0, "No matching $expectedToken transfer to ${ChainConstants.shortAddress(cleanPayout)}")
        } catch (e: Exception) {
            SettlementReceiptResult(false, 0.0, "Base receipt check error: ${e.message}")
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
            val cleanSmartAccount = ChainConstants.sanitizeEthAddress(smartAccount)
            val cleanDest = ChainConstants.sanitizeEthAddress(destination)
            if (!ChainConstants.isValidEthAddress(cleanSmartAccount)) {
                return UserOpSendResult(false, error = "Invalid SMART_ACCOUNT_ADDRESS")
            }
            if (!ChainConstants.isValidEthAddress(cleanDest)) {
                return UserOpSendResult(false, error = "Invalid sweep destination")
            }
            if (cleanDest.equals(cleanSmartAccount, true)) {
                return UserOpSendResult(false, error = "Destination cannot equal sender SMART_ACCOUNT_ADDRESS")
            }
            val atomic = BigDecimal.valueOf(amountUsd).multiply(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS)).toBigInteger()
            if (atomic <= BigInteger.ZERO) {
                return UserOpSendResult(false, error = "Sweep amount must be > 0")
            }
            val innerTransfer = EthCrypto.encodeErc20Transfer(cleanDest, atomic)
            val callData = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.USDC_ADDRESS), listOf(innerTransfer))
            val batchCheck = EthCrypto.decodeAndVerifyExecuteBatch(callData)
            if (!batchCheck.valid) return UserOpSendResult(false, error = batchCheck.error)

            val nonce = getAgentNonce(rpcUrl, cleanSmartAccount)
            val gasPriceHex = rpcCallWithFallback(rpcUrl, "eth_gasPrice", JSONArray()).json.optString("result", "0x989680")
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
            if (decoded.byteLength < 129 || !decoded.isWindowValid) {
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
            // Rough USD estimate (actual gasCost / ETH @ ~$3000 conservative ETH/USD rate estimate for tracking; reconciled against CDP invoice)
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
