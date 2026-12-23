package com.example

import com.example.core.ChainConstants
import com.example.crypto.EthCrypto
import com.example.domain.BaseLiquidatorEngine
import com.example.domain.LiquidationTier
import com.example.domain.MorphoMarketParams
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.math.BigInteger

@RunWith(RobolectricTestRunner::class)
class BaseLiquidatorUnitTest {

    private fun morphoItem(
        marketId: String = "0x" + "11".repeat(32),
        user: String = "0x10c53e75fE7A7E6bF58a9e68B6a30Fcc7D4e6e2c",
        hf: Double = 1.0014,
        borrowUsd: Double? = 27314.67,
        collateralUsd: Double? = 28317.94,
        colSymbol: String = "wstETH",
        loanSymbol: String = "WETH",
        lltvWei: String = "945000000000000000",
        borrowShares: String = "1000000000000000000"
    ): JSONObject {
        val state = JSONObject()
            .put("borrowAssets", "10000000000000000000")
            .put("borrowShares", borrowShares)
            .put("collateral", "8500000000000000000")
        if (borrowUsd != null) state.put("borrowAssetsUsd", borrowUsd)
        if (collateralUsd != null) state.put("collateralUsd", collateralUsd)

        val market = JSONObject()
            .put("marketId", marketId)
            .put("lltv", lltvWei)
            .put("irmAddress", "0x46415998764C29aB2a25CbeA6254116D5a9A3986")
            .put("oracle", JSONObject().put("address", "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72"))
            .put("loanAsset", JSONObject().put("address", ChainConstants.WETH_ADDRESS_BASE).put("symbol", loanSymbol).put("decimals", 18))
            .put("collateralAsset", JSONObject().put("address", "0xc1CBa3fCea344f92D9239c08C0568f6F2F0ee452").put("symbol", colSymbol).put("decimals", 18))

        return JSONObject()
            .put("healthFactor", hf)
            .put("user", JSONObject().put("address", user))
            .put("market", market)
            .put("state", state)
    }

    @Test
    fun rejectsZombieBadDebtUnpricedAndDustPositions() {
        // Underwater zombie bad debt observed live on Morpho Blue Base
        val zombie = morphoItem(hf = 0.000001, borrowUsd = 15.02, collateralUsd = 0.00000025)
        assertNull(BaseLiquidatorEngine.evaluateMorphoPosition(zombie, 1L, 0.01))

        // Unpriced / fake token market with null USD values
        val unpriced = morphoItem(hf = 0.90, borrowUsd = null, collateralUsd = null)
        assertNull(BaseLiquidatorEngine.evaluateMorphoPosition(unpriced, 1L, 0.01))

        // Dust below minimum Base L2 borrow threshold ($1.00)
        val dust = morphoItem(hf = 0.98, borrowUsd = 0.50, collateralUsd = 0.60)
        assertNull(BaseLiquidatorEngine.evaluateMorphoPosition(dust, 1L, 0.01))

        // Insolvent position even above minBorrowUsd
        val insolvent = morphoItem(hf = 0.95, borrowUsd = 500.0, collateralUsd = 500.5)
        assertNull(BaseLiquidatorEngine.evaluateMorphoPosition(insolvent, 1L, 0.01))

        // Malformed non-32-byte marketId (must never pass evaluation)
        val badMarketId = morphoItem(marketId = "0x6aa81f51dfc9" + "0".repeat(54), hf = 0.99, borrowUsd = 1000.0, collateralUsd = 1100.0)
        assertNull(BaseLiquidatorEngine.evaluateMorphoPosition(badMarketId, 1L, 0.01))
    }

    @Test
    fun computesExactMorphoLifCurveAndCap() {
        // LLTV = 0.86 => 1 / (1 - 0.3 * 0.14) = 1 / 0.958 = 1.0438413...
        assertEquals(1.04384, BaseLiquidatorEngine.computeMorphoLif(0.86), 0.0002)
        // LLTV = 0.945 => 1 / (1 - 0.3 * 0.055) = 1 / 0.9835 = 1.0167768...
        assertEquals(1.01678, BaseLiquidatorEngine.computeMorphoLif(0.945), 0.0002)
        // LLTV = 0.50 => capped at 1.15
        assertEquals(1.15, BaseLiquidatorEngine.computeMorphoLif(0.50), 0.000001)
    }

