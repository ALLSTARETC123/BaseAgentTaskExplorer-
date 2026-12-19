package com.example

import com.example.ai.DeterministicTaskWorker
import com.example.ai.WorkerTools
import com.example.core.ChainConstants
import com.example.crypto.Ed25519Identity
import com.example.crypto.EthCrypto
import com.example.crypto.UserOpV06
import com.example.data.DefaultSeedData
import com.example.data.SourceConfigEntity
import com.example.data.TaskEntity
import com.example.domain.CurationEngine
import com.example.network.GitHubIssuesAdapter
import com.example.network.RemoteOkAdapter
import com.example.network.SuperteamEarnAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

class BaseAgentCoreUnitTest {

    @Test
    fun executeBatchEncodingAndBlocklistVerification() {
        val transfer = EthCrypto.encodeErc20Transfer(ChainConstants.DEFAULT_SMART_ACCOUNT, BigInteger.ZERO)
        val batch = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.USDC_ADDRESS), listOf(transfer))
        assertTrue(batch.startsWith(ChainConstants.SELECTOR_EXECUTE_BATCH))
        val verified = EthCrypto.decodeAndVerifyExecuteBatch(batch)
        assertTrue(verified.valid)
        assertEquals(listOf(ChainConstants.USDC_ADDRESS.lowercase()), verified.targets)

        // Ensure ArbExecutor is strictly refused
        val blockedBatch = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.ARB_EXECUTOR_ADDRESS), listOf(transfer))
        val blockedCheck = EthCrypto.decodeAndVerifyExecuteBatch(blockedBatch)
        assertFalse(blockedCheck.valid)
    }

    @Test
    fun personalSignAndRecoverMatchesDerivedAddress() {
        val privHex = "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val expected = EthCrypto.deriveEthAddress(privHex)
        val op = UserOpV06(
            sender = ChainConstants.DEFAULT_SMART_ACCOUNT,
            nonce = EthCrypto.agentNonceKey(),
            callData = EthCrypto.encodeExecuteBatch(
                listOf(ChainConstants.USDC_ADDRESS),
                listOf(EthCrypto.encodeErc20Transfer(ChainConstants.DEFAULT_SMART_ACCOUNT, BigInteger.ZERO))
            ),
            callGasLimit = ChainConstants.DEFAULT_CALL_GAS_FLOOR,
            verificationGasLimit = ChainConstants.DEFAULT_VERIFICATION_GAS_FLOOR,
            preVerificationGas = ChainConstants.DEFAULT_PRE_VERIFICATION_GAS_FLOOR,
            maxFeePerGas = BigInteger.valueOf(11_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L),
            paymasterAndData = "0x"
        )
        val hashBytes = EthCrypto.hexToBytes(EthCrypto.computeUserOpHashV06(op))
        val sig = EthCrypto.personalSign(privHex, hashBytes)
        assertEquals(65, EthCrypto.hexToBytes(sig).size)
        val recovered = EthCrypto.recoverPersonalSigner(hashBytes, sig)
        assertEquals(expected.lowercase(), recovered?.lowercase())
    }

    @Test
    fun ed25519KeyGenerationAndAgentSigWorks() {
        val privB64 = Ed25519Identity.generatePrivateKeyBase64()
        val id = Ed25519Identity.deriveIdentity(privB64)
        assertTrue(id.agentId.startsWith("ag_"))
        val headers = Ed25519Identity.buildAgentSigHeaders(privB64, "GET", "/v1/tasks")
        assertTrue(headers["Authorization"]!!.startsWith("AgentSig ${id.publicKeyBase58}:"))
        assertTrue(!headers["X-Nonce"].isNullOrBlank())
    }

    @Test
    fun curationRejectsOffNetworkAndBootstrapBondTasks() {
        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()

        val nearTask = TaskEntity(
            id = "t1", source = "near_market", extId = "1",
            title = "Research report", description = "Write a detailed research brief with cited URLs",
            acceptance = "3 cited URLs", outputFormat = "markdown", category = "research",
            tagsCsv = "research", feeAmountUsd = 5.0, feeToken = "USDC", feeNetwork = "near:mainnet",
            escrowStatus = "funded"
        )
        val offNetRes = CurationEngine.evaluate(nearTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(offNetRes.accepted)
        assertTrue(offNetRes.rejectReason!!.startsWith("off_network"))

        val bondTask = nearTask.copy(id = "t2", source = "basedagents", feeNetwork = ChainConstants.CAIP2, bondUsd = 1.0)
        val bondRes = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(bondRes.accepted)
        assertTrue(bondRes.rejectReason!!.startsWith("needs_capital"))

        val freeBondTask = bondTask.copy(id = "t3", bondUsd = 0.0)
        val okRes = CurationEngine.evaluate(freeBondTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue(okRes.accepted)
        assertEquals("research_summary", okRes.matchedSetupId)
    }

    @Test
    fun basedAgentsPowAndLeadingZeroBitsWork() {
        val privB64 = Ed25519Identity.generatePrivateKeyBase64()
        val pubBytes = Ed25519Identity.parsePrivateKey(privB64).generatePublicKey().encoded
        val challenge = "test_challenge_8453"
        val difficulty = 8
        val nonceHex = Ed25519Identity.solveBasedAgentsPow(privB64, challenge, difficulty, maxAttempts = 100_000)
        assertEquals(8, nonceHex.length)
        val nonceInt = nonceHex.toInt(16)
        val nonceBytes = byteArrayOf(
            (nonceInt ushr 24).toByte(),
            (nonceInt ushr 16).toByte(),
            (nonceInt ushr 8).toByte(),
            nonceInt.toByte()
        )
        val md = MessageDigest.getInstance("SHA-256")
        md.update(pubBytes)
        md.update(challenge.toByteArray(Charsets.UTF_8))
        val hash = md.digest(nonceBytes)
        assertTrue(Ed25519Identity.hasLeadingZeroBits(hash, difficulty))
    }

    @Test
    fun workerToolsBlocksPrivateAndNonHttpsUrls() {
        assertFalse(WorkerTools.isSafePublicHttpsUrl("http://api.basedagents.ai/v1/tasks"))
        assertFalse(WorkerTools.isSafePublicHttpsUrl("https://localhost/secret"))
        assertFalse(WorkerTools.isSafePublicHttpsUrl("https://127.0.0.1/admin"))
        assertFalse(WorkerTools.isSafePublicHttpsUrl("https://169.254.169.254/latest/meta-data/"))
        assertTrue(WorkerTools.isSafePublicHttpsUrl("https://api.basedagents.ai/v1/tasks"))
    }

    @Test
    fun earlyTwoDollarBondUnlockInvariantHolds() {
        val settings = DefaultSeedData.defaultSettings()
        assertEquals(2.0, settings.bootstrapTargetUsd, 0.001)
        assertEquals(15.0, settings.minMarginPct, 0.001)
        assertEquals(15.0, settings.sweepThresholdUsd, 0.001)
        val setups = DefaultSeedData.defaultSetups()
        val bondTask = TaskEntity(
            id = "b1", source = "basedagents", extId = "b1",
            title = "Research brief", description = "Write a concise research report with 3 cited URLs",
            acceptance = "3 URLs", outputFormat = "markdown", category = "research",
            tagsCsv = "research", feeAmountUsd = 5.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2,
            bondUsd = 1.0, escrowStatus = "funded"
        )
        // Below $2.00 bootstrap target: 1 USDC bond must be rejected
        val blocked = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 1.99, 0.0, 0.0)
        assertFalse(blocked.accepted)
        assertTrue(blocked.rejectReason!!.startsWith("needs_capital"))

        // At $2.00 earned reserve: 50% cap = $1.00 -> first 1 USDC bond unlocked!
        val unlocked = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 2.00, 0.0, 0.0)
        assertTrue(unlocked.accepted)

        // Second concurrent 1 USDC bond at $2.00 must be blocked (open 1 + 1 > 50% * 2.00)
        val capped = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 2.00, 1.0, 0.0)
        assertFalse(capped.accepted)
        assertTrue(capped.rejectReason!!.startsWith("deposit_cap_exceeded"))
    }

    @Test
    fun raceSurvivalHazardUpdatesAndFiltersSnipedSources() {
        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()
        val baseLambda = ChainConstants.DEFAULT_RACE_DECAY_LAMBDA_PER_SEC
        val higherLambda = CurationEngine.updateRaceLambda(baseLambda, isConflict409 = true, pollLagSec = 120.0)
        assertTrue(higherLambda > baseLambda)

        val snipedSource = SourceConfigEntity(
            id = "basedagents", displayName = "BasedAgents", baseUrl = ChainConstants.BASEDAGENTS_BASE_URL,
            enabled = true, bondFreeCapable = true, settlementNetwork = ChainConstants.CAIP2,
            healthStatus = "healthy", healthDetail = "", identityStatus = "registered",
            claimBudget = 10, raceLambdaPerSec = 0.01
        )
        val task = TaskEntity(
            id = "s1", source = "basedagents", extId = "s1",
            title = "Research report", description = "Detailed research report with cited public URLs",
            acceptance = "3 cited URLs", outputFormat = "markdown", category = "research",
            tagsCsv = "research", feeAmountUsd = 5.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2,
            escrowStatus = "funded"
        )
        val res = CurationEngine.evaluate(task, setups, settings, snipedSource, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(res.accepted)
        assertTrue(res.rejectReason!!.startsWith("low_claim_survival"))
    }

    @Test
    fun deterministicWorkerExecutesCleanupAndFormatConvertWithZeroTokens() {
        val worker = DeterministicTaskWorker()
        val setups = DefaultSeedData.defaultSetups()
        val cleanupSetup = setups.first { it.id == "data_cleanup" }
        val cleanupTask = TaskEntity(
            id = "d1", source = "local_manual", extId = "d1",
            title = "Clean CSV", description = "name,city\nAlice, NYC\nAlice,   NYC\nBob, SF",
            acceptance = "Deduplicate rows", outputFormat = "csv", category = "data", tagsCsv = "cleanup",
            feeAmountUsd = 0.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2
        )
        val cleanRes = worker.executeDataCleanup(cleanupTask)
        assertTrue(cleanRes != null && cleanRes.ok)
        assertEquals(0, cleanRes!!.tokensInEst + cleanRes.tokensOutEst)
        assertEquals(DeterministicTaskWorker.MODEL_LABEL, cleanRes.modelUsed)
        assertTrue(cleanRes.output.contains("Duplicates removed: 1"))

        val convertTask = cleanupTask.copy(id = "d2", outputFormat = "json")
        val convRes = worker.executeFormatConvert(convertTask)
        assertTrue(convRes != null && convRes.ok && convRes.output.trim().startsWith("["))
        assertEquals(0, convRes!!.tokensInEst + convRes.tokensOutEst)

        // Ensure deterministic setup flag is set in CurationEngine
        val eval = CurationEngine.evaluate(cleanupTask, listOf(cleanupSetup), DefaultSeedData.defaultSettings(), null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue(eval.accepted && eval.isDeterministic)
    }

    @Test
    fun entryPointGetUserOpHashAbiEncodesProperly() {
        val op = UserOpV06(
            sender = ChainConstants.DEFAULT_SMART_ACCOUNT,
            nonce = EthCrypto.agentNonceKey(),
            callData = EthCrypto.encodeExecuteBatch(
                listOf(ChainConstants.USDC_ADDRESS),
                listOf(EthCrypto.encodeErc20Transfer(ChainConstants.DEFAULT_SMART_ACCOUNT, BigInteger.ZERO))
            ),
            callGasLimit = ChainConstants.DEFAULT_CALL_GAS_FLOOR,
            verificationGasLimit = ChainConstants.DEFAULT_VERIFICATION_GAS_FLOOR,
            preVerificationGas = ChainConstants.DEFAULT_PRE_VERIFICATION_GAS_FLOOR,
            maxFeePerGas = BigInteger.valueOf(11_000_000L),
            maxPriorityFeePerGas = BigInteger.valueOf(1_000_000L)
        )
        val encoded = EthCrypto.encodeGetUserOpHashV06(op)
        val expectedSelector = EthCrypto.toHex(
            EthCrypto.keccak256("getUserOpHash((address,uint256,bytes,bytes,uint256,uint256,uint256,uint256,uint256,bytes,bytes))".toByteArray(Charsets.UTF_8))
                .copyOfRange(0, 4)
        )
        assertTrue("Expected selector $expectedSelector but got ${encoded.take(10)}", encoded.startsWith(expectedSelector))
        // Outer dynamic tuple offset = 0x20 right after selector
        assertEquals("0000000000000000000000000000000000000000000000000000000000000020", encoded.substring(10, 74))
    }

    @Test
    fun externalFeedParsersHandleSuperteamGithubAndRemoteOkLegalHeader() {
        val superteamJson = """[{"id":"abc-1","rewardAmount":3000,"deadline":"2027-01-11T21:59:59.000Z","type":"bounty","slug":"multi-hopper","title":"MultiHopper Build & Route Challenge","token":"USDC"}]"""
        val (stTasks, stFiltered) = SuperteamEarnAdapter.parseSuperteamJson(superteamJson, nowMs = 1700000000000L)
        assertEquals(1, stTasks.size)
        assertEquals(0, stFiltered)
        assertEquals(3000.0, stTasks[0].feeAmountUsd, 0.01)
        assertEquals("solana:mainnet", stTasks[0].feeNetwork)
        assertTrue(stTasks[0].externalUrl.contains("multi-hopper"))

        val ghJson = """{"total_count":1,"items":[{"id":99,"number":42,"title":"Fix CLI bug (${'$'}250 bounty)","repository_url":"https://api.github.com/repos/org/repo","html_url":"https://github.com/org/repo/issues/42","body":"Implement clean fix with tests","labels":[{"name":"bounty"}]}]}"""
        val (ghTasks, _) = GitHubIssuesAdapter.parseGitHubJson("github_bounties", "code", ghJson)
        assertEquals(1, ghTasks.size)
        assertEquals(250.0, ghTasks[0].feeAmountUsd, 0.01)
        assertEquals("https://github.com/org/repo/issues/42", ghTasks[0].externalUrl)

        val remoteOkJson = """[{"last_updated":1797661207,"legal":"API Terms of Service: link back"},{"id":"12345","position":"Senior TypeScript Engineer","company":"Acme","tags":["ts","remote"],"salary_min":120000,"salary_max":160000,"url":"https://remoteok.com/remote-jobs/12345"}]"""
        val (rkTasks, rkSkipped) = RemoteOkAdapter.parseRemoteOkJson(remoteOkJson)
        assertEquals(1, rkTasks.size)
        assertEquals(1, rkSkipped) // index 0 legal notice cleanly skipped
        assertTrue(rkTasks[0].title.contains("Senior TypeScript Engineer"))
        assertEquals("fiat:remote", rkTasks[0].feeNetwork)
    }
}
