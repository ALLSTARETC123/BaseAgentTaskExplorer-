package com.example.domain

import com.example.core.ChainConstants
import com.example.crypto.EthCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class OracleType(val label: String, val isPullOracle: Boolean) {
    CHAINLINK_PUSH("Chainlink (On-Chain Push)", false),
    PYTH_HERMES("Pyth Hermes (Pull)", true),
    CHRONICLE_SCRIBE("Chronicle Scribe (Pull)", true),
    CHAINLINK_DATA_STREAMS("Chainlink Data Streams (Pull)", true),
    UNISWAP_TWAP("Uniswap TWAP (On-Chain)", false)
}

data class OracleUpdatePayload(
    val oracleType: OracleType,
    val feedIdHex: String,
    val priceServiceUrl: String,
    val targetOracleAddress: String,
    val updateCalldataHex: String,
    val feeWei: BigInteger = BigInteger.ZERO,
    val publishTimeSec: Long = 0L,
    val priceUsd: Double = 0.0,
    val status: String = "ready"
)

/**
 * Multi-Protocol Pull-Oracle Coordinator.
 * Fetches and bundles signed price update payloads from Pyth Hermes, Chronicle Scribe,
 * and Chainlink Data Streams so pull-oracle lending markets (Morpho Blue, Euler V2, Silo V2)
 * can be atomically updated and liquidated in the exact same transaction.
 */