    @Test
    fun evaluatesCorrelatedArmedWatchAndLiveStrikeTargets() {
        val armed = BaseLiquidatorEngine.evaluateMorphoPosition(
            item = morphoItem(
                hf = 1.0014,
                borrowUsd = 27314.67,
                collateralUsd = 28317.94,
                colSymbol = "wstETH",
                loanSymbol = "WETH",
                lltvWei = "965000000000000000"
            ),
            blockNumber = 24_000_000L,
            estimatedGasUsd = 0.015
        )
        assertNotNull(armed)
        assertEquals(LiquidationTier.ARMED_WATCH, armed!!.tier)
        assertTrue(armed.correlatedPair)
        assertTrue("Expected positive net EV on correlated wstETH/WETH position, got ${armed.netProfitUsd}", armed.netProfitUsd > 200.0)
        assertTrue(armed.liquidateCalldataHex.startsWith("0x"))

        // Real sub-$25 Base L2 strike (low Base gas makes $8-$12 positions profitable)
        val microStrike = BaseLiquidatorEngine.evaluateMorphoPosition(
            item = morphoItem(
                hf = 0.9719,
                borrowUsd = 8.20,
                collateralUsd = 9.58,
                colSymbol = "wbCOIN",
                loanSymbol = "USDC",
                lltvWei = "860000000000000000"
            ),
            blockNumber = 24_000_000L,
            estimatedGasUsd = 0.007
        )
        assertNotNull(microStrike)
        assertEquals(LiquidationTier.LIVE_STRIKE, microStrike!!.tier)
        assertTrue(microStrike.netProfitUsd > 0.25)

        val strike = BaseLiquidatorEngine.evaluateMorphoPosition(
            item = morphoItem(
                hf = 0.994,
                borrowUsd = 1500.0,
                collateralUsd = 1600.0,
                colSymbol = "WETH",
                loanSymbol = "USDC",
                lltvWei = "860000000000000000"
            ),
            blockNumber = 24_000_000L,
            estimatedGasUsd = 0.015
        )
        assertNotNull(strike)
        assertEquals(LiquidationTier.LIVE_STRIKE, strike!!.tier)
        assertTrue(!strike.correlatedPair)
        assertTrue(strike.netProfitUsd > 50.0)
    }

    @Test
    fun encodesValidMorphoPositionAndLiquidateCalldata() {
        val marketId = "0x" + "ab".repeat(32)
        val borrower = "0x10c53e75fE7A7E6bF58a9e68B6a30Fcc7D4e6e2c"
        val posCall = BaseLiquidatorEngine.encodeMorphoPositionCalldata(marketId, borrower)
        val posBytes = EthCrypto.hexToBytes(posCall)
        assertEquals(4 + 64, posBytes.size)
        assertEquals(
            EthCrypto.toHex(BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION),
            EthCrypto.toHex(posBytes.copyOfRange(0, 4))
        )

        val params = MorphoMarketParams(
            loanToken = ChainConstants.WETH_ADDRESS_BASE,
            collateralToken = "0xc1CBa3fCea344f92D9239c08C0568f6F2F0ee452",
            oracle = "0x2a01EB9496094dA03c4E364Def50f5aD1280AD72",
            irm = "0x46415998764C29aB2a25CbeA6254116D5a9A3986",
            lltvWei = BigInteger("965000000000000000")
        )
        val liqCall = BaseLiquidatorEngine.encodeMorphoLiquidateCalldata(
            params = params,
            borrower = borrower,
            seizedAssets = BigInteger.ZERO,
            repaidShares = BigInteger("123456789"),
            callbackData = ByteArray(0)
        )
        val liqBytes = EthCrypto.hexToBytes(liqCall)
        // 4-byte selector + 9 head words (288 bytes) + 1 dynamic bytes length word (32 bytes) = 324 bytes
        assertEquals(4 + 10 * 32, liqBytes.size)
        assertEquals(
            EthCrypto.toHex(BaseLiquidatorEngine.SELECTOR_MORPHO_LIQUIDATE),
            EthCrypto.toHex(liqBytes.copyOfRange(0, 4))
        )
        // Word 8 (byte offset 4 + 8*32 = 260) must be dynamic bytes offset = 0x120 (288)
        val offsetWord = BigInteger(1, liqBytes.copyOfRange(4 + 8 * 32, 4 + 9 * 32))
        assertEquals(BigInteger.valueOf(288L), offsetWord)
        // Word 9 (length) must be 0
        val lenWord = BigInteger(1, liqBytes.copyOfRange(4 + 9 * 32, 4 + 10 * 32))
        assertEquals(BigInteger.ZERO, lenWord)
    }

