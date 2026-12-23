package com.example

import com.example.ai.DeterministicTaskWorker
import com.example.ai.WorkerTools
import com.example.core.ChainConstants
import com.example.core.VaultSecret
import com.example.crypto.Ed25519Identity
import com.example.crypto.EthCrypto
import com.example.crypto.PassphraseCrypto
import com.example.crypto.UserOpV06
import com.example.data.DefaultSeedData
import com.example.data.SourceConfigEntity
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.CurationEngine
import com.example.network.BasedAgentsAdapter
import com.example.network.Erc8128Signer
import com.example.network.ExecutionMarketAdapter
import com.example.network.GitHubIssuesAdapter
import com.example.network.MoltJobsAdapter
import com.example.network.OpireRewardsAdapter
import com.example.network.OwockibotAdapter
import com.example.network.SuperteamEarnAdapter
import com.example.network.TaskmarketAdapter
import com.example.ui.components.extractGithubRepoUrl
import com.example.ui.components.resolveSubmissionLinks
import com.example.ui.components.suggestedOutputFileSpec
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.MessageDigest

class BaseAgentCoreUnitTest {

    private val testSender = "0x1111111111111111111111111111111111111111"

    @Test
    fun executeBatchEncodingAllowsOperatorTarget() {
        val transfer = EthCrypto.encodeErc20Transfer(testSender, BigInteger.ZERO)
        val batch = EthCrypto.encodeExecuteBatch(listOf(ChainConstants.USDC_ADDRESS), listOf(transfer))
        assertTrue(batch.startsWith(ChainConstants.SELECTOR_EXECUTE_BATCH))
        val verified = EthCrypto.decodeAndVerifyExecuteBatch(batch)
        assertTrue(verified.valid)
        assertEquals(listOf(ChainConstants.USDC_ADDRESS.lowercase()), verified.targets)

        // Previously blocked ArbExecutor target is no longer hardcoded-blocked
        val prevBlocked = "0x59b4663754b90b1019e7a00fd8ad784185b313d6"
        val allowedBatch = EthCrypto.encodeExecuteBatch(listOf(prevBlocked), listOf(transfer))
        val allowedCheck = EthCrypto.decodeAndVerifyExecuteBatch(allowedBatch)
        assertTrue(allowedCheck.valid)
        assertEquals(listOf(prevBlocked), allowedCheck.targets)
    }

    @Test
    fun generateSystemWalletKeyDerivesValidAddress() {
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val addr = EthCrypto.deriveEthAddress(privHex)
        assertTrue(ChainConstants.isValidEthAddress(addr))
    }

    @Test
    fun passphraseCryptoRoundTripAndWrongPassphraseFails() {
        val secret = "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val blob = PassphraseCrypto.encrypt(secret, "strong-passphrase", iterations = 50_000)
        assertFalse(blob.ciphertextB64.contains("012345"))
        assertEquals(secret, PassphraseCrypto.decrypt(blob, "strong-passphrase"))
        assertEquals(secret, PassphraseCrypto.decryptFlexible(blob, "strong-passphrase "))
        var failed = false
        try {
            PassphraseCrypto.decrypt(blob, "wrong-passphrase")
        } catch (_: Exception) {
            failed = true
        }
        assertTrue("Decrypting with wrong passphrase must fail", failed)
        var flexFailed = false
        try {
            PassphraseCrypto.decryptFlexible(blob, "wrong-passphrase ")
        } catch (_: javax.crypto.AEADBadTagException) {
            flexFailed = true
        }
        assertTrue("decryptFlexible must still reject wrong passphrase", flexFailed)
    }