class OracleUpdateCoordinator(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        const val PYTH_BASE_CONTRACT = "0x8250f4aF4B972684F7b336503E2D6dFeDeB1487a"
        const val CHRONICLE_BASE_SELF_KISSER = "0x0D279e6Da432167d4E95f7D70A8875560b7d3f82"
        const val CHAINLINK_DATA_STREAMS_VERIFIER_BASE = "0x78Ec95c026D74e929bF390885141d5E19A6b29f7"

        // Function selectors
        // Pyth updatePriceFeeds(bytes[] updateData)
        const val SELECTOR_PYTH_UPDATE_PRICE_FEEDS = "0x24865149"
        // Pyth updatePriceFeedsIfNecessary(bytes[] updateData, bytes32[] priceIds, uint64[] publishTimes)
        const val SELECTOR_PYTH_UPDATE_IF_NECESSARY = "0x22c2a07c"
        // Chronicle Scribe poke(bytes data)
        const val SELECTOR_CHRONICLE_POKE = "0x1a877965"
        // Chainlink Data Streams verify(bytes payload, bytes parameterPayload)
        const val SELECTOR_CHAINLINK_VERIFY = "0x8e06385b"

        // Well-known Pyth Hermes feed IDs on Base mainnet (32-byte hex)
        val PYTH_FEED_IDS = mapOf(
            "ETH/USD" to "ff61491a931112ddf1bd8147cd1b641375f79f5825126d665480874634fd0ace",
            "USDC/USD" to "eaa020c61cc479712813461ce153894a96a6c00b21ed0cfc2798d1f9a9e9c94a",
            "cbETH/USD" to "be605f6e80b2611e9f1687f877ca673ad969b820a44cb3cfb169550b73c683ee",
            "wstETH/USD" to "6df6459345e69bf00be874454d603a1168f192b0c3f58a361c4724a2cb588d92",
            "cbBTC/USD" to "c2d9e847c1b5042857416e90a574ec6dd1420d588523b1a8d05dd3eeb1164966",
            "USDe/USD" to "6ec879b1e959ce10471dd9029e618991b16c879815049539d91f24ddb59a67a8"
        )
    }

    /**
     * Identifies the oracle architecture used by an on-chain oracle address.
     */
    fun detectOracleType(oracleAddress: String, oracleDescription: String = ""): OracleType {
        val lower = oracleAddress.lowercase(Locale.US)
        val descLower = oracleDescription.lowercase(Locale.US)
        return when {
            "pyth" in descLower || lower == PYTH_BASE_CONTRACT.lowercase(Locale.US) ->
                OracleType.PYTH_HERMES
            "chronicle" in descLower || "scribe" in descLower ->
                OracleType.CHRONICLE_SCRIBE
            "stream" in descLower || "verifier" in descLower ->
                OracleType.CHAINLINK_DATA_STREAMS
            "twap" in descLower || "uniswap" in descLower ->
                OracleType.UNISWAP_TWAP
            else -> OracleType.CHAINLINK_PUSH
        }
    }

    /**
     * Resolves the feed ID for a pair and fetches the signed pull-oracle update payload from Hermes.
     */
    suspend fun fetchPythHermesUpdate(
        pairSymbol: String,
        targetOracle: String = PYTH_BASE_CONTRACT
    ): OracleUpdatePayload? = withContext(Dispatchers.IO) {
        val cleanPair = pairSymbol.replace("wbCOIN", "cbETH").replace("WETH", "ETH")
        val feedId = PYTH_FEED_IDS[cleanPair]
            ?: PYTH_FEED_IDS.entries.firstOrNull { cleanPair.contains(it.key.substringBefore('/')) }?.value
            ?: PYTH_FEED_IDS["ETH/USD"]!!

        val url = "https://hermes.pyth.network/v2/updates/price/latest?ids[]=$feedId&encoding=hex&parsed=true"
        return@withContext try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "BaseAgent-OracleUpdater/1.0")
                .get()
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bodyStr = resp.body?.string().orEmpty()
                val json = JSONObject(bodyStr)
                val binary = json.optJSONObject("binary")
                val dataArr = binary?.optJSONArray("data")
                val rawUpdateHex = dataArr?.optString(0).orEmpty()
                if (rawUpdateHex.isBlank()) return@use null

                val parsedArr = json.optJSONArray("parsed")
                val firstParsed = parsedArr?.optJSONObject(0)
                val priceObj = firstParsed?.optJSONObject("price")
                val rawPrice = priceObj?.optLong("price", 0L) ?: 0L
                val expo = priceObj?.optInt("expo", -8) ?: -8
                val publishTime = priceObj?.optLong("publish_time", 0L) ?: System.currentTimeMillis() / 1000L
                val calculatedPrice = rawPrice.toDouble() * Math.pow(10.0, expo.toDouble())

                // Format updatePriceFeeds(bytes[]) calldata
                val cleanHex = rawUpdateHex.removePrefix("0x")
                val calldata = encodePythUpdatePriceFeeds(listOf(cleanHex))

                OracleUpdatePayload(
                    oracleType = OracleType.PYTH_HERMES,
                    feedIdHex = feedId,
                    priceServiceUrl = url,
                    targetOracleAddress = targetOracle,
                    updateCalldataHex = calldata,
                    feeWei = BigInteger.ONE, // 1 wei fee per Pyth update on Base
                    publishTimeSec = publishTime,
                    priceUsd = calculatedPrice,
                    status = "fresh"
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Encodes canonical Pyth updatePriceFeeds(bytes[] updateData).
     */
    fun encodePythUpdatePriceFeeds(updatePayloadsHex: List<String>): String {
        val count = updatePayloadsHex.size
        val offsets = mutableListOf<Int>()
        var currentDataOffset = count * 32

        val payloadsClean = updatePayloadsHex.map { it.removePrefix("0x") }
        val encodedPayloads = mutableListOf<String>()

        for (p in payloadsClean) {
            offsets.add(currentDataOffset)
            val byteLen = p.length / 2
            val paddedLen = (p.length + 63) / 64 * 64
            val dataPadded = p.padEnd(paddedLen, '0')
            val lenWord = BigInteger.valueOf(byteLen.toLong()).toString(16).padStart(64, '0')
            encodedPayloads.add(lenWord + dataPadded)
            currentDataOffset += 32 + (paddedLen / 2)
        }

        val arrayOffsetWord = "20".padStart(64, '0') // offset to array = 0x20
        val arrayLenWord = BigInteger.valueOf(count.toLong()).toString(16).padStart(64, '0')
        val offsetWords = offsets.joinToString("") { BigInteger.valueOf(it.toLong()).toString(16).padStart(64, '0') }
        val payloadData = encodedPayloads.joinToString("")

        return SELECTOR_PYTH_UPDATE_PRICE_FEEDS + arrayOffsetWord + arrayLenWord + offsetWords + payloadData
    }

    /**
     * Bundles pull-oracle updates into an atomic multicall/batch with the liquidation call.
     */
    fun bundleOracleUpdateWithLiquidation(
        oracleUpdate: OracleUpdatePayload?,
        liquidationTargetAddress: String,
        liquidationCalldataHex: String
    ): Pair<List<String>, List<String>> {
        val targets = mutableListOf<String>()
        val calldatas = mutableListOf<String>()

        if (oracleUpdate != null && oracleUpdate.updateCalldataHex.isNotBlank() &&
            ChainConstants.isValidEthAddress(oracleUpdate.targetOracleAddress)
        ) {
            targets.add(oracleUpdate.targetOracleAddress)
            calldatas.add(oracleUpdate.updateCalldataHex)
        }

        targets.add(liquidationTargetAddress)
        calldatas.add(liquidationCalldataHex)

        return targets to calldatas
    }
}
