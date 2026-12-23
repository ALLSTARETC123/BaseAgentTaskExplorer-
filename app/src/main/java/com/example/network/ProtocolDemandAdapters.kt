package com.example.network

import com.example.core.ChainConstants
import com.example.data.TaskEntity
import com.example.data.TaskState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * CoW Protocol Base Batch Auction Feed (https://api.cow.fi/base/api/v1/auction).
 * Permissionless zero-marketing protocol demand: surfaces live signed swap intent batches
 * on Base mainnet (8453) so a Base solver/agent node can evaluate optimal batch routes,
 * fee surplus, and token liquidity without waiting for buyer discovery.
 */
class CowProtocolBaseAuctionAdapter(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
) : ExternalFeedAdapter {

    override val id = "protocol_cow_base"
    override val displayName = "CoW Protocol — Base Solver Auctions"
    override val feedUrl = ChainConstants.COW_BASE_AUCTION_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val req = Request.Builder()
            .url(feedUrl)
            .header("Accept", "application/json")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val latency = System.currentTimeMillis() - start
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val cleanErr = if (resp.code == 403) {
                        "CoW Base auction HTTP 403 (WAF/datacenter IP blocked; retry from home Wi-Fi/residential network)"
                    } else {
                        "CoW Base auction HTTP ${resp.code}: ${body.take(140)}"
                    }
                    return@withContext ExternalPollResult(
                        ok = false,
                        tasks = emptyList(),
                        filteredNoiseCount = 0,
                        detail = cleanErr,
                        httpCode = resp.code,
                        latencyMs = latency
                    )
                }
                val parsed = parseAuctionJson(body)
                ExternalPollResult(
                    ok = true,
                    tasks = parsed,
                    filteredNoiseCount = 0,
                    detail = "HTTP ${resp.code} • ${latency}ms • ${parsed.size} live Base solver auction batch(es) on CoW Protocol",
                    httpCode = resp.code,
                    latencyMs = latency,
                    contentType = "application/json"
                )
            }
        } catch (e: Exception) {
            ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = 0,
                detail = "CoW Base auction error: ${e.message}",
                latencyMs = System.currentTimeMillis() - start
            )
        }
    }

    companion object {
        private val KNOWN_BASE_TOKEN_SYMBOLS = mapOf(
            ChainConstants.USDC_ADDRESS.lowercase(Locale.US) to ("USDC" to 6),
            "0x4200000000000000000000000000000000000006" to ("WETH" to 18),
            "0xcbb7c0000ab88b473b1f5afd9ef808440eed33bf" to ("cbBTC" to 8),
            "0x50c5725949a6f0c72e6c4a641f24049a917db0cb" to ("DAI" to 18),
            "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913" to ("USDC" to 6)
        )

        fun parseAuctionJson(body: String, nowMs: Long = System.currentTimeMillis()): List<TaskEntity> {
            val root = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return emptyList()
            val orders: JSONArray = root.optJSONArray("orders") ?: return emptyList()
            if (orders.length() == 0) return emptyList()

            val auctionId = root.optString("id").ifBlank { root.optLong("block", 0L).toString() }.ifBlank { "latest" }
            val blockNum = root.optLong("block", 0L)
            val pricesObj = root.optJSONObject("prices")

            val orderSummaries = mutableListOf<String>()
            var usdcNotional = 0.0
            val usdcLower = ChainConstants.USDC_ADDRESS.lowercase(Locale.US)
            for (i in 0 until orders.length().coerceAtMost(8)) {
                val o = orders.optJSONObject(i) ?: continue
                val sellTok = o.optString("sellToken").lowercase(Locale.US)
                val buyTok = o.optString("buyToken").lowercase(Locale.US)
                val sellAmt = o.optString("sellAmount").toBigIntegerOrNull() ?: BigInteger.ZERO
                val buyAmt = o.optString("buyAmount").toBigIntegerOrNull() ?: BigInteger.ZERO
                val kind = o.optString("kind", "sell")
                val (sellSym, sellDec) = KNOWN_BASE_TOKEN_SYMBOLS[sellTok] ?: ("0x${sellTok.removePrefix("0x").take(4)}" to 18)
                val (buySym, buyDec) = KNOWN_BASE_TOKEN_SYMBOLS[buyTok] ?: ("0x${buyTok.removePrefix("0x").take(4)}" to 18)
                val sellFmt = BigDecimal(sellAmt).divide(BigDecimal.TEN.pow(sellDec), 4, RoundingMode.DOWN).toPlainString()
                val buyFmt = BigDecimal(buyAmt).divide(BigDecimal.TEN.pow(buyDec), 4, RoundingMode.DOWN).toPlainString()
                if (sellTok == usdcLower) {
                    usdcNotional += BigDecimal(sellAmt).divide(BigDecimal.TEN.pow(6), 2, RoundingMode.DOWN).toDouble()
                } else if (buyTok == usdcLower) {
                    usdcNotional += BigDecimal(buyAmt).divide(BigDecimal.TEN.pow(6), 2, RoundingMode.DOWN).toDouble()
                }
                val uidShort = o.optString("uid").take(12)
                orderSummaries += "- [$kind] $sellFmt $sellSym -> min $buyFmt $buySym ($uidShort...)"
            }

            val tokenCount = pricesObj?.length() ?: 0
            val desc = buildString {
                append("Live CoW Protocol Base Batch Auction #$auctionId (Base block $blockNum)\n")
                append("Open signed intent orders: ${orders.length()} • Priced auction tokens: $tokenCount\n")
                if (usdcNotional > 0.0) {
                    append("Visible USDC leg volume in top batch: $${String.format(Locale.US, "%.2f", usdcNotional)}\n")
                }
                append("\nTop Intent Orders:\n")
                append(orderSummaries.joinToString("\n"))
                append("\n\nExecution Note: Solver settlement settles atomically on-chain in Base block execution when winning surplus; requires a registered CoW solver bond or Base ETH gas for settlement.")
            }

            return listOf(
                TaskEntity(
                    id = "protocol_cow_base:$auctionId",
                    source = "protocol_cow_base",
                    extId = auctionId,
                    title = "CoW Base Batch #$auctionId • ${orders.length()} Live Swap Intents",
                    description = desc.take(3500),
                    acceptance = "Permissionless on-chain solver auction on Base (8453). Atomic block-level surplus settlement; solver bond/gas required for live on-chain settle.",
                    outputFormat = "json",
                    category = "code",
                    tagsCsv = "protocol:cow_solver,zero-marketing,base_8453,live_auction",
                    feeAmountUsd = if (usdcNotional > 0.0) (usdcNotional * 0.0005).coerceIn(0.10, 50.0) else 0.50,
                    feeToken = "USDC",
                    feeNetwork = ChainConstants.CAIP2,
                    escrowStatus = "protocol_auction",
                    deadlineAt = nowMs + 120_000L,
                    state = TaskState.DISCOVERED,
                    externalUrl = ChainConstants.COW_BASE_APP_URL
                )
            )
        }
    }
}