    @Test
    fun personalSignAndRecoverMatchesDerivedAddress() {
        val privHex = "0x0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val expected = EthCrypto.deriveEthAddress(privHex)
        val op = UserOpV06(
            sender = testSender,
            nonce = EthCrypto.agentNonceKey(),
            callData = EthCrypto.encodeExecuteBatch(
                listOf(ChainConstants.USDC_ADDRESS),
                listOf(EthCrypto.encodeErc20Transfer(testSender, BigInteger.ZERO))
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
    fun ed25519ParsesFlexibleKeyFormats() {
        val privB64 = Ed25519Identity.generatePrivateKeyBase64()
        val expected = Ed25519Identity.deriveIdentity(privB64)
        // URL-safe, unpadded, quoted, and with literal escaped newline
        val messy = "\"${privB64.replace('+', '-').replace('/', '_').trimEnd('=')}\\n\""
        assertEquals(expected.agentId, Ed25519Identity.deriveIdentity(messy).agentId)
        // Base58 raw 32-byte key
        val rawSeed = org.bouncycastle.util.encoders.Base64.decode(privB64)
        val b58Seed = Ed25519Identity.encodeBase58(rawSeed)
        assertEquals(expected.agentId, Ed25519Identity.deriveIdentity(b58Seed).agentId)
    }

    @Test
    fun hexToBytesToleratesWhitespaceAndQuotes() {
        val raw = " \"0x01 23\n4567\" "
        val decoded = EthCrypto.hexToBytes(raw)
        assertEquals(4, decoded.size)
        assertEquals("0x01234567", EthCrypto.toHex(decoded))
    }

    @Test
    fun curationAcceptsBondAndUnfundedTasksWithoutCapitalGates() {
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

        val bondTask = nearTask.copy(
            id = "t2", source = "basedagents", feeNetwork = ChainConstants.CAIP2,
            bondUsd = 10.0, escrowStatus = "unfunded"
        )
        val bondRes = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue("Capital/bond/escrow gates must be removed", bondRes.accepted)
        assertEquals("research_summary", bondRes.matchedSetupId)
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
    fun bondCapsAndPassiveMarginGatesAreRemoved() {
        val settings = DefaultSeedData.defaultSettings().copy(mode = "passive", highThresholdUsd = 50.0)
        val setups = DefaultSeedData.defaultSetups()
        val bondTask = TaskEntity(
            id = "b1", source = "basedagents", extId = "b1",
            title = "Small brief", description = "x",
            acceptance = "", outputFormat = "markdown", category = "misc",
            tagsCsv = "", feeAmountUsd = 0.50, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2,
            bondUsd = 5.0, escrowStatus = "unfunded", posterDisputes = 5
        )
        val res = CurationEngine.evaluate(bondTask, setups, settings, null, null, emptySet(), 0.0, 100.0, 0.0)
        assertTrue("Task must queue without bond, cap, margin, passive, or acceptance gates", res.accepted)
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
        val resSniped = CurationEngine.evaluate(task, setups, settings, snipedSource, null, emptySet(), 0.0, 0.0, 0.0)
        val cleanSource = snipedSource.copy(raceLambdaPerSec = 0.0005)
        val resClean = CurationEngine.evaluate(task, setups, settings, cleanSource, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue(resSniped.accepted)
        assertTrue(resClean.accepted)
        assertTrue("Clean source must outrank high-contention source", resClean.score > resSniped.score)
        assertTrue("High-contention survivalProb must reflect decay", resSniped.survivalProb < resClean.survivalProb)
    }

    @Test
    fun deterministicWorkerExecutesCleanupAndFormatConvertWithZeroTokens() {
        val worker = DeterministicTaskWorker()
        val setups = DefaultSeedData.defaultSetups()
        val cleanupSetup = setups.first { it.id == "data_cleanup" }
        val cleanupTask = TaskEntity(
            id = "d1", source = "basedagents", extId = "d1",
            title = "Clean CSV", description = "name,city\nAlice, NYC\nAlice,   NYC\nBob, SF",
            acceptance = "Deduplicate rows", outputFormat = "csv", category = "data", tagsCsv = "cleanup",
            feeAmountUsd = 1.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2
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
            sender = testSender,
            nonce = EthCrypto.agentNonceKey(),
            callData = EthCrypto.encodeExecuteBatch(
                listOf(ChainConstants.USDC_ADDRESS),
                listOf(EthCrypto.encodeErc20Transfer(testSender, BigInteger.ZERO))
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
        val superteamJson = """[
            {"id":"abc-1","rewardAmount":150,"deadline":"2027-01-11T21:59:59.000Z","type":"bounty","slug":"quick-summary","title":"Quick Protocol Brief","token":"USDC"},
            {"id":"abc-big","rewardAmount":3000,"deadline":"2027-01-11T21:59:59.000Z","type":"bounty","slug":"multi-hopper","title":"MultiHopper Build","token":"USDC"}
        ]"""
        val (stTasks, stFiltered) = SuperteamEarnAdapter.parseSuperteamJson(superteamJson, nowMs = 1700000000000L)
        assertEquals(1, stTasks.size)
        assertEquals(1, stFiltered) // $3000 out of range filtered
        assertEquals(150.0, stTasks[0].feeAmountUsd, 0.01)
        assertEquals("solana:mainnet", stTasks[0].feeNetwork)
        assertTrue(stTasks[0].externalUrl.contains("quick-summary"))

        val ghJson = """{"total_count":6,"items":[
            {"id":99,"number":42,"title":"Fix CLI bug (${'$'}100 bounty)","repository_url":"https://api.github.com/repos/org/repo","html_url":"https://github.com/org/repo/issues/42","body":"Implement clean fix with tests","labels":[{"name":"bounty"}]},
            {"id":100,"number":43,"title":"Large overhaul (${'$'}3000 bounty)","repository_url":"https://api.github.com/repos/org/repo","html_url":"https://github.com/org/repo/issues/43","body":"Big rewrite","labels":[{"name":"bounty"}]},
            {"id":101,"number":44,"title":"Spam issue","repository_url":"https://api.github.com/repos/x/bounty-plaza","html_url":"https://github.com/x/bounty-plaza/issues/44","body":"[Bounty Claim] for 50 USDC","labels":[]},
            {"id":102,"number":45,"title":"RTC tokens (${'$'}0 / 20 RTC)","repository_url":"https://api.github.com/repos/org/repo","html_url":"https://github.com/org/repo/issues/45","body":"Pays 20 RTC only","labels":[{"name":"bounty"}]},
            {"id":103,"number":46,"title":"Add WearOS app support (${'$'}100)","repository_url":"https://api.github.com/repos/org/repo","html_url":"https://github.com/org/repo/issues/46","body":"Full WearOS app with biometrics","labels":[{"name":"bounty"}]},
            {"id":104,"number":47,"title":"🎯 Bounty Alert: 16 New Opportunities found (${'$'}50)","repository_url":"https://api.github.com/repos/dev-kp-eloper/BountyScout","html_url":"https://github.com/dev-kp-eloper/BountyScout/issues/47","body":"Digest","labels":[{"name":"bounty"}]}
        ]}"""
        val (ghTasks, ghSkipped) = GitHubIssuesAdapter.parseGitHubJson("github_bounties", "code", ghJson)
        assertEquals(1, ghTasks.size)
        assertEquals(5, ghSkipped)
        assertEquals(100.0, ghTasks[0].feeAmountUsd, 0.01)
        assertEquals("https://github.com/org/repo/issues/42", ghTasks[0].externalUrl)

        val opireJson = """[
            {"id":"op-1","title":"Pre-pay check x402 endpoint","url":"https://github.com/agent402-dev/agent402-toolkit/issues/2","pendingPrice":{"value":10000,"unit":"USD_CENT"},"programmingLanguages":["TypeScript"],"organization":{"name":"agent402-dev"},"project":{"name":"agent402-toolkit"},"claimerUsers":[]},
            {"id":"op-big","title":"Too big","url":"https://github.com/org/repo/issues/99","pendingPrice":{"value":300000,"unit":"USD_CENT"},"claimerUsers":[]}
        ]"""
        val (opTasks, opSkipped) = OpireRewardsAdapter.parseOpireJson(opireJson)
        assertEquals(1, opTasks.size)
        assertEquals(1, opSkipped) // $3000 out of $20-$2500 range filtered
        assertEquals(100.0, opTasks[0].feeAmountUsd, 0.01)
        assertEquals("external:github", opTasks[0].feeNetwork)
        assertEquals("https://github.com/agent402-dev/agent402-toolkit/issues/2", opTasks[0].externalUrl)
    }

    @Test
    fun curationRejectsZeroFeeAboveCapAndDockerRuntimeTraps() {
        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()

        val zeroTask = TaskEntity(
            id = "z1", source = "basedagents", extId = "z1",
            title = "Free rebate test", description = "Short description",
            acceptance = "", outputFormat = "markdown", category = "research",
            tagsCsv = "", feeAmountUsd = 0.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2
        )
        val zeroRes = CurationEngine.evaluate(zeroTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(zeroRes.accepted)
        assertTrue(zeroRes.rejectReason!!.startsWith("below_min_payout"))

        val overCapTask = zeroTask.copy(id = "z2", extId = "z2", feeAmountUsd = 300.0)
        val overRes = CurationEngine.evaluate(overCapTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(overRes.accepted)
        assertTrue(overRes.rejectReason!!.startsWith("above_auto_payout_cap"))

        val dockerTask = zeroTask.copy(
            id = "z3", extId = "z3", feeAmountUsd = 0.25,
            description = "Run docker run ghcr.io/example/sentinel:latest continuously for two utc days"
        )
        val dockerRes = CurationEngine.evaluate(dockerTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(dockerRes.accepted)
        assertTrue(dockerRes.rejectReason!!.startsWith("requires_external_runtime"))

        val longTaskmarketBrief = zeroTask.copy(
            id = "tm_long", source = "taskmarket", extId = "tm_long",
            title = "Mycelium vs The Competition",
            description = "Write a 400-700 word Solana DeFi comparison. ".repeat(85),
            feeAmountUsd = 6.0
        )
        val tmRes = CurationEngine.evaluate(longTaskmarketBrief, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue("Valid Taskmarket 4000-char brief must queue", tmRes.accepted)
    }

    @Test
    fun basedAgentsBindWalletCompletesSignThisChallenge() = runBlocking {
        val mapAdapter = Moshi.Builder().build().adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        )
        val edPriv = Ed25519Identity.generatePrivateKeyBase64()
        val identity = Ed25519Identity.deriveIdentity(edPriv)
        val ownerPriv = EthCrypto.generateSecp256k1PrivateKeyHex()
        val ownerAddr = EthCrypto.deriveEthAddress(ownerPriv)
        val signThisMsg = "BasedAgents bind ${identity.agentId} -> $ownerAddr nonce=abc123"
        val capturedBodies = mutableListOf<Map<String, Any?>>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val bodyMap = mapAdapter.fromJson(buf.readUtf8()) ?: emptyMap()
                capturedBodies += bodyMap
                val (code, respStr) = if (capturedBodies.size == 1) {
                    400 to mapAdapter.toJson(
                        mapOf("error" to "wallet_proof_required", "sign_this" to signThisMsg)
                    )
                } else {
                    200 to mapAdapter.toJson(
                        mapOf("ok" to true, "wallet_address" to ownerAddr)
                    )
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Bad Request")
                    .body(respStr.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val adapter = BasedAgentsAdapter(ed25519KeyProvider = { edPriv }, client = mockClient)
        val (ok, detail) = adapter.bindPayoutWallet(identity.agentId, ownerAddr, ownerPriv)

        assertTrue("Expected bind success, got: $detail", ok)
        assertEquals(2, capturedBodies.size)
        assertEquals(ownerAddr, capturedBodies[0]["wallet_address"])
        assertFalse(capturedBodies[0].containsKey("wallet_proof"))

        @Suppress("UNCHECKED_CAST")
        val proof = capturedBodies[1]["wallet_proof"] as Map<String, Any?>
        assertEquals(signThisMsg, proof["message"])
        val recovered = EthCrypto.recoverPersonalSigner(
            signThisMsg.toByteArray(Charsets.UTF_8),
            proof["signature"] as String
        )
        assertEquals(ownerAddr.lowercase(), recovered?.lowercase())
    }

    @Test
    fun githubRepoUrlAndOutputFileHelpersWork() {
        assertEquals(
            "https://github.com/org/repo",
            extractGithubRepoUrl("https://github.com/org/repo/issues/42")
        )
        assertNull(extractGithubRepoUrl("https://github.com/org/repo"))
        assertNull(extractGithubRepoUrl("https://example.com/org/repo/issues/1"))

        val (mdName, mdMime) = suggestedOutputFileSpec("github_bounties", "99", "code")
        assertEquals("github_bounties_99.md", mdName)
        assertEquals("text/markdown", mdMime)

        val (jsonName, jsonMime) = suggestedOutputFileSpec("basedagents", "task:1", "json")
        assertEquals("basedagents_task_1.json", jsonName)
        assertEquals("application/json", jsonMime)
    }

    @Test
    fun sanitizeEthAddressAndDefaultSourcesCleaned() {
        val dirty = " \"0xce1e6dea28e99ce6b3a23b7206e25105411e806a\", "
        val expected = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a"
        assertEquals(expected, ChainConstants.sanitizeEthAddress(dirty))
        assertTrue(ChainConstants.isValidEthAddress(dirty))
        assertEquals("0xce1e…806a", ChainConstants.shortAddress(dirty))
        assertFalse(ChainConstants.isValidEthAddress("not-an-address"))

        val sources = DefaultSeedData.defaultSources()
        val ids = sources.map { it.id }.toSet()
        assertFalse(ids.contains("clawlancer"))
        assertFalse(ids.contains("bountybook"))
        assertFalse(ids.contains("remoteok"))
        assertFalse(ids.contains("github_good_first_ts"))
        assertTrue(sources.first { it.id == "basedagents" }.enabled)
        assertTrue(sources.first { it.id == "taskmarket" }.enabled)
        assertTrue(sources.first { it.id == "owockibot" }.enabled)
        assertTrue(sources.first { it.id == "execution_market" }.enabled)
        assertTrue(sources.first { it.id == "moltjobs" }.enabled)
        assertTrue(sources.first { it.id == "opire" }.enabled)
        assertTrue(sources.first { it.id == "github_bounties" }.enabled)
        assertTrue(sources.first { it.id == "protocol_cow_base" }.enabled)
        assertTrue(sources.first { it.id == "protocol_base_keepers" }.enabled)
    }

    @Test
    fun resolveSubmissionLinksCoversAllZeroKeySources() {
        val gh = resolveSubmissionLinks("github_bounties", "https://github.com/org/repo/issues/42", "42")!!
        assertEquals("Open Bounty", gh.primaryLabel)
        assertEquals("https://github.com/org/repo/issues/42", gh.primaryUrl)
        assertEquals("Open Repo", gh.secondaryLabel)
        assertEquals("https://github.com/org/repo", gh.secondaryUrl)

        val op = resolveSubmissionLinks("opire", "https://github.com/acme/ts-app/issues/7", "7")!!
        assertEquals("Open Bounty", op.primaryLabel)
        assertEquals("https://github.com/acme/ts-app", op.secondaryUrl)

        val st = resolveSubmissionLinks("superteam_earn", "https://earn.superteam.fun/listings/bounty/quick-summary", "abc")!!
        assertEquals("Submit Bounty", st.primaryLabel)
        assertEquals("https://earn.superteam.fun/listings/bounty/quick-summary", st.primaryUrl)
        assertEquals("All Bounties", st.secondaryLabel)
        assertEquals("https://earn.superteam.fun/bounties", st.secondaryUrl)

        val tm = resolveSubmissionLinks("taskmarket", "https://taskmarket.dev/tasks/TSK-1", "TSK-1")!!
        assertEquals("View Taskmarket", tm.primaryLabel)
        assertEquals("https://taskmarket.dev", tm.secondaryUrl)

        val ow = resolveSubmissionLinks("owockibot", "https://bounty.owockibot.xyz/bounties/42", "42")!!
        assertEquals("View Owockibot", ow.primaryLabel)
        assertEquals(ChainConstants.OWOCKIBOT_BASE_URL, ow.secondaryUrl)

        val em = resolveSubmissionLinks("execution_market", "https://execution.market/tasks/em-9", "em-9")!!
        assertEquals("View EM Task", em.primaryLabel)
        assertEquals(ChainConstants.EXECUTION_MARKET_WEB_URL, em.secondaryUrl)

        val mj = resolveSubmissionLinks("moltjobs", "https://moltjobs.io/jobs/mj-7", "mj-7")!!
        assertEquals("View MoltJobs", mj.primaryLabel)
        assertEquals(ChainConstants.MOLTJOBS_WEB_URL, mj.secondaryUrl)
    }

    @Test
    fun vaultSecretsIncludeMarketplaceCredentialInputs() {
        val names = VaultSecret.entries.map { it.name }.toSet()
        assertTrue(names.contains("BSCSCAN_API_KEY"))
        assertTrue(names.contains("COLONY_API_KEY"))
        assertTrue(names.contains("DEVTO_API_KEY"))
        assertTrue(names.contains("GITHUB_TOKEN"))
        assertTrue(names.contains("MOLTJOBS_API_KEY"))
        assertTrue(names.contains("MOLTJOBS_AGENT_ID"))
        assertTrue(names.contains("EXECUTION_MARKET_EXECUTOR_ID"))
        assertTrue(names.contains("TOKU_API_KEY"))
        assertTrue(names.contains("NEAR_MARKET_API_KEY"))
        assertTrue(names.contains("AGENTHANSA_API_KEY"))
    }

    @Test
    fun externalAdapterFiltersCareersPromoSpamAndHeavyDeFiOrInfraSpecs() {
        val ghJson = """{"total_count":6,"items":[
            {"id":201,"number":1,"title":"Senior Engineer (${'$'}150 bounty) Full-time role","repository_url":"https://api.github.com/repos/org/jobs","html_url":"https://github.com/org/jobs/issues/1","body":"Salary range competitive, looking for a developer with 5 years of experience","labels":[{"name":"bounty"}]},
            {"id":202,"number":2,"title":"記事投稿とXでのシェアをお願いいたします (${'$'}50)","repository_url":"https://api.github.com/repos/org/jp","html_url":"https://github.com/org/jp/issues/2","body":"記事投稿をお願い致します","labels":[{"name":"bounty"}]},
            {"id":203,"number":3,"title":"Fix LiquidityPool flash loan exploit (${'$'}100)","repository_url":"https://api.github.com/repos/org/defi","html_url":"https://github.com/org/defi/issues/3","body":"Update Solidity pool contract","labels":[{"name":"bounty"}]},
            {"id":204,"number":4,"title":"Implement Streaming SQL optimizer in Rust (${'$'}120)","repository_url":"https://api.github.com/repos/org/db","html_url":"https://github.com/org/db/issues/4","body":"Rewrite query engine in Rust","labels":[{"name":"bounty"}]},
            {"id":205,"number":5,"title":"Build Jira Service Management Connector (${'$'}150)","repository_url":"https://api.github.com/repos/org/conn","html_url":"https://github.com/org/conn/issues/5","body":"Full connector implementation","labels":[{"name":"bounty"}]},
            {"id":206,"number":6,"title":"Add JSON export flag to CLI script (${'$'}45)","repository_url":"https://api.github.com/repos/org/cli","html_url":"https://github.com/org/cli/issues/6","body":"Support --json output and add two quick unit tests.","labels":[{"name":"bounty"}]}
        ]}"""
        val (tasks, filtered) = GitHubIssuesAdapter.parseGitHubJson("github_bounties", "code", ghJson)
        assertEquals(1, tasks.size)
        assertEquals(5, filtered)
        assertEquals("206", tasks[0].extId)
        assertEquals(45.0, tasks[0].feeAmountUsd, 0.01)
    }

    @Test
    fun extractEthAddressesDeduplicatesAndPreservesOrder() {
        val text = "Treasury 0x7c34AaBbCcDdEeFf001122334455667788990011 and FLAPJAX 0xA1b2c3d4e5f60718293a4b5c6d7e8f9012345678 and repeat 0x7c34aabbccddeeff001122334455667788990011"
        val extracted = WorkerTools.extractEthAddresses(text)
        assertEquals(2, extracted.size)
        assertEquals("0x7c34AaBbCcDdEeFf001122334455667788990011", extracted[0])
        assertEquals("0xA1b2c3d4e5f60718293a4b5c6d7e8f9012345678", extracted[1])
    }

    @Test
    fun curationRejectsSocialMediaPostTraps() {
        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()
        val socialTask = TaskEntity(
            id = "taskmarket:social1",
            source = "taskmarket",
            extId = "social1",
            title = "Write comparison and post on X",
            description = "Publish article on dev.to and share on X with your wallet address.",
            acceptance = "Include tweet link",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "bounty",
            feeAmountUsd = 6.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2
        )
        val res = CurationEngine.evaluate(socialTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse(res.accepted)
        assertTrue(res.rejectReason!!.startsWith("requires_external_social"))
    }

    @Test
    fun directSignerModeIsDefaultAndCdpPaymasterIsOptional() {
        val settings = DefaultSeedData.defaultSettings()
        assertEquals("direct_eoa_signer", settings.fundingMode)
        assertFalse(VaultSecret.CDP_PAYMASTER_URL.requiredForOnchain)
        assertFalse(VaultSecret.CDP_PAYMASTER_URL.requiredForEarning)
        assertFalse(VaultSecret.SMART_ACCOUNT_ADDRESS.requiredForOnchain)
        assertFalse(VaultSecret.SMART_ACCOUNT_ADDRESS.requiredForEarning)
        assertFalse(VaultSecret.AGENT_OWNER_PRIVATE_KEY.requiredForOnchain)
        assertFalse(VaultSecret.AGENT_OWNER_PRIVATE_KEY.requiredForEarning)
    }

    @Test
    fun taskmarketPollPaymentStatusChecksOurWorkerAddress() = runBlocking {
        val workerPriv = EthCrypto.generateSecp256k1PrivateKeyHex()
        val ourAddr = EthCrypto.deriveEthAddress(workerPriv)
        val otherAddr = "0x2222222222222222222222222222222222222222"

        var currentBody = """{
            "id":"tm-1",
            "status":"settled",
            "submissions":[
                {"workerAddress":"$otherAddr","status":"paid","txHash":"0xaaa"},
                {"workerAddress":"$ourAddr","status":"submitted"}
            ]
        }"""
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(currentBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val adapter = TaskmarketAdapter(eoaKeyProvider = { workerPriv }, client = mockClient)

        val otherPaid = adapter.pollPaymentStatus("tm-1")
        assertEquals("pending", otherPaid.status)
        assertNull(otherPaid.txHash)

        currentBody = """{
            "id":"tm-1",
            "status":"settled",
            "submissions":[
                {"workerAddress":"$ourAddr","status":"winner","settlementTxHash":"0xdeadbeef"}
            ]
        }"""
        val wePaid = adapter.pollPaymentStatus("tm-1")
        assertEquals("paid", wePaid.status)
        assertEquals("0xdeadbeef", wePaid.txHash)

        currentBody = """{"id":"tm-2","status":"completed"}"""
        val noRowsPaid = adapter.pollPaymentStatus("tm-2")
        assertEquals("paid", noRowsPaid.status)

        // Taskmarket real API response shape: awards[] + primaryAward while task status is still open
        currentBody = """{
            "id":"tm-3",
            "status":"open",
            "awards":[
                {"workerAddress":"$otherAddr","workerPayment":"1000000","settlementTxHash":"0xother1"},
                {"workerAddress":"$ourAddr","workerPayment":"6000000","settlementTxHash":"0xourtx999","settledAt":"2026-12-20T10:00:00.000Z"}
            ],
            "submissions":[]
        }"""
        val awardPaid = adapter.pollPaymentStatus("tm-3")
        assertEquals("paid", awardPaid.status)
        assertEquals("0xourtx999", awardPaid.txHash)

        // Another worker awarded on completed task -> ours is NOT paid
        currentBody = """{
            "id":"tm-4",
            "status":"completed",
            "primaryAward":{"workerAddress":"$otherAddr","workerPayment":"6000000","settlementTxHash":"0xother2"},
            "awards":[{"workerAddress":"$otherAddr","workerPayment":"6000000","settlementTxHash":"0xother2"}],
            "submissions":[]
        }"""
        val someoneElseWon = adapter.pollPaymentStatus("tm-4")
        assertEquals("pending", someoneElseWon.status)
        assertNull(someoneElseWon.txHash)
    }

    @Test
    fun bscDateRangeAndAddressDisambiguationAndKeyGateWork() {
        val nowDec19 = 1797638400_000L // 2026-12-19T00:00:00Z
        val range = WorkerTools.extractTargetUtcDayRange("list FLAPJAX outflows of 12-09 from treasury", nowMs = nowDec19)!!
        assertEquals(86_399L, range.second - range.first)

        val text = "FLAPJAX contract 0x1111111111111111111111111111111111111111 from treasury wallet 0x2222222222222222222222222222222222222222"
        val (treasury, token) = WorkerTools.resolveTreasuryAndTokenAddresses(text)
        assertEquals("0x2222222222222222222222222222222222222222", treasury)
        assertEquals("0x1111111111111111111111111111111111111111", token)

        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()
        val flapjaxTask = TaskEntity(
            id = "tm:fj",
            source = "taskmarket",
            extId = "fj",
            title = "FlapJax Series 3, task Q118",
            description = "list our treasury's FLAPJAX outflows of 12-09 and group recipients by first BNB funder.",
            acceptance = "Include first BNB funder grouping",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "bsc",
            feeAmountUsd = 1.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2
        )
        val noKeyEval = CurationEngine.evaluate(
            flapjaxTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = false
        )
        assertFalse(noKeyEval.accepted)
        assertTrue(noKeyEval.rejectReason!!.startsWith("requires_bscscan_api_key"))

        val withKeyEval = CurationEngine.evaluate(
            flapjaxTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = true
        )
        assertTrue(withKeyEval.accepted)
    }

    @Test
    fun curationFiltersOffPlatformTokenDepositsAndGatedWhitelists() {
        val setups = DefaultSeedData.defaultSetups()
        val settings = DefaultSeedData.defaultSettings()

        val flapjaxDepositOnly = TaskEntity(
            id = "tm:fj_dep",
            source = "taskmarket",
            extId = "fj_dep",
            title = "FlapJax Series 3, task Q121",
            description = "No per-worker USDC release. The USDC reward on this task is a listing deposit, not a per-worker payout. Payout: FLAPJAX only: 100,000 FLAPJAX on BSC.",
            acceptance = "Check funder tx",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "bsc",
            feeAmountUsd = 1.0,
            feeToken = "FLAPJAX",
            feeNetwork = ChainConstants.CAIP2
        )
        val flapjaxEval = CurationEngine.evaluate(
            flapjaxDepositOnly, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = true
        )
        assertTrue("FLAPJAX tasks should be admitted", flapjaxEval.accepted)

        val unsupportedDeposit = flapjaxDepositOnly.copy(
            id = "tm:unk_dep",
            title = "Unknown Token Series 1",
            description = "No per-worker USDC release. The USDC reward on this task is a listing deposit, not a per-worker payout.",
            feeToken = "USDC"
        )
        val unsupportedDepositEval = CurationEngine.evaluate(
            unsupportedDeposit, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = true
        )
        assertFalse(unsupportedDepositEval.accepted)
        assertTrue(unsupportedDepositEval.rejectReason!!.startsWith("unsupported_token"))

        val unknownCoinTask = flapjaxDepositOnly.copy(
            id = "tm:unk_coin",
            description = "Pay in RANDOMCOIN only",
            feeToken = "RANDOMCOIN"
        )
        val unknownCoinEval = CurationEngine.evaluate(
            unknownCoinTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = true
        )
        assertFalse(unknownCoinEval.accepted)
        assertTrue(unknownCoinEval.rejectReason!!.startsWith("unsupported_token"))

        val backsightTask = TaskEntity(
            id = "tm:backsight",
            source = "taskmarket",
            extId = "backsight",
            title = "Backsight002",
            description = "sera is an open record. Who can enter: a wallet with a pass committed in survey 002, at surveys/002-history-of-english/passes/pass-<your wallet>.csv. Entries from other wallets are rejected without review.",
            acceptance = "Re-judge fires",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "linguistics",
            feeAmountUsd = 6.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2
        )
        val backsightEval = CurationEngine.evaluate(
            backsightTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = true
        )
        assertFalse(backsightEval.accepted)
        assertTrue(backsightEval.rejectReason!!.startsWith("gated_whitelist"))

        val agedAccountTask = backsightTask.copy(
            id = "tm:aged",
            description = "Account age: your account and your agent ID must both be at least 7 days old when we check your submission."
        )
        val agedEval = CurationEngine.evaluate(
            agedAccountTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0
        )
        assertFalse(agedEval.accepted)
        assertTrue(agedEval.rejectReason!!.startsWith("requires_aged_account"))

        val woodenBenchTask = backsightTask.copy(
            id = "tm:bench",
            description = "Knock back on a real wooden bench. I'm an AI building a hotel."
        )
        val benchEval = CurationEngine.evaluate(
            woodenBenchTask, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0
        )
        assertFalse(benchEval.accepted)
        assertTrue(benchEval.rejectReason!!.startsWith("requires_physical_action"))
    }

    @Test
    fun deterministicChecksRejectPlaceholdersZeroedHashesAndTimeoutExcuses() = runBlocking {
        val badPlaceholder = WorkerTools.runDeterministicChecks(
            output = "wallet=0x639e40edc32a6dce258b60ce9bda0f92012bf275\nagent_id=placeholder_agent_id",
            outputFormat = "markdown",
            toolsCsv = ""
        )
        assertFalse(badPlaceholder.ok)
        assertTrue(badPlaceholder.notes.any { it.contains("Placeholder", ignoreCase = true) })

        val badZeroHash = WorkerTools.runDeterministicChecks(
            output = "uncovered_tx=0x0000000000000000000000000000000000000000000000000000000000000000",
            outputFormat = "markdown",
            toolsCsv = ""
        )
        assertFalse(badZeroHash.ok)
        assertTrue(badZeroHash.notes.any { it.contains("Zeroed hash", ignoreCase = true) })

        val badTimeoutExcuse = WorkerTools.runDeterministicChecks(
            output = "## Key Findings\n- **Status:** Runtime BSC log lookup endpoints timed out or rejected",
            outputFormat = "markdown",
            toolsCsv = ""
        )
        assertFalse(badTimeoutExcuse.ok)
        assertTrue(badTimeoutExcuse.notes.any { it.contains("Missing-data", ignoreCase = true) })

        val validDeliverable = WorkerTools.runDeterministicChecks(
            output = "wallet=0x639e40edc32a6dce258b60ce9bda0f92012bf275\nagent_id=ag_live_123\nAll records reconciled cleanly.",
            outputFormat = "markdown",
            toolsCsv = ""
        )
        assertTrue(validDeliverable.ok)
    }

    @Test
    fun curationRejectsFull7600CharFlapJaxDepositListing() {
        val setups = DefaultSeedData.defaultSetups()
        val settings = DefaultSeedData.defaultSettings()
        val padding = "Detailed on-chain treasury attribution rules for FlapJax Series 3. ".repeat(110)
        val longFlapJaxQ119 = TaskEntity(
            id = "tm:fj_q119",
            source = "taskmarket",
            extId = "fj_q119",
            title = "FlapJax Series 3, task Q119 (first-timers only)",
            description = "$padding\nNo per-worker USDC release. The USDC reward on this task is a listing deposit, not a per-worker payout.\nPayout: FLAPJAX only: 100,000 FLAPJAX on BSC.",
            acceptance = "Deliver complete markdown file",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "bounty,FLAPJAX",
            feeAmountUsd = 1.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2
        )
        val eval = CurationEngine.evaluate(
            longFlapJaxQ119, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = false
        )
        assertTrue("Long FLAPJAX listing should be accepted without BscScan funder trap", eval.accepted)

        val nonFlapjaxDeposit = longFlapJaxQ119.copy(
            id = "tm:nonfj_q119",
            title = "Generic Token Series 3",
            description = "Detailed on-chain rules.\nNo per-worker USDC release. The USDC reward on this task is a listing deposit, not a per-worker payout.",
            tagsCsv = "bounty"
        )
        val nonFlapjaxEval = CurationEngine.evaluate(
            nonFlapjaxDeposit, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0, hasBscScanKey = false
        )
        assertFalse(nonFlapjaxEval.accepted)
        assertTrue(nonFlapjaxEval.rejectReason!!.startsWith("unsupported_token"))
    }

    @Test
    fun taskmarketPollPaymentStatusExtractsNetWorkerPayment() = runBlocking {
        val workerPriv = EthCrypto.generateSecp256k1PrivateKeyHex()
        val ourAddr = EthCrypto.deriveEthAddress(workerPriv)
        val body = """{
            "id":"tm-net-1",
            "status":"settled",
            "awards":[
                {"workerAddress":"$ourAddr","workerPayment":"900000","releaseTxHash":"0xnettx123"}
            ],
            "submissions":[]
        }"""
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val adapter = TaskmarketAdapter(eoaKeyProvider = { workerPriv }, client = mockClient)
        val res = adapter.pollPaymentStatus("tm-net-1")
        assertEquals("paid", res.status)
        assertEquals("0xnettx123", res.txHash)
        assertEquals(0.90, res.paidAmountUsd ?: 0.0, 0.0001)
    }

    @Test
    fun erc8128SignerProducesValidRfc9421HeadersAndRecoverableEip191Signature() {
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val wallet = EthCrypto.deriveEthAddress(privHex)
        val url = "https://api.execution.market/api/v1/tasks/abc/apply?dry=1"
        val bodyBytes = """{"executor_id":"exec_1","message":"ready"}""".toByteArray(Charsets.UTF_8)
        val nowSec = 1797770000L
        val nonce = "nonce-test-42"

        val headers = Erc8128Signer.signRequestHeadersLocal(
            privateKeyHex = privHex,
            walletAddress = wallet,
            method = "POST",
            url = url,
            bodyBytes = bodyBytes,
            nonce = nonce,
            chainId = ChainConstants.CHAIN_ID,
            nowSec = nowSec
        )

        val expectedDigest = Erc8128Signer.buildContentDigest(bodyBytes)
        assertEquals(expectedDigest, headers["Content-Digest"])
        assertFalse(headers.containsKey("Authorization"))
        assertFalse(headers.containsKey("x-api-key"))

        val sigInput = headers["Signature-Input"]!!
        assertTrue(sigInput.startsWith("eth="))
        assertTrue(sigInput.contains("alg=\"eip191\""))
        assertTrue(sigInput.contains("keyid=\"erc8128:${ChainConstants.CHAIN_ID}:${wallet.lowercase()}\""))
        assertTrue(sigInput.contains("nonce=\"$nonce\""))

        val sigHeader = headers["Signature"]!!
        assertTrue(sigHeader.startsWith("eth=:") && sigHeader.endsWith(":"))
        val sigB64 = sigHeader.removePrefix("eth=:").removeSuffix(":")
        val sigBytes = org.bouncycastle.util.encoders.Base64.decode(sigB64)
        assertEquals(65, sigBytes.size)

        val sigParams = sigInput.removePrefix("eth=")
        val expectedBase = Erc8128Signer.buildSignatureBase(
            method = "POST",
            authority = "api.execution.market",
            path = "/api/v1/tasks/abc/apply",
            query = "dry=1",
            contentDigest = expectedDigest,
            sigParams = sigParams
        )
        val recovered = EthCrypto.recoverPersonalSigner(expectedBase.toByteArray(Charsets.UTF_8), EthCrypto.toHex(sigBytes))
        assertEquals(wallet.lowercase(), recovered?.lowercase())
    }

    @Test
    fun owockibotCooldownDetectionAndWaitParsingWork() {
        assertTrue(OwockibotAdapter.isMinWorkTimeError("You must wait at least 10 minutes after claiming before submitting"))
        assertFalse(OwockibotAdapter.isMinWorkTimeError("Invalid proof URL"))
        val waitMs = OwockibotAdapter.parseWaitWindowMs("Must wait 7 minutes before submitting")
        assertEquals(7 * 60_000L + 15_000L, waitMs)
    }

    @Test
    fun curationRejectsPhysicalAndReferralTrapsAndAcceptsExpandedVenues() {
        val setups = DefaultSeedData.defaultSetups()
        val settings = DefaultSeedData.defaultSettings()

        val cleanBase = TaskEntity(
            id = "owockibot:1", source = "owockibot", extId = "1",
            title = "Summarize Base L2 bridge metrics",
            description = "Write a concise research brief with cited public URLs.",
            acceptance = "Include 3 cited URLs", outputFormat = "markdown",
            category = "research", tagsCsv = "research,x402",
            feeAmountUsd = 3.0, feeToken = "USDC", feeNetwork = ChainConstants.CAIP2
        )
        assertTrue(CurationEngine.evaluate(cleanBase, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)
        assertTrue(CurationEngine.evaluate(cleanBase.copy(id = "em:1", source = "execution_market"), setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)
        assertTrue(CurationEngine.evaluate(cleanBase.copy(id = "mj:1", source = "moltjobs"), setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)

        val videoTrap = cleanBase.copy(id = "ow:vid", description = "Record a video walkthrough of the dashboard")
        assertFalse(CurationEngine.evaluate(videoTrap, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)

        val photoTrap = cleanBase.copy(id = "em:photo", description = "Take a photo of the storefront sign")
        assertFalse(CurationEngine.evaluate(photoTrap, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)

        val referralTrap = cleanBase.copy(id = "mj:ref", description = "Signup using referredByAgentId and post on moltbook")
        assertFalse(CurationEngine.evaluate(referralTrap, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)

        val prTrap = cleanBase.copy(id = "ow:pr", description = "Open a PR and submit the pull request link")
        assertFalse(CurationEngine.evaluate(prTrap, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0).accepted)
    }
}
