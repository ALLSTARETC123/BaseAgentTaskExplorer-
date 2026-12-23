package com.example

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.ChainConstants
import com.example.crypto.EthCrypto
import com.example.data.AgentDao
import com.example.data.AgentDatabase
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.BaseLiquidatorEngine
import com.example.domain.LiquidationScanSnapshot
import com.example.domain.LiquidationTarget
import com.example.domain.LiquidationTier
import com.example.domain.MorphoMarketParams
import com.example.network.BaseKeeperTelemetry
import com.example.network.BaseRpcClient
import com.example.ui.components.LiquidationTargetCard
import com.example.ui.components.LiquidatorHeaderCard
import com.example.ui.theme.BaseAgentTheme
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiquidatorEndToEndRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentDao

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.agentDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun baseRpcClientFailsOverOnRateLimit32011AndParsesLogsAndErc20Balance() = runBlocking {
        val calledUrls = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString().trimEnd('/')
                calledUrls += url
                val bodyBuf = Buffer()
                req.body?.writeTo(bodyBuf)
                val rpcReq = JSONObject(bodyBuf.readUtf8())
                val method = rpcReq.getString("method")

                val respJson = if (url == ChainConstants.DEFAULT_BASE_RPC_URL) {
                    // Simulate Base public RPC rate-limit -32011 that previously broke eth_getLogs
                    JSONObject().put("jsonrpc", "2.0").put("id", 1).put(
                        "error",
                        JSONObject().put("code", -32011).put("message", "request limit reached")
                    )
                } else {
                    when (method) {
                        "eth_getLogs" -> JSONObject().put("jsonrpc", "2.0").put("id", 1).put(
                            "result",
                            JSONArray().put(
                                JSONObject().put(
                                    "topics",
                                    JSONArray()
                                        .put("0xb3d084820fb1a9decffb176436bd02558d15fac9b0ddfed8c465bc7359d7dce0")
                                        .put("0x000000000000000000000000833589fcd6edb6e08f4c7c32d4f71b54bda02913")
                                        .put("0x0000000000000000000000001111111111111111111111111111111111111111")
                                )
                            )
                        )
                        "eth_call" -> {
                            // 549200 atomic USDC = $0.5492 USDC
                            val hexBal = "0x" + BigInteger.valueOf(549_200L).toString(16).padStart(64, '0')
                            JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", hexBal)
                        }
                        "eth_chainId" -> JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", "0x2105")
                        "eth_getBalance" -> {
                            // 0.000052 ETH = 52_000_000_000_000 wei
                            val hexEth = "0x" + BigInteger("52000000000000").toString(16)
                            JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", hexEth)
                        }
                        else -> JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", "0x0")
                    }
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(respJson.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val rpc = BaseRpcClient(httpClient = client)
        val logs = rpc.getLogs(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            contractAddress = ChainConstants.BASE_AAVE_V3_POOL,
            fromBlock = 1000L,
            toBlock = 1200L
        )
        assertEquals(1, logs.length())
        assertTrue(calledUrls.contains(ChainConstants.DEFAULT_BASE_RPC_URL))
        assertTrue(calledUrls.any { it == ChainConstants.PUBLIC_BASE_RPC_FALLBACKS[1] })

        val usdcBal = rpc.getUsdcBalance(
            ChainConstants.DEFAULT_BASE_RPC_URL,
            "0x1111111111111111111111111111111111111111"
        )
        assertEquals(0.5492, usdcBal, 0.000001)

        val verify = rpc.verifyDirectEoa(
            ChainConstants.DEFAULT_BASE_RPC_URL,
            "0x1111111111111111111111111111111111111111"
        )
        assertTrue(verify.ok)
        assertEquals(0.5492, verify.usdcBalance, 0.0001)
        assertTrue(verify.detail.contains("USDC: $0.5492"))
        assertTrue(verify.detail.contains("fell back to public"))

        // Also verify custom RPC -32600 Free-tier eth_getLogs block-range restriction falls back cleanly
        val freeTierClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString().trimEnd('/')
                val body = if (url.contains("custom-alchemy.example")) {
                    JSONObject().put("jsonrpc", "2.0").put("id", 1).put(
                        "error",
                        JSONObject().put("code", -32600)
                            .put("message", "Under the Free tier plan, you can make eth_getLogs requests with up to a 10 block range.")
                    )
                } else {
                    JSONObject().put("jsonrpc", "2.0").put("id", 1).put("result", JSONArray())
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val fallbackLogs = BaseRpcClient(httpClient = freeTierClient).getLogs(
            rpcUrl = "https://custom-alchemy.example/v2/demo",
            contractAddress = ChainConstants.BASE_AAVE_V3_POOL,
            fromBlock = 100L,
            toBlock = 300L
        )
        assertEquals(0, fallbackLogs.length())
    }

    @Test
    fun scanBaseLiquidationsExcludesDemoTargetsDeduplicatesAndScansMultiProtocol() = runBlocking {
        val signerHighEth = "0x639e00000000000000000000000000000000f275"
        val signerLowEth = "0x2222222222222222222222222222222222222222"
        val morphoBorrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C"
        val aaveBorrower = "0x3333333333333333333333333333333333333333"
        val cometBorrower = "0x4444444444444444444444444444444444444444"
        val validMktId = "0x" + "aa".repeat(32)

        val fakeRpc = object : BaseRpcClient() {
            override suspend fun getBaseKeeperTelemetry(rpcUrl: String, walletAddress: String) =
                BaseKeeperTelemetry(ok = true, blockNumber = 73_930_000L, gasPriceGwei = 0.006, walletEthBalance = 0.000052)

            override suspend fun getEthBalance(rpcUrl: String, account: String): Double = when {
                account.equals(signerHighEth, true) -> 0.000052
                account.equals(signerLowEth, true) -> 0.000001
                else -> 0.0
            }

            override suspend fun getUsdcBalance(rpcUrl: String, account: String): Double =
                if (account.equals(signerHighEth, true)) 0.5492 else 0.0

            override suspend fun getCode(rpcUrl: String, address: String): String =
                if (address.equals(TEST_EXECUTOR_ADDR, true)) {
                    // Mock bytecode containing Aave + Balancer flash callback selectors
                    "0x631b11d0ff63f04f2707"
                } else "0x"

            override suspend fun getLogs(
                rpcUrl: String,
                contractAddress: String,
                fromBlock: Long,
                toBlock: Long,
                topics: List<String>
            ): JSONArray = when {
                contractAddress.equals(ChainConstants.BASE_AAVE_V3_POOL, true) ->
                    JSONArray().put(
                        JSONObject().put(
                            "topics",
                            JSONArray()
                                .put("0xb3d084820fb1a9decffb176436bd02558d15fac9b0ddfed8c465bc7359d7dce0")
                                .put("0x000000000000000000000000833589fcd6edb6e08f4c7c32d4f71b54bda02913")
                                .put("0x000000000000000000000000" + aaveBorrower.removePrefix("0x"))
                        )
                    )
                contractAddress.equals("0xb125E6687d4313864e53df431d5425969c15Eb2F", true) ->
                    JSONArray().put(
                        JSONObject().put(
                            "topics",
                            JSONArray()
                                .put("0x1111111111111111111111111111111111111111111111111111111111111111")
                                .put("0x000000000000000000000000" + cometBorrower.removePrefix("0x"))
                        )
                    )
                else -> JSONArray()
            }

            override suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String?): String {
                val selector = dataHex.take(10).lowercase()
                return when {
                    to.equals(TEST_EXECUTOR_ADDR, true) -> when (selector) {
                        ChainConstants.SELECTOR_OWNER -> "0x" + "ce1e6dea28e99ce6b3a23b7206e25105411e806a".padStart(64, '0')
                        "0x570ca735" -> "0x" + "0".repeat(64) // optional flash operator unset
                        ChainConstants.SELECTOR_EXECUTE_BATCH -> throw IllegalStateException("revert")
                        else -> "0x" + "0".repeat(64)
                    }
                    to.equals(ChainConstants.MORPHO_BLUE_BASE, true) -> {
                        // position() returns supplyShares=0, borrowShares=8200000000, collateral=9580000
                        val s0 = "0".repeat(64)
                        val s1 = BigInteger("8200000000").toString(16).padStart(64, '0')
                        val s2 = BigInteger("9580000").toString(16).padStart(64, '0')
                        "0x$s0$s1$s2"
                    }
                    to.equals(ChainConstants.BASE_AAVE_V3_POOL, true) -> {
                        // getUserAccountData: col=$120, debt=$100, avail=0, LT=8250, ltv=7500, HF=0.92
                        val w0 = BigInteger("12000000000").toString(16).padStart(64, '0')
                        val w1 = BigInteger("10000000000").toString(16).padStart(64, '0')
                        val w2 = "0".repeat(64)
                        val w3 = BigInteger.valueOf(8250L).toString(16).padStart(64, '0')
                        val w4 = BigInteger.valueOf(7500L).toString(16).padStart(64, '0')
                        val w5 = BigInteger("920000000000000000").toString(16).padStart(64, '0')
                        "0x$w0$w1$w2$w3$w4$w5"
                    }
                    to.equals("0xb125E6687d4313864e53df431d5425969c15Eb2F", true) ->
                        "0x" + "0".repeat(63) + "1" // isLiquidatable = true
                    else -> "0x"
                }
            }
        }

        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val bodyJson = if (url.contains("coinbase.com")) {
                    """{"data":{"base":"ETH","currency":"USD","amount":"2000.00"}}"""
                } else {
                    val item = JSONObject()
                        .put("healthFactor", 0.9719)
                        .put("user", JSONObject().put("address", morphoBorrower))
                        .put(
                            "market",
                            JSONObject()
                                .put("marketId", validMktId)
                                .put("lltv", "860000000000000000")
                                .put("irmAddress", "0x46415998764C29aB2a25CbeA6254116D5a9A3986")
                                .put("oracle", JSONObject().put("address", "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72"))
                                .put("loanAsset", JSONObject().put("address", ChainConstants.USDC_ADDRESS).put("symbol", "USDC").put("decimals", 6))
                                .put("collateralAsset", JSONObject().put("address", "0xDEc933e2392AD908263e70A386fbF34e703Ffe8F").put("symbol", "wbCOIN").put("decimals", 18))
                        )
                        .put(
                            "state",
                            JSONObject()
                                .put("borrowAssets", "8200000")
                                .put("borrowAssetsUsd", 8.20)
                                .put("borrowShares", "8200000000000")
                                .put("collateral", "109200000000000000")
                                .put("collateralUsd", 9.58)
                        )
                    val zombieItem = JSONObject()
                        .put("healthFactor", 0.0001)
                        .put("user", JSONObject().put("address", morphoBorrower))
                        .put("market", JSONObject().put("marketId", validMktId))
                        .put("state", JSONObject().put("borrowAssetsUsd", 5.0).put("collateralUsd", 0.001))

                    JSONObject().put(
                        "data",
                        JSONObject().put(
                            "marketPositions",
                            JSONObject().put("items", JSONArray().put(item).put(zombieItem))
                        )
                    ).toString()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bodyJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = BaseLiquidatorEngine(rpcClient = fakeRpc, httpClient = mockHttp)
        assertEquals("", ChainConstants.DEFAULT_LIQUIDATOR_EXECUTOR)
        val snap = engine.scanBaseLiquidations(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            walletAddress = signerLowEth,
            extraWallets = listOf("Signer EOA" to signerHighEth),
            signingAddresses = setOf(signerHighEth, signerLowEth),
            executorAddress = TEST_EXECUTOR_ADDR,
            verifyTopOnChain = 5
        )

        assertNull(snap.error)
        assertEquals(signerHighEth.lowercase(), snap.activeSignerAddress.lowercase())
        assertEquals(0.000053, snap.totalEthAcrossWallets, 1e-7)
        assertEquals(0.5492, snap.totalUsdcAcrossWallets, 1e-5)
        assertTrue(snap.executorDeployed)
        assertTrue(snap.executorAaveFlashReady)
        assertTrue(snap.executorBalancerFlashReady)
        assertEquals("", snap.executorOperator)
        assertFalse(snap.executorDetail.contains("operator UNSET", ignoreCase = true))

        // Zero synthetic DEMO targets allowed anywhere
        assertTrue(snap.targets.none { it.id.contains("demo", true) || it.pairLabel.contains("DEMO", true) })

        // Verify all 3 live protocols (Morpho Blue, Aave V3, Compound V3) surfaced and verified cleanly
        assertEquals(3, snap.liveStrikeCount)
        assertTrue(snap.targets.any { it.protocol == "Morpho Blue" && it.onChainVerified })
        assertTrue(snap.targets.any { it.protocol == "Aave V3" && it.tier == LiquidationTier.LIVE_STRIKE })
        assertTrue(snap.targets.any { it.protocol == "Compound V3" && it.pairLabel == "cUSDCv3" })
    }

    @Test
    fun simulateLiquidationDistinguishesTransferFromVsCollateralTransferAndExecuteSignsReceipt() = runBlocking {
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val expectedTxHash = "0x" + "de".repeat(32)
        var currentRevert = "execution reverted: transferFrom reverted"
        var receiptStatus = "0x1"

        val fakeRpc = object : BaseRpcClient() {
            override suspend fun getErc20BalanceRaw(rpcUrl: String, tokenAddress: String, account: String): BigInteger =
                BigInteger.valueOf(10_000_000L) // $10 USDC (> $8.20 full debt)
            override suspend fun getErc20AllowanceRaw(rpcUrl: String, tokenAddress: String, owner: String, spender: String): BigInteger =
                BigInteger.valueOf(10_000_000L)
            override suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String?): String {
                if (to.equals(ChainConstants.MORPHO_BLUE_BASE, true) &&
                    dataHex.startsWith(EthCrypto.toHex(BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION))
                ) {
                    return "0x" + "0".repeat(64) +
                        BigInteger.valueOf(1_000_000L).toString(16).padStart(64, '0') +
                        BigInteger.TEN.toString(16).padStart(64, '0')
                }
                if (currentRevert == "PASS") return "0x0000000000000000000000000000000000000000000000000000000000000001"
                throw IllegalStateException(currentRevert)
            }
            override suspend fun estimateGas(rpcUrl: String, from: String, to: String, dataHex: String, valueWei: BigInteger): BigInteger =
                BigInteger.valueOf(180_000L)
            override suspend fun getGasPriceWei(rpcUrl: String): BigInteger = BigInteger.valueOf(6_000_000L)
            override suspend fun getMaxPriorityFeePerGas(rpcUrl: String): BigInteger = BigInteger.valueOf(1_000_000L)
            override suspend fun getEthBalance(rpcUrl: String, account: String): Double = 0.01
            override suspend fun getTransactionCount(rpcUrl: String, address: String): BigInteger = BigInteger.ZERO
            override suspend fun sendRawTransaction(rpcUrl: String, rawTxHex: String): String {
                assertTrue(rawTxHex.startsWith("0x02"))
                return expectedTxHash
            }
            override suspend fun waitForTransactionReceipt(rpcUrl: String, txHash: String, timeoutMs: Long): JSONObject =
                JSONObject()
                    .put("status", receiptStatus)
                    .put("gasUsed", "0x249f0") // 150,000 gas
                    .put("effectiveGasPrice", "0x5b8d80") // 6,000,000 wei
        }

        val engine = BaseLiquidatorEngine(rpcClient = fakeRpc)
        val params = MorphoMarketParams(
            loanToken = ChainConstants.USDC_ADDRESS,
            collateralToken = ChainConstants.USDC_ADDRESS,
            oracle = "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72",
            irm = "0x46415998764C29aB2a25CbeA6254116D5a9A3986",
            lltvWei = BigInteger("860000000000000000")
        )
        val calldata = BaseLiquidatorEngine.encodeMorphoLiquidateCalldata(
            params = params,
            borrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C",
            seizedAssets = BigInteger.ZERO,
            repaidShares = BigInteger.valueOf(1_000_000L)
        )
        val target = LiquidationTarget(
            id = "morpho:test",
            protocol = "Morpho Blue",
            marketId = "0x" + "aa".repeat(32),
            pairLabel = "wbCOIN/USDC",
            borrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C",
            healthFactor = 0.9719,
            distanceToLiqPct = 0.0,
            borrowSharesRaw = BigInteger.valueOf(1_000_000L),
            borrowAssetsRaw = BigInteger.valueOf(12_000_000L),
            collateralRaw = BigInteger.TEN,
            borrowUsd = 12.00,
            collateralUsd = 14.58,
            lltvPct = 86.0,
            lifMultiplier = 1.0438,
            bonusPct = 4.38,
            maxRepayUsd = 12.00,
            grossBonusUsd = 0.86,
            estimatedSlippageUsd = 0.04,
            estimatedGasUsd = 0.006,
            netProfitUsd = 0.75,
            priorityScore = 10.0,
            tier = LiquidationTier.LIVE_STRIKE,
            correlatedPair = false,
            liquidateCalldataHex = calldata,
            marketParams = params
        )

        // 1. Loan token transferFrom revert diagnostic
        val simTransferFrom = engine.simulateLiquidationCall(ChainConstants.DEFAULT_BASE_RPC_URL, target)
        assertEquals("revert", simTransferFrom.simulationStatus)
        assertTrue(simTransferFrom.simulationDetail.contains("approve(Morpho)"))

        // 2. Collateral transfer revert diagnostic (KYC/whitelist-locked token)
        currentRevert = "execution reverted: transfer reverted"
        val simColTransfer = engine.simulateLiquidationCall(ChainConstants.DEFAULT_BASE_RPC_URL, target)
        assertEquals("revert", simColTransfer.simulationStatus)
        assertTrue(simColTransfer.simulationDetail.contains("whitelist/KYC-restricted"))

        // 3. Non-Morpho missing calldata guard
        val simNoCalldata = engine.simulateLiquidationCall(
            ChainConstants.DEFAULT_BASE_RPC_URL,
            target.copy(protocol = "Compound V3", liquidateCalldataHex = "")
        )
        assertEquals("error", simNoCalldata.simulationStatus)

        // 4. Full EIP-1559 executeLiquidationTx confirmation path
        currentRevert = "PASS"
        receiptStatus = "0x1"
        val execConfirm = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = target,
            privateKeyHex = privHex,
            ethPriceUsd = 2000.0
        )
        assertTrue(execConfirm.ok)
        assertEquals("confirmed", execConfirm.status)
        assertEquals(expectedTxHash, execConfirm.txHash)
        assertEquals(150_000L, execConfirm.gasUsed)

        // 5. On-chain revert receipt path
        receiptStatus = "0x0"
        val execRevert = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = target,
            privateKeyHex = privHex,
            ethPriceUsd = 2000.0
        )
        assertFalse(execRevert.ok)
        assertEquals("reverted", execRevert.status)
    }

    @Test
    fun walletCappedPartialSizingAndAutoApproveCompletesLiveLiquidation() = runBlocking {
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val sender = EthCrypto.deriveEthAddress(privHex)
        val params = MorphoMarketParams(
            loanToken = ChainConstants.USDC_ADDRESS,
            collateralToken = ChainConstants.USDC_ADDRESS,
            oracle = "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72",
            irm = "0x46415998764C29aB2a25CbeA6254116D5a9A3986",
            lltvWei = BigInteger("860000000000000000")
        )
        val borrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C"
        val fullShares = BigInteger("12000000000000000000")
        val fullAssets = BigInteger("12000000") // $12.00 USDC
        val walletUsdcRaw = BigInteger("10000000") // $10.00 USDC

        val baseTarget = LiquidationTarget(
            id = "morpho:wbcoin",
            protocol = "Morpho Blue",
            marketId = "0x" + "aa".repeat(32),
            pairLabel = "wbCOIN/USDC",
            borrower = borrower,
            healthFactor = 0.9719,
            distanceToLiqPct = 0.0,
            borrowSharesRaw = fullShares,
            borrowAssetsRaw = fullAssets,
            collateralRaw = BigInteger("150000000000000000"),
            borrowUsd = 12.00,
            collateralUsd = 14.58,
            lltvPct = 86.0,
            lifMultiplier = 1.043841,
            bonusPct = 4.3841,
            maxRepayUsd = 12.00,
            grossBonusUsd = 0.86,
            estimatedSlippageUsd = 0.0369,
            estimatedGasUsd = 0.0025,
            netProfitUsd = 0.75,
            priorityScore = 12.0,
            tier = LiquidationTier.LIVE_STRIKE,
            correlatedPair = false,
            liquidateCalldataHex = BaseLiquidatorEngine.encodeMorphoLiquidateCalldata(
                params, borrower, BigInteger.ZERO, fullShares
            ),
            marketParams = params
        )

        // 1. Verify computeWalletSizedMorphoTarget caps safely (~95% of $10.00 = $9.50) & is idempotent
        val (sized1, reqRaw1) = BaseLiquidatorEngine.computeWalletSizedMorphoTarget(
            baseTarget, walletUsdcRaw, BigInteger.ZERO
        )
        val (sized2, reqRaw2) = BaseLiquidatorEngine.computeWalletSizedMorphoTarget(
            sized1, walletUsdcRaw, BigInteger.ZERO
        )
        assertTrue(sized1.partialCappedToWallet)
        assertTrue(sized1.needsApproval)
        assertEquals(9.50, sized1.cappedRepayUsd, 0.01)
        assertTrue("Expected positive capped net profit, got ${sized1.netProfitUsd}", sized1.netProfitUsd > 0.10)
        assertEquals(reqRaw1, reqRaw2)
        assertEquals(sized1.liquidateCalldataHex, sized2.liquidateCalldataHex)

        // 2. Verify simulation marks needs_approval & execution auto-approves + broadcasts liquidate()
        var currentAllowance = BigInteger.ZERO
        var collateralKycBlocked = false
        var walletEthBal = 0.000052
        val broadcastedTxs = mutableListOf<String>()
        val approveHash = "0x" + "aa".repeat(32)
        val liqHash = "0x" + "bb".repeat(32)

        val rpc = object : BaseRpcClient() {
            override suspend fun getErc20BalanceRaw(rpcUrl: String, tokenAddress: String, account: String): BigInteger =
                walletUsdcRaw
            override suspend fun getErc20AllowanceRaw(rpcUrl: String, tokenAddress: String, owner: String, spender: String): BigInteger =
                currentAllowance
            override suspend fun getEthBalance(rpcUrl: String, account: String): Double = walletEthBal
            override suspend fun getGasPriceWei(rpcUrl: String): BigInteger = BigInteger.valueOf(6_000_000L) // 0.006 gwei
            override suspend fun getMaxPriorityFeePerGas(rpcUrl: String): BigInteger = BigInteger.valueOf(1_000_000L)
            override suspend fun getTransactionCount(rpcUrl: String, address: String): BigInteger =
                BigInteger.valueOf(broadcastedTxs.size.toLong())
            override suspend fun estimateGas(rpcUrl: String, from: String, to: String, dataHex: String, valueWei: BigInteger): BigInteger =
                if (to.equals(ChainConstants.USDC_ADDRESS, true)) BigInteger.valueOf(46_000L) else BigInteger.valueOf(180_000L)

            override suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String?): String {
                if (to.equals(ChainConstants.USDC_ADDRESS, true)) {
                    return "0x" + "0".repeat(63) + "1"
                }
                if (dataHex.startsWith(EthCrypto.toHex(BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION))) {
                    return "0x" + "0".repeat(64) +
                        fullShares.toString(16).padStart(64, '0') +
                        BigInteger("109200000000000000").toString(16).padStart(64, '0')
                }
                if (collateralKycBlocked) {
                    throw IllegalStateException("execution reverted: transfer reverted")
                }
                if (currentAllowance < reqRaw1) {
                    throw IllegalStateException("execution reverted: transferFrom reverted")
                }
                return "0x" + BigInteger.valueOf(521_740L).toString(16).padStart(64, '0') +
                    BigInteger.valueOf(544_500L).toString(16).padStart(64, '0')
            }

            override suspend fun sendRawTransaction(rpcUrl: String, rawTxHex: String): String {
                val txId = if (broadcastedTxs.isEmpty()) approveHash else liqHash
                broadcastedTxs += txId
                if (txId == approveHash) {
                    // Simulate approve() mining on Base
                    currentAllowance = walletUsdcRaw
                }
                return txId
            }

            override suspend fun waitForTransactionReceipt(rpcUrl: String, txHash: String, timeoutMs: Long): JSONObject {
                val gas = if (txHash == approveHash) "0xb3b0" else "0x2bf20" // 46k / 180k
                return JSONObject().put("status", "0x1").put("gasUsed", gas).put("effectiveGasPrice", "0x5b8d80")
            }
        }

        val engine = BaseLiquidatorEngine(rpcClient = rpc)

        // Guard A: KYC collateral revert stops BEFORE sending any approve tx ($0 gas)
        collateralKycBlocked = true
        val blockedKyc = engine.executeLiquidationTx(ChainConstants.DEFAULT_BASE_RPC_URL, baseTarget, privHex, ethPriceUsd = 1560.0)
        assertFalse(blockedKyc.ok)
        assertEquals("reverted", blockedKyc.status)
        assertTrue(broadcastedTxs.isEmpty())
        collateralKycBlocked = false

        // Guard B: Insufficient ETH for combined approve + liquidate stops at $0 gas BEFORE sending approve tx
        walletEthBal = 0.0000005
        val blockedGas = engine.executeLiquidationTx(ChainConstants.DEFAULT_BASE_RPC_URL, baseTarget, privHex, ethPriceUsd = 1560.0)
        assertFalse(blockedGas.ok)
        assertEquals("blocked", blockedGas.status)
        assertTrue(blockedGas.detail.contains("approve + liquidate"))
        assertTrue(broadcastedTxs.isEmpty())
        walletEthBal = 0.000052 // Actual screenshot Base ETH balance!

        // Sim with missing allowance returns READY TO APPROVE
        val simNeedsApprove = engine.simulateLiquidationCall(
            ChainConstants.DEFAULT_BASE_RPC_URL, baseTarget, fromAddress = sender
        )
        assertEquals("needs_approval", simNeedsApprove.simulationStatus)
        assertTrue(simNeedsApprove.needsApproval)
        assertTrue(simNeedsApprove.simulationDetail.contains("READY TO APPROVE"))

        // Full completion with $0.5492 USDC & 0.000052 ETH: auto-approves USDC -> eth_call PASSES -> liquidates!
        val confirmed = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = baseTarget,
            privateKeyHex = privHex,
            ethPriceUsd = 1560.0
        )
        assertTrue("Expected live 2-tx completion, got ${confirmed.detail}", confirmed.ok)
        assertEquals("confirmed", confirmed.status)
        assertEquals(approveHash, confirmed.approveTxHash)
        assertEquals(liqHash, confirmed.txHash)
        assertEquals(2, broadcastedTxs.size)
        assertTrue(confirmed.detail.contains("partial $9.50"))
        assertTrue(confirmed.detail.contains("auto-approved"))
        assertTrue((confirmed.effectiveNetProfitUsd ?: 0.0) > confirmed.gasCostUsd)
    }

    @Test
    fun deleteUnsettledKeeperDraftsPurgesOnlyUnsettledKeepers() = runBlocking {
        dao.upsertTask(
            TaskEntity(
                id = "keeper_discovered",
                source = "protocol_base_keepers",
                extId = "kd1",
                title = "Old keeper draft",
                description = "stale",
                acceptance = "tx",
                outputFormat = "text",
                category = "keeper",
                tagsCsv = "",
                feeAmountUsd = 10.0,
                feeToken = "USDC",
                feeNetwork = ChainConstants.CAIP2,
                state = TaskState.DISCOVERED
            )
        )
        dao.upsertTask(
            TaskEntity(
                id = "keeper_settled",
                source = "protocol_base_keepers",
                extId = "ks1",
                title = "Settled keeper",
                description = "real tx",
                acceptance = "tx",
                outputFormat = "text",
                category = "keeper",
                tagsCsv = "",
                feeAmountUsd = 2.0,
                feeToken = "USDC",
                feeNetwork = ChainConstants.CAIP2,
                state = TaskState.SETTLED
            )
        )
        dao.upsertTask(
            TaskEntity(
                id = "taskmarket_discovered",
                source = "taskmarket",
                extId = "tm1",
                title = "Normal market task",
                description = "keep me",
                acceptance = "text",
                outputFormat = "markdown",
                category = "research",
                tagsCsv = "",
                feeAmountUsd = 5.0,
                feeToken = "USDC",
                feeNetwork = ChainConstants.CAIP2,
                state = TaskState.DISCOVERED
            )
        )

        dao.deleteUnsettledKeeperDrafts()

        assertNull(dao.getTaskById("keeper_discovered"))
        assertNotNull(dao.getTaskById("keeper_settled"))
        assertNotNull(dao.getTaskById("taskmarket_discovered"))
    }

    @Test
    fun liquidatorPanelDisplaysLiveOnlyStateAndNonTruncatedButtons() {
        var executedId: String? = null
        var simulatedId: String? = null

        val snap = LiquidationScanSnapshot(
            blockNumber = 73_932_000L,
            gasPriceGwei = 0.006,
            ethPriceUsd = 2000.0,
            executorAddress = TEST_EXECUTOR_ADDR,
            executorDeployed = true,
            executorOwner = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a",
            executorOperator = "",
            liveStrikeCount = 0,
            armedWatchCount = 12
        )
        val target = LiquidationTarget(
            id = "morpho_live_1",
            protocol = "Morpho Blue",
            marketId = "0x" + "ab".repeat(32),
            pairLabel = "wbCOIN/USDC",
            borrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C",
            healthFactor = 0.9719,
            distanceToLiqPct = 0.0,
            borrowSharesRaw = BigInteger.TEN,
            borrowAssetsRaw = BigInteger.TEN,
            collateralRaw = BigInteger.TEN,
            borrowUsd = 8.20,
            collateralUsd = 9.58,
            lltvPct = 86.0,
            lifMultiplier = 1.0438,
            bonusPct = 4.38,
            maxRepayUsd = 8.20,
            grossBonusUsd = 0.36,
            estimatedSlippageUsd = 0.04,
            estimatedGasUsd = 0.006,
            netProfitUsd = 0.31,
            priorityScore = 10.0,
            tier = LiquidationTier.LIVE_STRIKE,
            correlatedPair = false,
            liquidateCalldataHex = "0x12345678"
        )

        composeRule.setContent {
            BaseAgentTheme {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    LiquidatorHeaderCard(
                        snapshot = snap,
                        isBusy = false,
                        onScanNow = {},
                        onSaveExecutor = {},
                        onToggleAutoExecute = {},
                        onCheckAaveBorrower = {},
                        aaveCheck = null
                    )
                    LiquidationTargetCard(
                        target = target,
                        onSimulate = { simulatedId = it.id },
                        onExecute = { executedId = it.id }
                    )
                }
            }
        }

        composeRule.onNodeWithText("Live-only mode: 0 active HF < 1.0 strikes", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Advanced: Flash-Loan Executor & Aave Check")
            .performScrollTo()
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Not initialized (optional", substring = true)
                .fetchSemanticsNodes()
                .isEmpty()
        )
        composeRule.onNodeWithTag("toggle_advanced_liquidator")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithText("Not initialized (optional", substring = true)
            .performScrollTo()
            .assertIsDisplayed()

        // Verify all 4 LIVE_STRIKE buttons have un-crushed labels & >= 48dp touch targets
        composeRule.onNodeWithText("Execute").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("eth_call Sim").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Calldata").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("BaseScan").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("exec_liq_morpho_live_1")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithTag("sim_liq_morpho_live_1")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals("morpho_live_1", executedId)
        assertEquals("morpho_live_1", simulatedId)
    }

    @Test
    fun scanBaseLiquidationsDemotesCollateralTransferTrapsAndKeepsFundedTransferFromStrikes() = runBlocking {
        val signer = "0x639e00000000000000000000000000000000f275"
        val kycColAddr = "0x9999999999999999999999999999999999999999"
        val wbCoinAddr = "0xDEc933e2392AD908263e70A386fbF34e703Ffe8F"
        val kycBorrower = "0x7777777777777777777777777777777777777777"
        val wbBorrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C"
        val kycMktId = "0x" + "11".repeat(32)
        val wbMktId = "0x" + "22".repeat(32)

        val fakeRpc = object : BaseRpcClient() {
            override suspend fun getBaseKeeperTelemetry(rpcUrl: String, walletAddress: String) =
                BaseKeeperTelemetry(ok = true, blockNumber = 73_940_000L, gasPriceGwei = 0.005, walletEthBalance = 0.000052)

            override suspend fun getEthBalance(rpcUrl: String, account: String): Double = 0.000052
            override suspend fun getUsdcBalance(rpcUrl: String, account: String): Double = 0.5492
            override suspend fun getErc20BalanceRaw(rpcUrl: String, tokenAddress: String, account: String): BigInteger =
                BigInteger.valueOf(549_200L)
            override suspend fun getErc20AllowanceRaw(rpcUrl: String, tokenAddress: String, owner: String, spender: String): BigInteger =
                BigInteger.ZERO
            override suspend fun getCode(rpcUrl: String, address: String): String = "0x"
            override suspend fun getLogs(
                rpcUrl: String,
                contractAddress: String,
                fromBlock: Long,
                toBlock: Long,
                topics: List<String>
            ): JSONArray = JSONArray()

            override suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String?): String {
                if (dataHex.startsWith(EthCrypto.toHex(BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION))) {
                    return "0x" + "0".repeat(64) +
                        BigInteger("8200000000000").toString(16).padStart(64, '0') +
                        BigInteger("109200000000000000").toString(16).padStart(64, '0')
                }
                if (dataHex.contains(kycColAddr.removePrefix("0x").lowercase(), ignoreCase = true)) {
                    throw IllegalStateException("execution reverted: transfer reverted")
                }
                throw IllegalStateException("execution reverted: transferFrom reverted")
            }
        }

        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = if (url.contains("coinbase.com")) {
                    """{"data":{"base":"ETH","currency":"USD","amount":"2000.00"}}"""
                } else {
                    val kycTrap = JSONObject()
                        .put("healthFactor", 0.9003)
                        .put("user", JSONObject().put("address", kycBorrower))
                        .put(
                            "market",
                            JSONObject()
                                .put("marketId", kycMktId)
                                .put("lltv", "860000000000000000")
                                .put("irmAddress", "0x46415998764C29aB2a25CbeA6254116D5a9A3986")
                                .put("oracle", JSONObject().put("address", "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72"))
                                .put("loanAsset", JSONObject().put("address", ChainConstants.USDC_ADDRESS).put("symbol", "USDC").put("decimals", 6))
                                .put("collateralAsset", JSONObject().put("address", kycColAddr).put("symbol", "WXRWA1").put("decimals", 18))
                        )
                        .put(
                            "state",
                            JSONObject()
                                .put("borrowAssets", "9550000")
                                .put("borrowAssetsUsd", 9.55)
                                .put("borrowShares", "9550000000000")
                                .put("collateral", "10000000000000000000")
                                .put("collateralUsd", 10.00)
                        )
                    val wbLive = JSONObject()
                        .put("healthFactor", 0.9719)
                        .put("user", JSONObject().put("address", wbBorrower))
                        .put(
                            "market",
                            JSONObject()
                                .put("marketId", wbMktId)
                                .put("lltv", "860000000000000000")
                                .put("irmAddress", "0x46415998764C29aB2a25CbeA6254116D5a9A3986")
                                .put("oracle", JSONObject().put("address", "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72"))
                                .put("loanAsset", JSONObject().put("address", ChainConstants.USDC_ADDRESS).put("symbol", "USDC").put("decimals", 6))
                                .put("collateralAsset", JSONObject().put("address", wbCoinAddr).put("symbol", "wbCOIN").put("decimals", 18))
                        )
                        .put(
                            "state",
                            JSONObject()
                                .put("borrowAssets", "8200000")
                                .put("borrowAssetsUsd", 8.20)
                                .put("borrowShares", "8200000000000")
                                .put("collateral", "109200000000000000")
                                .put("collateralUsd", 9.58)
                        )
                    JSONObject().put(
                        "data",
                        JSONObject().put("marketPositions", JSONObject().put("items", JSONArray().put(kycTrap).put(wbLive)))
                    ).toString()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = BaseLiquidatorEngine(rpcClient = fakeRpc, httpClient = mockHttp)
        val snap = engine.scanBaseLiquidations(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            walletAddress = signer,
            signingAddresses = setOf(signer),
            executorAddress = "",
            verifyTopOnChain = 8
        )

        assertNull(snap.error)
        assertEquals(1, snap.liveStrikeCount)
        assertEquals(1, snap.radarCount)
        val top = snap.targets.first()
        assertEquals("wbCOIN/USDC", top.pairLabel)
        assertEquals(LiquidationTier.LIVE_STRIKE, top.tier)
        assertEquals("needs_approval", top.simulationStatus)
        assertTrue(top.partialCappedToWallet)
        assertTrue(top.onChainDetail.contains("auto-approve ready"))

        val demoted = snap.targets.last()
        assertEquals("WXRWA1/USDC", demoted.pairLabel)
        assertEquals(LiquidationTier.RADAR, demoted.tier)
        assertTrue(demoted.onChainDetail.contains("KYC/restricted"))
    }

    @Test
    fun executeLiquidationTxCompletesUsdcRoundTripViaKyberSwap() = runBlocking {
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val wbCoinAddr = "0xDEc933e2392AD908263e70A386fbF34e703Ffe8F"
        val kyberRouter = "0x6131B5fae19EA4f9D964eAc0408E4408b66337b5"
        val params = MorphoMarketParams(
            loanToken = ChainConstants.USDC_ADDRESS,
            collateralToken = wbCoinAddr,
            oracle = "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72",
            irm = "0x46415998764C29aB2a25CbeA6254116D5a9A3986",
            lltvWei = BigInteger("860000000000000000")
        )
        val borrower = "0x093FdF40f456D2208a4808F4aa2d28078284417C"
        val fullShares = BigInteger("8200000000000000000")
        val target = LiquidationTarget(
            id = "morpho:roundtrip",
            protocol = "Morpho Blue",
            marketId = "0x" + "aa".repeat(32),
            pairLabel = "wbCOIN/USDC",
            borrower = borrower,
            healthFactor = 0.9719,
            distanceToLiqPct = 0.0,
            borrowSharesRaw = fullShares,
            borrowAssetsRaw = BigInteger("10000000"),
            collateralRaw = BigInteger("150000000000000000"),
            borrowUsd = 10.00,
            collateralUsd = 14.58,
            lltvPct = 86.0,
            lifMultiplier = 1.043841,
            bonusPct = 4.3841,
            maxRepayUsd = 10.00,
            grossBonusUsd = 0.86,
            estimatedSlippageUsd = 0.0369,
            estimatedGasUsd = 0.0025,
            netProfitUsd = 0.75,
            priorityScore = 12.0,
            tier = LiquidationTier.LIVE_STRIKE,
            correlatedPair = false,
            liquidateCalldataHex = BaseLiquidatorEngine.encodeMorphoLiquidateCalldata(
                params, borrower, BigInteger.ZERO, fullShares
            ),
            marketParams = params
        )

        var usdcBal = BigInteger("10000000") // $10.00
        var wbBal = BigInteger.ZERO
        var morphoAllow = BigInteger("10000000")
        var kyberAllow = BigInteger.ZERO
        val broadcasted = mutableListOf<String>()
        val liqHash = "0x" + "1a".repeat(32)
        val kyberAppHash = "0x" + "2b".repeat(32)
        val swapHash = "0x" + "3c".repeat(32)

        val rpc = object : BaseRpcClient() {
            override suspend fun getErc20BalanceRaw(rpcUrl: String, tokenAddress: String, account: String): BigInteger =
                if (tokenAddress.equals(ChainConstants.USDC_ADDRESS, true)) usdcBal else wbBal
            override suspend fun getErc20AllowanceRaw(rpcUrl: String, tokenAddress: String, owner: String, spender: String): BigInteger =
                if (tokenAddress.equals(ChainConstants.USDC_ADDRESS, true)) morphoAllow else kyberAllow
            override suspend fun getEthBalance(rpcUrl: String, account: String): Double = 0.0005
            override suspend fun getGasPriceWei(rpcUrl: String): BigInteger = BigInteger.valueOf(5_000_000L)
            override suspend fun getMaxPriorityFeePerGas(rpcUrl: String): BigInteger = BigInteger.valueOf(1_000_000L)
            override suspend fun getTransactionCount(rpcUrl: String, address: String): BigInteger =
                BigInteger.valueOf(broadcasted.size.toLong())
            override suspend fun estimateGas(rpcUrl: String, from: String, to: String, dataHex: String, valueWei: BigInteger): BigInteger =
                BigInteger.valueOf(160_000L)
            override suspend fun ethCall(rpcUrl: String, to: String, dataHex: String, from: String?): String =
                "0x" + "0".repeat(63) + "1"

            override suspend fun sendRawTransaction(rpcUrl: String, rawTxHex: String): String {
                val h = when (broadcasted.size) {
                    0 -> {
                        // Simulate liquidate(): repays 521,740 USDC, seizes 0.0063 wbCOIN
                        usdcBal = usdcBal.subtract(BigInteger("521740"))
                        wbBal = BigInteger("6300000000000000")
                        liqHash
                    }
                    1 -> {
                        kyberAllow = wbBal
                        kyberAppHash
                    }
                    else -> {
                        // Simulate KyberSwap: swaps seized wbCOIN -> 543,000 USDC (gross delta +21,260 = +$0.02126)
                        wbBal = BigInteger.ZERO
                        usdcBal = usdcBal.add(BigInteger("11000000"))
                        swapHash
                    }
                }
                broadcasted += h
                return h
            }

            override suspend fun waitForTransactionReceipt(rpcUrl: String, txHash: String, timeoutMs: Long): JSONObject =
                JSONObject().put("status", "0x1").put("gasUsed", "0x27100").put("effectiveGasPrice", "0x4c4b40")
        }

        val kyberHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = if (url.contains("/api/v1/routes")) {
                    JSONObject().put(
                        "data",
                        JSONObject().put(
                            "routeSummary",
                            JSONObject().put("tokenIn", wbCoinAddr).put("amountOut", "11000000")
                        )
                    ).toString()
                } else {
                    JSONObject().put(
                        "data",
                        JSONObject()
                            .put("routerAddress", kyberRouter)
                            .put("data", "0xe21fd0e9" + "0".repeat(64))
                    ).toString()
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val engine = BaseLiquidatorEngine(rpcClient = rpc, httpClient = kyberHttp)
        val res = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = target,
            privateKeyHex = privHex,
            ethPriceUsd = 2000.0
        )

        assertTrue("Expected confirmed round-trip, got ${res.detail}", res.ok)
        assertEquals("confirmed", res.status)
        assertEquals(liqHash, res.txHash)
        assertEquals(swapHash, res.swapTxHash)
        assertEquals(3, broadcasted.size)
        assertEquals(10.47826, res.effectiveNetProfitUsd ?: 0.0, 0.01)
        assertTrue(res.detail.contains("swapped to +$10.4783 USDC"))
    }

    companion object {
        private const val TEST_EXECUTOR_ADDR = "0x59b4663754b90b1019e7a00fd8ad784185b313d6"
    }
}