/**
 * Base Mainnet On-Chain Keeper & DeFi Automation Readiness Feed (protocol_base_keepers).
 * Performs real JSON-RPC reads via BaseRpcClient against verified Base mainnet contracts
 * (Chainlink Automation v2.1 Registry & Aave V3 ProtocolDataProvider) and checks the
 * operator's System Gas Wallet ETH balance. Never fabricates transactions or balances.
 */
class BaseKeeperMonitorAdapter(
    private val rpcClient: BaseRpcClient,
    private val rpcUrlProvider: () -> String,
    private val systemWalletAddressProvider: () -> String,
    private val liquidatorEngine: com.example.domain.BaseLiquidatorEngine = com.example.domain.BaseLiquidatorEngine(rpcClient)
) : ExternalFeedAdapter {

    override val id = "protocol_base_keepers"
    override val displayName = "Base Liquidators — Morpho Blue & Aave V3"
    override val feedUrl = ChainConstants.MORPHO_GRAPHQL_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val rpcUrl = rpcUrlProvider().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val sysAddr = ChainConstants.sanitizeEthAddress(systemWalletAddressProvider())
        val snap = liquidatorEngine.scanBaseLiquidations(
            rpcUrl = rpcUrl,
            walletAddress = sysAddr,
            verifyTopOnChain = 4
        )
        val latency = System.currentTimeMillis() - start
        if (snap.error != null) {
            return@withContext ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = 0,
                detail = "Base liquidator error: ${snap.error}",
                httpCode = 502,
                latencyMs = latency
            )
        }

        val gasReady = snap.walletEthBalance >= 0.0005
        val readyLabel = if (gasReady) "GAS READY" else "NEEDS GAS/FLASH"
        val tasks = snap.targets.take(10).map { t ->
            val desc = buildString {
                append("${t.protocol} Base (8453) • Block #${snap.blockNumber} • ${t.tier.label}\n")
                append("• Borrower: ${t.borrower}\n")
                append("• Pair: ${t.pairLabel} (LLTV ${String.format(Locale.US, "%.1f%%", t.lltvPct)}${if (t.correlatedPair) ", correlated" else ""})\n")
                append("• Health Factor: ${String.format(Locale.US, "%.4f", t.healthFactor)} (${String.format(Locale.US, "%.2f%%", t.distanceToLiqPct)} to liq)\n")
                append("• Debt / Collateral: $${String.format(Locale.US, "%.2f", t.borrowUsd)} / $${String.format(Locale.US, "%.2f", t.collateralUsd)}\n")
                append("• LIF Bonus: ${String.format(Locale.US, "%.2f%%", t.bonusPct)} ($${String.format(Locale.US, "%.2f", t.grossBonusUsd)} gross)\n")
                append("• Est. Net Profit: $${String.format(Locale.US, "%.2f", t.netProfitUsd)} (slip $${String.format(Locale.US, "%.2f", t.estimatedSlippageUsd)} + gas $${String.format(Locale.US, "%.4f", t.estimatedGasUsd)})\n")
                if (t.onChainDetail.isNotBlank()) append("• On-chain: ${t.onChainDetail}\n")
                if (t.liquidateCalldataHex.isNotBlank()) append("• Calldata ready (${t.liquidateCalldataHex.length / 2} bytes) in Live → Liquidator\n")
            }
            TaskEntity(
                id = "protocol_base_keepers:${t.id}",
                source = "protocol_base_keepers",
                extId = t.id,
                title = "[${t.tier.label}] ${t.pairLabel} HF ${String.format(Locale.US, "%.4f", t.healthFactor)} • Net $${String.format(Locale.US, "%.2f", t.netProfitUsd)}",
                description = desc,
                acceptance = "Morpho Blue Base liquidation target verified against bad-debt & LIF gates ($readyLabel).",
                outputFormat = "json",
                category = "code",
                tagsCsv = "protocol:liquidator,morpho_blue,base_8453,${t.tier.name.lowercase(Locale.US)}",
                feeAmountUsd = t.netProfitUsd.coerceAtLeast(0.01),
                feeToken = "ETH",
                feeNetwork = ChainConstants.CAIP2,
                escrowStatus = if (gasReady) "gas_ready" else "needs_gas",
                deadlineAt = System.currentTimeMillis() + 300_000L,
                state = TaskState.DISCOVERED,
                externalUrl = "https://basescan.org/address/${t.borrower}"
            )
        }

        ExternalPollResult(
            ok = true,
            tasks = emptyList(),
            filteredNoiseCount = snap.badDebtFilteredCount,
            detail = "HTTP 200 • ${latency}ms • #${snap.blockNumber} • ${snap.liveStrikeCount} strikes, ${snap.armedWatchCount} armed (${snap.badDebtFilteredCount} bad debt cut)",
            httpCode = 200,
            latencyMs = latency,
            contentType = "application/json"
        )
    }
}