    @Test
    fun verifiesRlpAndEip1559Signing() {
        // RLP canonical single byte & empty byte string
        assertEquals("0x80", EthCrypto.toHex(EthCrypto.rlpEncodeBytes(ByteArray(0))))
        assertEquals("0x00", EthCrypto.toHex(EthCrypto.rlpEncodeBytes(byteArrayOf(0x00))))
        assertEquals("0x7f", EthCrypto.toHex(EthCrypto.rlpEncodeBytes(byteArrayOf(0x7f))))
        assertEquals("0x8180", EthCrypto.toHex(EthCrypto.rlpEncodeBytes(byteArrayOf(0x80.toByte()))))

        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val expectedSender = EthCrypto.deriveEthAddress(privHex)
        val signed = EthCrypto.signEip1559Tx(
            chainId = ChainConstants.CHAIN_ID,
            nonce = BigInteger.valueOf(7L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(25_000_000L),
            gasLimit = BigInteger.valueOf(320_000L),
            toAddress = ChainConstants.MORPHO_BLUE_BASE,
            valueWei = BigInteger.ZERO,
            dataBytes = BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION,
            privateKeyHex = privHex
        )
        assertTrue(signed.rawTxHex.startsWith("0x02"))
        assertTrue(signed.yParity in 0..1)
        assertEquals(expectedSender.lowercase(), signed.senderAddress.lowercase())
        assertEquals(
            EthCrypto.toHex(EthCrypto.keccak256(EthCrypto.hexToBytes(signed.rawTxHex))),
            signed.txHashHex
        )
        // Deterministic RFC6979: signing same tx twice produces identical rawTxHex & txHashHex
        val signedAgain = EthCrypto.signEip1559Tx(
            chainId = ChainConstants.CHAIN_ID,
            nonce = BigInteger.valueOf(7L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            maxFeePerGas = BigInteger.valueOf(25_000_000L),
            gasLimit = BigInteger.valueOf(320_000L),
            toAddress = ChainConstants.MORPHO_BLUE_BASE,
            valueWei = BigInteger.ZERO,
            dataBytes = BaseLiquidatorEngine.SELECTOR_MORPHO_POSITION,
            privateKeyHex = privHex
        )
        assertEquals(signed.rawTxHex, signedAgain.rawTxHex)
        assertEquals(signed.txHashHex, signedAgain.txHashHex)
    }

    @Test
    fun blocksHealthyAndUnprofitableExecutionAtZeroGas() = kotlinx.coroutines.runBlocking {
        val engine = BaseLiquidatorEngine()
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()

        val healthyTarget = BaseLiquidatorEngine.evaluateMorphoPosition(
            item = morphoItem(hf = 1.0014, borrowUsd = 27314.67, collateralUsd = 28317.94),
            blockNumber = 24_000_000L,
            estimatedGasUsd = 0.015
        )!!
        val resHealthy = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = healthyTarget,
            privateKeyHex = privHex
        )
        assertTrue(!resHealthy.ok)
        assertEquals("blocked", resHealthy.status)
        assertTrue(resHealthy.detail.contains("$0 gas"))

        val tinyProfitTarget = healthyTarget.copy(healthFactor = 0.99, netProfitUsd = 0.01)
        val resTiny = engine.executeLiquidationTx(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            target = tinyProfitTarget,
            privateKeyHex = privHex,
            minNetProfitUsd = 0.05
        )
        assertTrue(!resTiny.ok)
        assertEquals("blocked", resTiny.status)
        assertTrue(resTiny.detail.contains("$0 gas"))
    }

    @Test
    fun verifiesCrossDexPreFlightSolvencyAndDustFloor() {
        val router = com.example.domain.CrossDexArbitrageRouter()

        // Exact reproduction of user's negative PnL loss on 0.51 USDC liquidation:
        // Quoted out: 0.4938 USDC, Repay debt: 0.5100 USDC, Gas: 0.0056 USD
        val lossCheck = router.verifyPreFlightProfitSolvency(
            repayDebtUsdc = 0.5100,
            quotedUsdcOut = 0.4938,
            estimatedGasCostUsd = 0.0056,
            minNetProfitUsd = 0.50
        )
        assertTrue(!lossCheck.isProfitable)
        assertTrue(lossCheck.netPnL < 0.0)
        assertTrue(lossCheck.detail.contains("UNPROFITABLE"))

        // Below 0.50 USD profit threshold check:
        val subFloorCheck = router.verifyPreFlightProfitSolvency(
            repayDebtUsdc = 20.0,
            quotedUsdcOut = 20.30,
            estimatedGasCostUsd = 0.01,
            minNetProfitUsd = 0.50
        )
        assertTrue(!subFloorCheck.isProfitable)
        assertTrue(subFloorCheck.detail.contains("BELOW MIN PROFIT"))

        // Genuine profitable trade clearing $0.50 floor:
        val profitCheck = router.verifyPreFlightProfitSolvency(
            repayDebtUsdc = 200.0,
            quotedUsdcOut = 208.50,
            estimatedGasCostUsd = 0.02,
            minNetProfitUsd = 0.50
        )
        assertTrue(profitCheck.isProfitable)
        assertTrue(profitCheck.netPnL > 8.0)
        assertTrue(profitCheck.detail.contains("PROFITABLE"))
    }

    @Test
    fun detectsMultiProtocolPullOraclesAndEncodesHermesCalldata() {
        val coordinator = com.example.domain.OracleUpdateCoordinator()

        // Pyth Base Contract detection
        val pyth = coordinator.detectOracleType(com.example.domain.OracleUpdateCoordinator.PYTH_BASE_CONTRACT, "Pyth Oracle")
        assertEquals(com.example.domain.OracleType.PYTH_HERMES, pyth)
        assertTrue(pyth.isPullOracle)

        // Chronicle Scribe detection
        val chronicle = coordinator.detectOracleType("0x0D279e6Da432167d4E95f7D70A8875560b7d3f82", "Chronicle Scribe")
        assertEquals(com.example.domain.OracleType.CHRONICLE_SCRIBE, chronicle)
        assertTrue(chronicle.isPullOracle)

        // Chainlink Data Streams detection
        val streams = coordinator.detectOracleType("0x78Ec95c026D74e929bF390885141d5E19A6b29f7", "Data Streams Verifier")
        assertEquals(com.example.domain.OracleType.CHAINLINK_DATA_STREAMS, streams)
        assertTrue(streams.isPullOracle)

        // Standard Push Oracle
        val push = coordinator.detectOracleType("0x1234567890123456789012345678901234567890", "AggregatorV3")
        assertEquals(com.example.domain.OracleType.CHAINLINK_PUSH, push)
        assertTrue(!push.isPullOracle)

        // Canonical Pyth updatePriceFeeds(bytes[]) encoding
        val dummyPayload = "abcdef1234567890"
        val encoded = coordinator.encodePythUpdatePriceFeeds(listOf(dummyPayload))
        assertTrue(encoded.startsWith("0x24865149")) // selector
        assertTrue(encoded.length > 10)

        // Multicall atomic bundling
        val (targets, calldatas) = coordinator.bundleOracleUpdateWithLiquidation(
            oracleUpdate = com.example.domain.OracleUpdatePayload(
                oracleType = com.example.domain.OracleType.PYTH_HERMES,
                feedIdHex = "0xfeed",
                priceServiceUrl = "https://hermes.pyth.network",
                targetOracleAddress = com.example.domain.OracleUpdateCoordinator.PYTH_BASE_CONTRACT,
                updateCalldataHex = encoded
            ),
            liquidationTargetAddress = ChainConstants.MORPHO_BLUE_BASE,
            liquidationCalldataHex = "0x1234"
        )
        assertEquals(2, targets.size)
        assertEquals(com.example.domain.OracleUpdateCoordinator.PYTH_BASE_CONTRACT, targets[0])
        assertEquals(ChainConstants.MORPHO_BLUE_BASE, targets[1])
        assertEquals(encoded, calldatas[0])
        assertEquals("0x1234", calldatas[1])
    }

    @Test
    fun verifiesVaultHarvestProtocolsAndBounties() {
        val verifiedVaults = com.example.domain.VaultHarvestScanner.VERIFIED_BASE_VAULTS
        assertTrue(verifiedVaults.isNotEmpty())
        assertTrue(verifiedVaults.any { it.first == com.example.domain.VaultProtocol.BEEFY_FINANCE })
        assertTrue(verifiedVaults.any { it.first == com.example.domain.VaultProtocol.YEARN_V3 })
        assertTrue(verifiedVaults.any { it.first == com.example.domain.VaultProtocol.MOONWELL })
        assertTrue(verifiedVaults.any { it.first == com.example.domain.VaultProtocol.SEAMLESS })

        // Check caller bounty ranges (0.5%–2%)
        for (protocol in com.example.domain.VaultProtocol.values()) {
            assertTrue(protocol.callerBountyPct in 0.5..2.0)
        }
    }
}
