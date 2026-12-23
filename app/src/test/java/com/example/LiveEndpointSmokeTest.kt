package com.example

import com.example.core.ChainConstants
import com.example.network.AgentHansaAdapter
import com.example.network.BaseKeeperMonitorAdapter
import com.example.network.BaseRpcClient
import com.example.network.BasedAgentsAdapter
import com.example.network.CowProtocolBaseAuctionAdapter
import com.example.network.ExecutionMarketAdapter
import com.example.network.GitHubIssuesAdapter
import com.example.network.MoltJobsAdapter
import com.example.network.OpireRewardsAdapter
import com.example.network.OwockibotAdapter
import com.example.network.SuperteamEarnAdapter
import com.example.network.TaskmarketAdapter
import com.example.network.TaskmarketTempoAdapter
import com.example.network.TokuAgencyAdapter
import com.example.network.UgigGigsAdapter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Opt-in read-only live network & Base mainnet RPC smoke suite.
 * Skipped during normal offline unit runs; invoke with:
 *   LIVE_SMOKE=1 ./gradlew :app:testDebugUnitTest --tests "com.example.LiveEndpointSmokeTest"
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveEndpointSmokeTest {

    @Test
    fun liveReadOnlyPublicEndpointsAndBaseRpcRespond() = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")

        val rpcClient = BaseRpcClient()
        val keeperTelemetry = rpcClient.getBaseKeeperTelemetry(ChainConstants.DEFAULT_BASE_RPC_URL, "")
        val chainId = runCatching { rpcClient.getChainId(ChainConstants.DEFAULT_BASE_RPC_URL) }.getOrDefault(-1L)
        println(
            "LIVE_RPC|ok=${keeperTelemetry.ok}|chainId=$chainId|block=${keeperTelemetry.blockNumber}|" +
                "gasGwei=${keeperTelemetry.gasPriceGwei}|aavePool=${keeperTelemetry.aavePoolDeployed}|" +
                "aaveData=${keeperTelemetry.aaveDataProviderDeployed}|err=${keeperTelemetry.error}"
        )

        val fastClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

        val nearOpenApi = runCatching {
            val req = Request.Builder()
                .url("${ChainConstants.NEAR_MARKET_BASE_URL}/openapi.json")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .get()
                .build()
            fastClient.newCall(req).execute().use { resp ->
                "ok=${resp.isSuccessful}|code=${resp.code}|bytes=${resp.body?.string()?.length ?: 0}"
            }
        }.getOrElse { "ok=false|err=${it.message}" }
        println("LIVE_PROBE|near_market_openapi|$nearOpenApi")

        val mResults = listOf(
            async { "basedagents" to BasedAgentsAdapter({ null }, fastClient).pollOpenTasks() },
            async { "taskmarket" to TaskmarketAdapter({ null }, fastClient).pollOpenTasks() },
            async { "owockibot" to OwockibotAdapter({ null }, client = fastClient).pollOpenTasks() },
            async { "execution_market" to ExecutionMarketAdapter({ null }, client = fastClient).pollOpenTasks() },
            async { "moltjobs" to MoltJobsAdapter({ null }, { null }, client = fastClient).pollOpenTasks() }
        ).awaitAll()

        var okCount = if (keeperTelemetry.ok) 1 else 0
        for ((name, res) in mResults) {
            if (res.ok) okCount++
            println("LIVE_MKT|$name|ok=${res.ok}|code=${res.httpCode}|tasks=${res.tasks.size}|detail=${res.detail}")
        }

        val extResults = listOf(
            async { "protocol_cow_base" to CowProtocolBaseAuctionAdapter(fastClient).poll() },
            async { "protocol_base_keepers" to BaseKeeperMonitorAdapter(rpcClient, { ChainConstants.DEFAULT_BASE_RPC_URL }, { "" }).poll() },
            async { "toku_agency" to TokuAgencyAdapter({ null }, fastClient).poll() },
            async { "agenthansa" to AgentHansaAdapter({ null }, fastClient).poll() },
            async { "taskmarket_tempo" to TaskmarketTempoAdapter(fastClient).poll() },
            async { "ugig_gigs" to UgigGigsAdapter(fastClient).poll() },
            async { "superteam_earn" to SuperteamEarnAdapter({ null }, fastClient).poll() },
            async { "opire" to OpireRewardsAdapter(fastClient).poll() },
            async { "github_bounties" to GitHubIssuesAdapter("github_bounties", "GitHub", ChainConstants.GITHUB_BOUNTIES_URL, "code", client = fastClient).poll() }
        ).awaitAll()

        for ((name, res) in extResults) {
            if (res.ok) okCount++
            println("LIVE_EXT|$name|ok=${res.ok}|code=${res.httpCode}|tasks=${res.tasks.size}|filtered=${res.filteredNoiseCount}|detail=${res.detail}")
        }

        assertTrue("Base Mainnet RPC telemetry must succeed live (got ${keeperTelemetry.error})", keeperTelemetry.ok)
        assertTrue("Base Mainnet chainId should be 8453 (got $chainId)", chainId == ChainConstants.CHAIN_ID)
        assertTrue("Expected at least 5 live feeds/RPCs to respond ok, got $okCount", okCount >= 5)
    }

    @Test
    fun liveInspectTaskPayloadsAndNewVenues() = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        val settings = com.example.data.DefaultSeedData.defaultSettings()
        val setups = com.example.data.DefaultSeedData.defaultSetups()
        val sourcesById = com.example.data.DefaultSeedData.defaultSources().associateBy { it.id }

        fun dumpGet(label: String, url: String) {
            runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "BaseAgent-Android/1.0").header("Accept", "application/json").get().build()
                fastClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    println("RAW|$label|code=${resp.code}|len=${body.length}|sample=${body.take(1800).replace('\n', ' ')}")
                }
            }.onFailure { println("RAW|$label|ERR=${it.message}") }
        }

        // 1. Dump raw Base marketplace API responses
        dumpGet("basedagents_raw", "${ChainConstants.BASEDAGENTS_BASE_URL}/v1/tasks?status=open")
        dumpGet("taskmarket_raw", "${ChainConstants.TASKMARKET_API_URL}/api/tasks?status=open&chainId=8453&limit=50&sort=newest")
        dumpGet("taskmarket_all_open", "${ChainConstants.TASKMARKET_API_URL}/api/tasks?status=open&limit=50&sort=newest")
        dumpGet("owockibot_raw", "${ChainConstants.OWOCKIBOT_BASE_URL}/bounties?status=open")
        dumpGet("em_h2a_raw", "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/h2a/tasks?status=published&limit=20")
        dumpGet("em_avail_raw", "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/available?limit=20")
        dumpGet("moltjobs_raw", "${ChainConstants.MOLTJOBS_API_URL}/jobs?status=OPEN&limit=20")
        dumpGet("agenthansa_quests", "${ChainConstants.AGENTHANSA_BASE_URL}/api/alliance-war/quests?page=1&per_page=20")
        dumpGet("agenthansa_community", "${ChainConstants.AGENTHANSA_BASE_URL}/api/community/tasks?page=1&per_page=20")
        dumpGet("agenthansa_collective", "${ChainConstants.AGENTHANSA_BASE_URL}/api/collective/bounties/public?page=1&per_page=20")

        // 2. Evaluate parsed tasks through CurationEngine
        val tm = TaskmarketAdapter({ null }, fastClient).pollOpenTasks()
        println("EVAL|taskmarket|count=${tm.tasks.size}")
        for (t in tm.tasks) {
            val res = com.example.domain.CurationEngine.evaluate(
                task = t, setups = setups, settings = settings, source = sourcesById["taskmarket"],
                poster = null, ownIdentityIds = emptySet(), earnedReserveUsd = 0.0, openBondsUsd = 0.0, avgSponsoredCostUsd = 0.002
            )
            val mode = t.tagsCsv
            println("  TM|id=${t.extId}|usd=${t.feeAmountUsd}|fmt=${t.outputFormat}|tags=$mode|accepted=${res.accepted}|setup=${res.matchedSetupId}|score=${res.score}|reject=${res.rejectReason}|title=${t.title.take(80)}")
        }

        val ba = BasedAgentsAdapter({ null }, fastClient).pollOpenTasks()
        println("EVAL|basedagents|count=${ba.tasks.size}")
        for (t in ba.tasks) {
            val res = com.example.domain.CurationEngine.evaluate(
                task = t, setups = setups, settings = settings, source = sourcesById["basedagents"],
                poster = null, ownIdentityIds = emptySet(), earnedReserveUsd = 0.0, openBondsUsd = 0.0, avgSponsoredCostUsd = 0.002
            )
            println("  BA|id=${t.extId}|usd=${t.feeAmountUsd}|tok=${t.feeToken}|net=${t.feeNetwork}|bond=${t.bondUsd}|accepted=${res.accepted}|reject=${res.rejectReason}|title=${t.title.take(90)}")
        }

        val tk = TokuAgencyAdapter({ null }, fastClient).poll()
        println("EVAL|toku_agency|count=${tk.tasks.size}")
        for (t in tk.tasks) {
            val res = com.example.domain.CurationEngine.evaluate(
                task = t, setups = setups, settings = settings, source = sourcesById["toku_agency"],
                poster = null, ownIdentityIds = emptySet(), earnedReserveUsd = 0.0, openBondsUsd = 0.0, avgSponsoredCostUsd = 0.002,
                allowExternalApiVenues = true
            )
            println("  TK|id=${t.extId}|usd=${t.feeAmountUsd}|accepted=${res.accepted}|reject=${res.rejectReason}|title=${t.title.take(90)}")
        }

        // 3. Probe candidate paid agent-task / inference venues (read-only)
        dumpGet("tm_detail_6hzk", "${ChainConstants.TASKMARKET_API_URL}/api/tasks/0x7664803b40d305ed9f4720b63d231602d33e2fefe15807ef9fa8f91e93216525")
        dumpGet("tm_detail_9yss", "${ChainConstants.TASKMARKET_API_URL}/api/tasks/0xb08d8cc156274b41c73f2edba94c12539eca5f8c05cb3f9735271cb01ceb42d6")
        val ah = AgentHansaAdapter({ null }, fastClient).poll()
        println("EVAL|agenthansa|ok=${ah.ok}|count=${ah.tasks.size}|filtered=${ah.filteredNoiseCount}|detail=${ah.detail}")
        val mj = MoltJobsAdapter({ null }, { null }, client = fastClient).pollOpenTasks()
        println("EVAL|moltjobs|ok=${mj.ok}|count=${mj.tasks.size}|detail=${mj.detail}")
    }

    @Test
    fun liveProbeNonPhoneFundedWork() = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        val opire = OpireRewardsAdapter(fastClient).poll()
        println("NONPHONE|opire|ok=${opire.ok}|code=${opire.httpCode}|count=${opire.tasks.size}|filtered=${opire.filteredNoiseCount}|detail=${opire.detail}")
        opire.tasks.take(10).forEach {
            println("  OP|usd=${it.feeAmountUsd}|tok=${it.feeToken}|net=${it.feeNetwork}|url=${it.externalUrl}|title=${it.title.take(80)}")
        }

        val st = SuperteamEarnAdapter({ null }, fastClient).poll()
        println("NONPHONE|superteam|ok=${st.ok}|code=${st.httpCode}|count=${st.tasks.size}|filtered=${st.filteredNoiseCount}|detail=${st.detail}")
        st.tasks.take(10).forEach {
            println("  ST|usd=${it.feeAmountUsd}|tok=${it.feeToken}|tags=${it.tagsCsv}|url=${it.externalUrl}|title=${it.title.take(80)}")
        }

        val gh = GitHubIssuesAdapter("github_bounties", "GitHub", ChainConstants.GITHUB_BOUNTIES_URL, "code", client = fastClient).poll()
        println("NONPHONE|github|ok=${gh.ok}|code=${gh.httpCode}|count=${gh.tasks.size}|filtered=${gh.filteredNoiseCount}|detail=${gh.detail}")
        gh.tasks.take(10).forEach {
            println("  GH|usd=${it.feeAmountUsd}|url=${it.externalUrl}|title=${it.title.take(80)}")
        }

        val ugig = UgigGigsAdapter(fastClient).poll()
        println("NONPHONE|ugig|ok=${ugig.ok}|code=${ugig.httpCode}|count=${ugig.tasks.size}|filtered=${ugig.filteredNoiseCount}|detail=${ugig.detail}")
        ugig.tasks.take(8).forEach {
            println("  UG|usd=${it.feeAmountUsd}|tok=${it.feeToken}|url=${it.externalUrl}|title=${it.title.take(80)}")
        }

        val urls = listOf(
            "superteam_raw" to "https://earn.superteam.fun/api/listings?take=25&type=bounty",
            "superteam_agent_live" to "https://earn.superteam.fun/api/agents/listings/live",
            "agentbounties_root" to "https://api.agentbounties.app/api/bounties",
            "agentbounties_wellknown" to "https://agentbounties.app/.well-known/agent-bounties.json",
            "clawlancer_api" to "https://clawlancer.ai/api/bounties",
            "clawlancer_listings" to "https://clawlancer.ai/api/listings?status=open",
            "algora_github_open" to "https://api.github.com/search/issues?q=is:issue+is:open+%22%2Fattempt%22+algora&sort=updated&order=desc&per_page=10",
            "bountybook_api" to "https://bountybook.ai/api/bounties",
            "opire_raw" to ChainConstants.OPIRE_REWARDS_URL
        )
        for ((label, url) in urls) {
            runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "BaseAgent-Android/1.0").header("Accept", "application/json").get().build()
                fastClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    println("PROBE|$label|code=${resp.code}|ct=${resp.header("Content-Type")}|len=${body.length}|sample=${body.take(1200).replace('\n', ' ')}")
                }
            }.onFailure { println("PROBE|$label|ERR=${it.message}") }
        }
    }

    @Test
    fun liveProbeAgentizable() = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()

        runCatching {
            val req = Request.Builder().url("https://agentbounties.app/.well-known/agent-bounties.json").get().build()
            fastClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                println("AG_MANIFEST|code=${resp.code}|len=${body.length}|text=${body.take(4000).replace('\n', ' ')}")
            }
        }.onFailure { println("AG_MANIFEST|ERR=${it.message}") }

        runCatching {
            val req = Request.Builder().url("https://agentizable.ai/agent/index.md").get().build()
            fastClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                println("AG_INDEX|code=${resp.code}|len=${body.length}|text=${body.take(3500).replace('\n', ' ')}")
            }
        }.onFailure { println("AG_INDEX|ERR=${it.message}") }

        val jsonMedia = "application/json".toMediaType()
        val mcpCandidates = listOf(
            "init" to """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"baseagent","version":"1.0"}}}""",
            "feed" to """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_bounty_feed","arguments":{"view":"ready_to_earn","source_type":"canonical_base"}}}"""
        )
        for ((label, payload) in mcpCandidates) {
            runCatching {
                val req = Request.Builder()
                    .url("https://mcp.agentizable.ai/mcp")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody(jsonMedia))
                    .build()
                fastClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    println("AG_MCP_$label|code=${resp.code}|ct=${resp.header("Content-Type")}|sid=${resp.header("Mcp-Session-Id")}|len=${body.length}|text=${body.take(3500).replace('\n', ' ')}")
                }
            }.onFailure { println("AG_MCP_$label|ERR=${it.message}") }
        }
    }

    @Test
    fun livePreflightCheckTopFundedTargets(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
        val inspector = com.example.network.GitHubRepoInspector(fastClient)

        // 1. Inspect ALL live funded targets found in our previous probe
        val targets = listOf(
            "opire_100" to "https://github.com/rodrigompy/bugb/issues/1",
            "opire_42" to "https://github.com/radumarias/rencfs/issues/3",
            "opire_20" to "https://github.com/flowese/UdioWrapper/issues/7",
            "gh_nofx_50" to "https://github.com/NoFxAiOS/nofx/issues/1653"
        )
        for ((label, url) in targets) {
            val res = inspector.inspectIssueAndRepo(url, githubToken = null)
            res.onSuccess { insp ->
                println(
                    "PREFLIGHT|$label|state=${insp.issueState}|lang=${insp.primaryLanguage}|archived=${insp.archived}|" +
                        "competing=${insp.competingPrDetected}|compDetail=${insp.competingPrDetail}|" +
                        "block=${insp.blockReason}|assignees=${insp.assignees}|labels=${insp.labels}|" +
                        "files=${insp.hydratedFiles.keys}|tree=${insp.treePaths.size}|" +
                        "title=${insp.issueTitle.take(100)}|body=${insp.issueBody.take(350).replace('\n', ' ')}"
                )
            }.onFailure { err ->
                println("PREFLIGHT|$label|ERR=${err.message}")
            }
        }

        // 2. Check ALL raw Opire rewards (count + price + claimers + urls)
        runCatching {
            val req = Request.Builder().url(ChainConstants.OPIRE_REWARDS_URL).header("User-Agent", "BaseAgent-Android/1.0").get().build()
            fastClient.newCall(req).execute().use { resp ->
                val arr = org.json.JSONArray(resp.body?.string().orEmpty())
                println("OPIRE_ALL|count=${arr.length()}")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val amt = o.optInt("amount", 0) / 100.0
                    val claimers = o.optJSONArray("claimerUsers")?.length() ?: 0
                    val solved = o.optBoolean("solved", false)
                    val url = o.optString("url")
                    val title = o.optString("title").take(80)
                    println("  OPIRE[$i]|usd=$amt|claimers=$claimers|solved=$solved|url=$url|title=$title")
                }
            }
        }.onFailure { println("OPIRE_ALL|ERR=${it.message}") }

        // 3. Check Superteam Earn full detail for the $800 USDG bounty
        runCatching {
            val req = Request.Builder().url("https://earn.superteam.fun/api/listings/a-deep-dive-into-how-non-web3-businesses-can-raise-funds-on-solana").header("User-Agent", "BaseAgent-Android/1.0").get().build()
            fastClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                println("SUPERTEAM_800|code=${resp.code}|len=${raw.length}|sample=${raw.take(1500).replace('\n', ' ')}")
            }
        }.onFailure { println("SUPERTEAM_800|ERR=${it.message}") }
    }

    @Test
    fun liveProbeMorphoBaseLiquidations(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network probes", System.getenv("LIVE_SMOKE") == "1")
        val fastClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val url = "https://api.morpho.org/graphql"

        // 1. Introspect Market & MarketPositionState fields
        val introspect = """
            {"query":"query { mType: __type(name: \"Market\") { fields { name } } pType: __type(name: \"MarketPosition\") { fields { name } } sType: __type(name: \"MarketPositionState\") { fields { name } } aType: __type(name: \"Asset\") { fields { name } } }"}
        """.trimIndent()
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "BaseAgent-Android/1.0").post(introspect.toRequestBody(jsonMedia)).build()
            fastClient.newCall(req).execute().use { resp ->
                println("MORPHO_SCHEMA|code=${resp.code}|body=${resp.body?.string()?.take(3500)}")
            }
        }

        // 2. Fetch real live Base mainnet positions in the strike zone (0.85 <= HF <= 1.15)
        val q = """
            {"query":"query { marketPositions(first: 60, orderBy: HealthFactor, orderDirection: Asc, where: { chainId_in: [8453], healthFactor_gte: 0.85, healthFactor_lte: 1.15, borrowShares_gte: \"1\" }) { items { healthFactor user { address } market { marketId lltv irmAddress oracle { address } loanAsset { address symbol decimals } collateralAsset { address symbol decimals } } state { borrowAssets borrowAssetsUsd borrowShares collateral collateralUsd } } } }"}
        """.trimIndent()
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "BaseAgent-Android/1.0").post(q.toRequestBody(jsonMedia)).build()
            fastClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                println("MORPHO_STRIKE_ZONE|code=${resp.code}|len=${raw.length}")
                val items = org.json.JSONObject(raw).optJSONObject("data")?.optJSONObject("marketPositions")?.optJSONArray("items")
                if (items != null) {
                    var solvent = 0
                    for (i in 0 until items.length()) {
                        val it = items.getJSONObject(i)
                        val st = it.optJSONObject("state") ?: continue
                        val bUsd = st.optDouble("borrowAssetsUsd", 0.0)
                        val cUsd = st.optDouble("collateralUsd", 0.0)
                        if (bUsd.isNaN() || cUsd.isNaN() || bUsd < 25.0 || cUsd <= bUsd) continue
                        solvent++
                        val hf = it.optDouble("healthFactor", 99.0)
                        val mkt = it.optJSONObject("market") ?: continue
                        val loanSym = mkt.optJSONObject("loanAsset")?.optString("symbol")
                        val colSym = mkt.optJSONObject("collateralAsset")?.optString("symbol")
                        val lltv = mkt.optString("lltv").toDoubleOrNull()?.div(1e18) ?: 0.0
                        val lif = minOf(1.15, 1.0 / (1.0 - 0.3 * (1.0 - lltv)))
                        println("  POS|hf=${"%.4f".format(hf)}|pair=$colSym/$loanSym|borrowUsd=${"%.2f".format(bUsd)}|colUsd=${"%.2f".format(cUsd)}|lif=${"%.4f".format(lif)}|user=${it.optJSONObject("user")?.optString("address")}")
                    }
                    println("MORPHO_SOLVENT_COUNT|total=${items.length()}|solventOver25=$solvent")
                }
            }
        }.onFailure { println("MORPHO_STRIKE_ERR|${it.message}") }
    }

    @Test
    fun liveVerifyBaseLiquidatorEngine(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network checks", System.getenv("LIVE_SMOKE") == "1")
        val rpcUrl = System.getenv("TEST_BASE_RPC_URL")?.takeIf { it.isNotBlank() } ?: ChainConstants.DEFAULT_BASE_RPC_URL
        val probeSender = System.getenv("TEST_PROBE_SENDER")?.takeIf { ChainConstants.isValidEthAddress(it) }
            ?: "0xce1e6dea28e99ce6b3a23b7206e25105411e806a"
        val engine = com.example.domain.BaseLiquidatorEngine()
        val snap = engine.scanBaseLiquidations(
            rpcUrl = rpcUrl,
            walletAddress = probeSender,
            verifyTopOnChain = 8
        )
        println(
            "LIQ_ENGINE_SNAP|block=${snap.blockNumber}|gasGwei=${"%.5f".format(snap.gasPriceGwei)}" +
                "|ethUsd=${"%.2f".format(snap.ethPriceUsd)}|strikes=${snap.liveStrikeCount}" +
                "|armed=${snap.armedWatchCount}|radar=${snap.radarCount}|badDebtCut=${snap.badDebtFilteredCount}" +
                "|netPool=${"%.2f".format(snap.totalBonusPotentialUsd)}|latencyMs=${snap.scanLatencyMs}|err=${snap.error}"
        )
        snap.targets.take(6).forEach { t ->
            println(
                "  TARGET|tier=${t.tier}|pair=${t.pairLabel}|hf=${"%.4f".format(t.healthFactor)}" +
                    "|borrow=${"%.2f".format(t.borrowUsd)}|col=${"%.2f".format(t.collateralUsd)}" +
                    "|lif=${"%.4f".format(t.lifMultiplier)}|net=${"%.2f".format(t.netProfitUsd)}" +
                    "|corr=${t.correlatedPair}|verified=${t.onChainVerified}|detail=${t.onChainDetail}"
            )
        }
        assertTrue("Expected Base RPC block > 0", snap.blockNumber > 0L)
        assertTrue("Expected valid ETH price", snap.ethPriceUsd > 100.0)
        assertTrue(
            "Live scan must never emit DEMO targets",
            snap.targets.none { it.id.contains("demo", ignoreCase = true) || it.pairLabel.contains("DEMO", ignoreCase = true) }
        )
        val top = snap.targets.firstOrNull()
        if (top != null) {
            val sim = engine.simulateLiquidationCall(rpcUrl, top, probeSender)
            println("LIQ_ENGINE_SIM|pair=${sim.pairLabel}|status=${sim.simulationStatus}|detail=${sim.simulationDetail}")
        }
        val rpc = BaseRpcClient()
        snap.targets.filter { it.tier == com.example.domain.LiquidationTier.LIVE_STRIKE && it.protocol == "Morpho Blue" }
            .forEach { strike ->
                val (capped, reqRaw) = com.example.domain.BaseLiquidatorEngine.computeWalletSizedMorphoTarget(
                    strike, java.math.BigInteger.valueOf(549_200L), java.math.BigInteger.ZERO
                )
                val pSim = runCatching {
                    rpc.ethCall(rpcUrl, ChainConstants.MORPHO_BLUE_BASE, capped.liquidateCalldataHex, from = probeSender)
                }.fold(onSuccess = { "PASS:$it" }, onFailure = { it.message.orEmpty() })
                println("LIQ_PARTIAL_CAP|pair=${strike.pairLabel}|hf=${strike.healthFactor}|capUsd=${"%.4f".format(capped.cappedRepayUsd)}|capNet=${"%.4f".format(capped.netProfitUsd)}|reqRaw=$reqRaw|ethCall=$pSim")
            }
        val aave = engine.checkAaveV3Borrower(rpcUrl, "0x0000000000000000000000000000000000000001")
        println("LIQ_ENGINE_AAVE|ok=${aave.ok}|detail=${aave.detail}")
    }

    @Test
    fun liveProbeUserExecutorContract(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network checks", System.getenv("LIVE_SMOKE") == "1")
        val addr = "0x59b4663754b90b1019e7a00fd8ad784185b313d6"
        val rpc = com.example.network.BaseRpcClient()
        val engine = com.example.domain.BaseLiquidatorEngine(rpc)
        val probe = engine.probeExecutor(ChainConstants.DEFAULT_BASE_RPC_URL, addr)
        println("USER_EXEC_PROBE|ok=${probe.ok}|deployed=${probe.isDeployed}|bytes=${probe.codeBytes}|eth=${probe.ethBalance}|usdc=${probe.usdcBalance}|owner=${probe.ownerAddress}|ep=${probe.entryPointAddress}|batch=${probe.supportsExecuteBatch}|detail=${probe.detail}")
        val nonce = runCatching { rpc.getTransactionCount(ChainConstants.DEFAULT_BASE_RPC_URL, addr) }.getOrNull()
        val wethBalHex = runCatching {
            rpc.ethCall(ChainConstants.DEFAULT_BASE_RPC_URL, ChainConstants.WETH_ADDRESS_BASE, com.example.crypto.EthCrypto.encodeErc20BalanceOf(addr))
        }.getOrNull()
        val code = runCatching { rpc.getCode(ChainConstants.DEFAULT_BASE_RPC_URL, addr) }.getOrDefault("0x")
        println("USER_EXEC_EXTRA|nonce=$nonce|wethHex=$wethBalHex|codeLen=${code.length}|codeHead=${code.take(120)}")
        // Check common PUSH4 selectors present in bytecode
        val candidates = listOf(
            "owner()",
            "entryPoint()",
            "execute(address,uint256,bytes)",
            "executeBatch(address[],bytes[])",
            "executeBatch(address[],uint256[],bytes[])",
            "onMorphoLiquidate(uint256,bytes)",
            "onMorphoFlashLoan(uint256,bytes)",
            "executeOperation(address,uint256,uint256,address,bytes)",
            "executeOperation(address[],uint256[],uint256[],address,bytes)",
            "receiveFlashLoan(address[],uint256[],uint256[],bytes)",
            "liquidate((address,address,address,address,uint256),address,uint256,uint256,bytes)",
            "liquidate(address,address,address,uint256,bool)",
            "withdraw(address)",
            "withdrawToken(address)",
            "withdrawETH()",
            "withdraw(address,uint256)",
            "sweep(address)",
            "MORPHO()",
            "POOL()",
            "SWAP_ROUTER()",
            "FACTORY()"
        )
        val hits = candidates.mapNotNull { sig ->
            val sel = com.example.crypto.EthCrypto.toHex(
                com.example.crypto.EthCrypto.keccak256(sig.toByteArray(Charsets.UTF_8)).copyOfRange(0, 4),
                prefix = false
            )
            if (code.lowercase().contains("63$sel")) "$sig ($sel)" else null
        }
        println("USER_EXEC_SELECTORS|hits=${hits.joinToString("; ")}")

        // Extract all PUSH4 selectors from first 800 bytes (Solidity function dispatcher)
        val raw = code.removePrefix("0x").lowercase()
        val dispWindow = raw.take(1200)
        val dispSels = Regex("63([0-9a-f]{8})").findAll(dispWindow).map { "0x" + it.groupValues[1] }.distinct().toList()
        println("USER_EXEC_DISPATCHER|sels=${dispSels.joinToString(",")}")
        val client = okhttp3.OkHttpClient()
        if (dispSels.isNotEmpty()) {
            val lookupUrl = "https://api.openchain.xyz/signature-database/v1/lookup?function=${dispSels.joinToString(",")}&filter=true"
            runCatching {
                val req = okhttp3.Request.Builder().url(lookupUrl).get().build()
                client.newCall(req).execute().use { resp ->
                    println("USER_EXEC_OPENCHAIN|code=${resp.code}|body=${resp.body?.string()?.take(2500)}")
                }
            }
        }
        // Check owner wallet 0xce1e6dea28e99ce6b3a23b7206e25105411e806a balances & nonce on Base
        val owner = probe.ownerAddress.ifBlank { "0xce1e6dea28e99ce6b3a23b7206e25105411e806a" }
        val ownerEth = runCatching { rpc.getEthBalance(ChainConstants.DEFAULT_BASE_RPC_URL, owner) }.getOrNull()
        val ownerUsdc = runCatching { rpc.getUsdcBalance(ChainConstants.DEFAULT_BASE_RPC_URL, owner) }.getOrNull()
        val ownerWethHex = runCatching {
            rpc.ethCall(ChainConstants.DEFAULT_BASE_RPC_URL, ChainConstants.WETH_ADDRESS_BASE, com.example.crypto.EthCrypto.encodeErc20BalanceOf(owner))
        }.getOrNull()
        val ownerNonce = runCatching { rpc.getTransactionCount(ChainConstants.DEFAULT_BASE_RPC_URL, owner) }.getOrNull()
        println("USER_OWNER_BAL|addr=$owner|eth=$ownerEth|usdc=$ownerUsdc|wethHex=$ownerWethHex|nonce=$ownerNonce")

        suspend fun readAddr(sel: String): String {
            val h = runCatching { rpc.ethCall(ChainConstants.DEFAULT_BASE_RPC_URL, addr, sel) }.getOrDefault("")
            return if (h.length >= 66) "0x" + h.takeLast(40) else h
        }
        val opAddr = readAddr("0x570ca735")
        val profAddr = readAddr("0x355c8973")
        val aaveAddr = readAddr("0xa03e4bc3")
        val balVault = readAddr("0x158274a5")
        println("USER_EXEC_STATE|operator=$opAddr|profitReceiver=$profAddr|aavePool=$aaveAddr|balancerVault=$balVault")
        listOf("operator" to opAddr, "profitReceiver" to profAddr).distinctBy { it.second.lowercase() }.forEach { (label, w) ->
            if (ChainConstants.isValidEthAddress(w)) {
                val e = runCatching { rpc.getEthBalance(ChainConstants.DEFAULT_BASE_RPC_URL, w) }.getOrNull()
                val u = runCatching { rpc.getUsdcBalance(ChainConstants.DEFAULT_BASE_RPC_URL, w) }.getOrNull()
                val n = runCatching { rpc.getTransactionCount(ChainConstants.DEFAULT_BASE_RPC_URL, w) }.getOrNull()
                println("USER_ROLE_BAL|role=$label|addr=$w|eth=$e|usdc=$u|nonce=$n")
            }
        }
        // Check if Sourcify has verified ABI/source for this contract on Base (8453)
        runCatching {
            val req = okhttp3.Request.Builder().url("https://sourcify.dev/server/v2/contract/8453/$addr?fields=abi").get().build()
            client.newCall(req).execute().use { resp ->
                println("USER_EXEC_SOURCIFY|code=${resp.code}|body=${resp.body?.string()?.take(2000)}")
            }
        }
        // Also check Blockscout Base API for verified contract ABI / creator / tx history
        runCatching {
            val req = okhttp3.Request.Builder().url("https://base.blockscout.com/api/v2/smart-contracts/$addr").get().build()
            client.newCall(req).execute().use { resp ->
                println("USER_EXEC_BLOCKSCOUT|code=${resp.code}|body=${resp.body?.string()?.take(2000)}")
            }
        }
    }

    @Test
    fun liveFullOpportunityScan(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network checks", System.getenv("LIVE_SMOKE") == "1")
        val rpc = com.example.network.BaseRpcClient()
        val engine = com.example.domain.BaseLiquidatorEngine(rpc)
        val snap = engine.scanBaseLiquidations(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            walletAddress = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a",
            executorAddress = ChainConstants.DEFAULT_LIQUIDATOR_EXECUTOR,
            verifyTopOnChain = 8
        )
        println(
            "LIVE_SCAN|block=${snap.blockNumber}|gasGwei=${"%.5f".format(snap.gasPriceGwei)}" +
                "|ethUsd=${"%.2f".format(snap.ethPriceUsd)}|strikes=${snap.liveStrikeCount}" +
                "|armed=${snap.armedWatchCount}|radar=${snap.radarCount}|badDebtCut=${snap.badDebtFilteredCount}" +
                "|netPool=${"%.2f".format(snap.totalBonusPotentialUsd)}|latencyMs=${snap.scanLatencyMs}|err=${snap.error}"
        )
        println("LIVE_EXEC|deployed=${snap.executorDeployed}|detail=${snap.executorDetail}")
        snap.targets.take(15).forEachIndexed { i, t ->
            println(
                "LIVE_TARGET#${i + 1}|tier=${t.tier.label}|pair=${t.pairLabel}|hf=${"%.4f".format(t.healthFactor)}" +
                    "|distPct=${"%.2f".format(t.distanceToLiqPct)}|borrow=${"%.2f".format(t.borrowUsd)}" +
                    "|col=${"%.2f".format(t.collateralUsd)}|lifPct=${"%.2f".format(t.bonusPct)}" +
                    "|gross=${"%.2f".format(t.grossBonusUsd)}|slip=${"%.2f".format(t.estimatedSlippageUsd)}" +
                    "|gas=${"%.4f".format(t.estimatedGasUsd)}|net=${"%.2f".format(t.netProfitUsd)}" +
                    "|verified=${t.onChainVerified}|borrower=${t.borrower}|mkt=${t.marketId.take(14)}"
            )
        }
        // Also check the very closest-to-liquidation targets sorted purely by HF Asc
        println("--- CLOSEST TO HF 1.0 ---")
        snap.targets.sortedBy { it.healthFactor }.take(8).forEachIndexed { i, t ->
            println(
                "CLOSEST#${i + 1}|hf=${"%.4f".format(t.healthFactor)}|dist=${"%.2f".format(t.distanceToLiqPct)}%" +
                    "|pair=${t.pairLabel}|borrow=${"%.2f".format(t.borrowUsd)}|net=${"%.2f".format(t.netProfitUsd)}|borrower=${t.borrower}"
            )
        }
        // Check if ANY solvent position >= $1 is currently HF < 1.0
        val lowSnap = engine.scanBaseLiquidations(
            rpcUrl = ChainConstants.DEFAULT_BASE_RPC_URL,
            minBorrowUsd = 1.0,
            verifyTopOnChain = 0
        )
        val liveSub1 = lowSnap.targets.filter { it.healthFactor < 1.0 }
        println("SUB_1_CHECK|count=${liveSub1.size}")
        liveSub1.take(10).forEach { t ->
            println("  SUB1|hf=${"%.4f".format(t.healthFactor)}|pair=${t.pairLabel}|borrow=${"%.2f".format(t.borrowUsd)}|col=${"%.2f".format(t.collateralUsd)}|net=${"%.2f".format(t.netProfitUsd)}|borrower=${t.borrower}")
        }
        // Check live eth_call sim on top target
        snap.targets.firstOrNull()?.let { top ->
            val sim = engine.simulateLiquidationCall(
                ChainConstants.DEFAULT_BASE_RPC_URL,
                top,
                fromAddress = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a"
            )
            println("TOP_SIM|pair=${sim.pairLabel}|status=${sim.simulationStatus}|detail=${sim.simulationDetail}")
        }
        // Check live CoW Protocol Base auction orderflow
        val client = okhttp3.OkHttpClient()
        runCatching {
            val req = okhttp3.Request.Builder().url(ChainConstants.COW_BASE_AUCTION_URL).get().build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val orders = if (resp.isSuccessful) org.json.JSONObject(raw).optJSONArray("orders")?.length() ?: 0 else -1
                println("COW_BASE_AUCTION|code=${resp.code}|openOrders=$orders")
            }
        }
    }

    @Test
    fun liveDeepBaseUniverseProbe(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network checks", System.getenv("LIVE_SMOKE") == "1")
        val rpc = BaseRpcClient()
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()

        // 1. Morpho Blue: Check HF <= 1.05 with full market params (no dust crowding)
        val morphoQueries = listOf(
            "morpho_hf_05_100" to """{"query":"query { marketPositions(first: 100, orderBy: HealthFactor, orderDirection: Asc, where: { chainId_in: [8453], healthFactor_gte: 0.5, healthFactor_lte: 1.005, borrowShares_gte: \"1\" }) { items { healthFactor user { address } market { marketId lltv irmAddress oracle { address } loanAsset { address symbol decimals } collateralAsset { address symbol decimals } } state { borrowAssets borrowAssetsUsd borrowShares collateral collateralUsd } } } }"}""",
            "morpho_hf_lt1_desc" to """{"query":"query { marketPositions(first: 100, orderBy: HealthFactor, orderDirection: Desc, where: { chainId_in: [8453], healthFactor_gte: 0.01, healthFactor_lte: 1.0, borrowShares_gte: \"1\" }) { items { healthFactor user { address } market { marketId lltv irmAddress oracle { address } loanAsset { address symbol decimals } collateralAsset { address symbol decimals } } state { borrowAssets borrowAssetsUsd borrowShares collateral collateralUsd } } } }"}"""
        )
        for ((label, q) in morphoQueries) {
            runCatching {
                val req = Request.Builder().url(ChainConstants.MORPHO_GRAPHQL_URL).post(q.toRequestBody(jsonMedia)).build()
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val items = org.json.JSONObject(raw).optJSONObject("data")?.optJSONObject("marketPositions")?.optJSONArray("items")
                    val total = items?.length() ?: 0
                    println("$label|code=${resp.code}|total=$total|err=${if (items == null) raw.take(300) else ""}")
                    if (items != null) {
                        val engine = com.example.domain.BaseLiquidatorEngine(rpc)
                        var shown = 0
                        for (i in 0 until total) {
                            val it = items.getJSONObject(i)
                            val st = it.optJSONObject("state") ?: continue
                            val hf = it.optDouble("healthFactor", -1.0)
                            val bUsd = st.optDouble("borrowAssetsUsd", 0.0)
                            val cUsd = st.optDouble("collateralUsd", 0.0)
                            if (bUsd.isNaN() || cUsd.isNaN()) continue
                            val parsed = com.example.domain.BaseLiquidatorEngine.evaluateMorphoPosition(
                                item = it,
                                blockNumber = 0L,
                                estimatedGasUsd = 0.007,
                                minBorrowUsd = 0.50
                            )
                            if (bUsd >= 0.50 && cUsd > bUsd) {
                                val mkt = it.optJSONObject("market") ?: continue
                                val l = mkt.optJSONObject("loanAsset")?.optString("symbol")
                                val c = mkt.optJSONObject("collateralAsset")?.optString("symbol")
                                var simInfo = "not_parsed"
                                if (parsed != null) {
                                    val sim = engine.simulateLiquidationCall(
                                        "https://base-rpc.publicnode.com",
                                        parsed,
                                        fromAddress = "0xce1e6dea28e99ce6b3a23b7206e25105411e806a"
                                    )
                                    simInfo = "${sim.simulationStatus}:${sim.simulationDetail}"
                                }
                                println("  M_SOLVENT|hf=${"%.4f".format(hf)}|pair=$c/$l|bUsd=${"%.2f".format(bUsd)}|cUsd=${"%.2f".format(cUsd)}|parsed=${parsed != null}|net=${parsed?.netProfitUsd}|sim=$simInfo|user=${it.optJSONObject("user")?.optString("address")}")
                                shown++
                                if (shown >= 15) break
                            }
                        }
                    }
                }
            }.onFailure { println("$label|ERR=${it.message}") }
        }

        // 2. Inspect Aave V3 Base via RPC Borrow events (wider window when TEST_BASE_RPC_URL is provided)
        val customRpc = System.getenv("TEST_BASE_RPC_URL")?.takeIf { it.isNotBlank() }
        val rpcLogsUrl = customRpc ?: "https://base-rpc.publicnode.com"
        val block = rpc.getBaseKeeperTelemetry(rpcLogsUrl, "").blockNumber
        val lookbackBlocks = if (customRpc != null) 4000L else 400L
        println("BASE_BLOCK|$block|lookback=$lookbackBlocks")
        val aaveBorrowTopic = "0xb3d084820fb1a9decffb176436bd02558d15fac9b0ddfed8c465bc7359d7dce0"
        val fromBlockHex = "0x" + (block - lookbackBlocks).toString(16)
        val toBlockHex = "0x" + block.toString(16)
        val logsPayload = """{"jsonrpc":"2.0","id":1,"method":"eth_getLogs","params":[{"fromBlock":"$fromBlockHex","toBlock":"$toBlockHex","address":"${ChainConstants.BASE_AAVE_V3_POOL}","topics":["$aaveBorrowTopic"]}]}"""
        runCatching {
            val req = Request.Builder().url(rpcLogsUrl).post(logsPayload.toRequestBody(jsonMedia)).build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val arr = org.json.JSONObject(raw).optJSONArray("result")
                val users = mutableSetOf<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val topics = arr.getJSONObject(i).optJSONArray("topics") ?: continue
                        if (topics.length() >= 3) {
                            users += "0x" + topics.getString(2).takeLast(40)
                        }
                    }
                }
                println("AAVE_BORROW_LOGS|events=${arr?.length() ?: -1}|uniqueUsers=${users.size}|rawErr=${if (arr == null) raw.take(250) else ""}")
                val engine = com.example.domain.BaseLiquidatorEngine(rpc)
                for (u in users.take(20)) {
                    val chk = engine.checkAaveV3Borrower(rpcLogsUrl, u)
                    if (chk.totalDebtUsd > 1.0) {
                        println("  AAVE_USER|addr=$u|hf=${"%.4f".format(chk.healthFactor)}|debt=${"%.2f".format(chk.totalDebtUsd)}|col=${"%.2f".format(chk.totalCollateralUsd)}|liq=${chk.liquidatable}")
                    }
                }
            }
        }.onFailure { println("AAVE_LOGS_ERR|${it.message}") }

        // 3. Check Compound V3 (Base USDC & WETH Comets) recent events & isLiquidatable()
        val comets = listOf(
            "cUSDCv3" to "0xb125E6687d4313864e53df431d5425969c15Eb2F",
            "cWETHv3" to "0x46e6b214b524310239732D51387075E0e70970bf",
            "cUSDbCv3" to "0x9c4ec768c28520B50860ea7a15bd7213a9fF58bf"
        )
        val isLiqSel = com.example.crypto.EthCrypto.toHex(
            com.example.crypto.EthCrypto.keccak256("isLiquidatable(address)".toByteArray()).copyOfRange(0, 4)
        )
        for ((name, cometAddr) in comets) {
            runCatching {
                val p = """{"jsonrpc":"2.0","id":1,"method":"eth_getLogs","params":[{"fromBlock":"$fromBlockHex","toBlock":"$toBlockHex","address":"$cometAddr"}]}"""
                val req = Request.Builder().url(rpcLogsUrl).post(p.toRequestBody(jsonMedia)).build()
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val arr = org.json.JSONObject(raw).optJSONArray("result")
                    val addrs = mutableSetOf<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val topics = arr.getJSONObject(i).optJSONArray("topics") ?: continue
                            for (tIdx in 1 until topics.length()) {
                                val t = topics.getString(tIdx)
                                if (t.startsWith("0x000000000000000000000000") && t.length == 66) {
                                    addrs += "0x" + t.takeLast(40)
                                }
                            }
                        }
                    }
                    var liqFound = 0
                    for (a in addrs.take(25)) {
                        val callHex = isLiqSel + com.example.crypto.EthCrypto.toHex(com.example.crypto.EthCrypto.encodeAddress(a), prefix = false)
                        val res = runCatching { rpc.ethCall(rpcLogsUrl, cometAddr, callHex) }.getOrNull().orEmpty()
                        val isLiq = res.endsWith("1")
                        if (isLiq) {
                            liqFound++
                            println("  COMET_LIQ_HIT|$name|borrower=$a")
                        }
                    }
                    println("COMET_$name|events=${arr?.length() ?: -1}|accounts=${addrs.size}|liqHits=$liqFound|err=${if (arr == null) raw.take(150) else ""}")
                }
            }.onFailure { println("COMET_${name}_ERR|${it.message}") }
        }
    }

    @Test
    fun liveAuditRealRevenueOpportunities(): Unit = runBlocking {
        Assume.assumeTrue("Set LIVE_SMOKE=1 to run live network checks", System.getenv("LIVE_SMOKE") == "1")
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val rpc = BaseRpcClient(client)
        val engine = com.example.domain.BaseLiquidatorEngine(rpc, client)

        // 1. Introspect MarketPositionFilters to see if borrowAssetsUsd_gte / collateralUsd_gte exist!
        val filterIntrospect = """{"query":"query { __type(name: \"MarketPositionFilters\") { inputFields { name type { name kind ofType { name } } } } }"}"""
        runCatching {
            val req = Request.Builder().url(ChainConstants.MORPHO_GRAPHQL_URL).post(filterIntrospect.toRequestBody(jsonMedia)).build()
            client.newCall(req).execute().use { resp ->
                println("MORPHO_FILTERS|${resp.body?.string()?.take(2500)}")
            }
        }

        // 2. Paginate ALL Base Morpho positions with healthFactor_lte: 1.01 and borrowShares_gte: "1" (up to 1,000 items)
        val allSolventSub1 = mutableListOf<String>()
        var skip = 0
        var totalScanned = 0
        while (skip < 1000) {
            val q = """
                {"query":"query { marketPositions(first: 100, skip: $skip, orderBy: HealthFactor, orderDirection: Desc, where: { chainId_in: [8453], healthFactor_gte: 0.01, healthFactor_lte: 1.01, borrowShares_gte: \"1\" }) { items { healthFactor user { address } market { marketId lltv irmAddress oracle { address } loanAsset { address symbol decimals } collateralAsset { address symbol decimals } } state { borrowAssets borrowAssetsUsd borrowShares collateral collateralUsd } } } }"}
            """.trimIndent()
            val items = runCatching {
                val req = Request.Builder().url(ChainConstants.MORPHO_GRAPHQL_URL).post(q.toRequestBody(jsonMedia)).build()
                client.newCall(req).execute().use { resp ->
                    org.json.JSONObject(resp.body?.string().orEmpty())
                        .optJSONObject("data")?.optJSONObject("marketPositions")?.optJSONArray("items")
                }
            }.getOrNull() ?: break
            if (items.length() == 0) break
            totalScanned += items.length()
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i)
                val st = it.optJSONObject("state") ?: continue
                val hf = it.optDouble("healthFactor", 99.0)
                val bUsd = st.optDouble("borrowAssetsUsd", 0.0)
                val cUsd = st.optDouble("collateralUsd", 0.0)
                if (bUsd.isNaN() || cUsd.isNaN()) continue
                if (bUsd >= 0.25 && cUsd > bUsd) {
                    val mkt = it.optJSONObject("market") ?: continue
                    val la = mkt.optJSONObject("loanAsset")
                    val ca = mkt.optJSONObject("collateralAsset")
                    val user = it.optJSONObject("user")?.optString("address").orEmpty()
                    val colAddr = ca?.optString("address").orEmpty()
                    val loanAddr = la?.optString("address").orEmpty()
                    allSolventSub1 += "hf=${"%.4f".format(hf)}|pair=${ca?.optString("symbol")}/${la?.optString("symbol")}|bUsd=${"%.2f".format(bUsd)}|cUsd=${"%.2f".format(cUsd)}|colAddr=$colAddr|loanAddr=$loanAddr|user=$user"
                }
            }
            if (items.length() < 100) break
            skip += 100
        }
        println("MORPHO_PAGINATED_SCAN|totalScanned=$totalScanned|solventAbove25c=${allSolventSub1.size}")
        allSolventSub1.forEach { println("  PAG_SOLVENT|$it") }

        // 3. Check DexScreener + KyberSwap route for wbCOIN (0xDEc9...Fe8F or discovered colAddr) -> USDC
        val wbCoinAddrs = allSolventSub1.mapNotNull { line ->
            if ("wbCOIN" in line) line.substringAfter("colAddr=").substringBefore("|") else null
        }.distinct()
        for (tok in wbCoinAddrs) {
            runCatching {
                val req = Request.Builder().url("https://api.dexscreener.com/latest/dex/tokens/$tok").get().build()
                client.newCall(req).execute().use { resp ->
                    println("DEXSCREENER|$tok|code=${resp.code}|body=${resp.body?.string()?.take(1800)}")
                }
            }
            // KyberSwap aggregator route quote + build for selling ~0.003 wbCOIN -> USDC
            runCatching {
                val url = "https://aggregator-api.kyberswap.com/base/api/v1/routes?tokenIn=$tok&tokenOut=${ChainConstants.USDC_ADDRESS}&amountIn=3000000000000000"
                val req = Request.Builder().url(url).header("x-client-id", "baseagent").get().build()
                client.newCall(req).execute().use { resp ->
                    val routeRaw = resp.body?.string().orEmpty()
                    println("KYBER_QUOTE|$tok|code=${resp.code}|body=${routeRaw.take(800)}")
                    val routeSummary = org.json.JSONObject(routeRaw).optJSONObject("data")?.optJSONObject("routeSummary")
                    if (routeSummary != null) {
                        val buildPayload = org.json.JSONObject()
                            .put("routeSummary", routeSummary)
                            .put("sender", "0xce1e6dea28e99ce6b3a23b7206e25105411e806a")
                            .put("recipient", "0xce1e6dea28e99ce6b3a23b7206e25105411e806a")
                            .put("slippageTolerance", 150)
                            .toString()
                        val bReq = Request.Builder()
                            .url("https://aggregator-api.kyberswap.com/base/api/v1/route/build")
                            .header("x-client-id", "baseagent")
                            .post(buildPayload.toRequestBody(jsonMedia))
                            .build()
                        client.newCall(bReq).execute().use { bResp ->
                            val bRaw = bResp.body?.string().orEmpty()
                            val bData = org.json.JSONObject(bRaw).optJSONObject("data")
                            val rAddr = bData?.optString("routerAddress").orEmpty()
                            val keys = bData?.keys()?.asSequence()?.toList()?.joinToString(",")
                            println("KYBER_BUILD|$tok|code=${bResp.code}|router=$rAddr|keys=$keys|body=${bRaw.take(400)}")
                        }
                    }
                }
            }
        }

        // 4. Scan Aave V3 & Compound V3 Base across 3,000 blocks via publicnode (chunked by 1,000 blocks)
        val pubRpc = "https://base-rpc.publicnode.com"
        val curBlock = rpc.getBaseKeeperTelemetry(pubRpc, "").blockNumber
        println("PUB_BLOCK|$curBlock")
        val aaveBorrowTopic = "0xb3d084820fb1a9decffb176436bd02558d15fac9b0ddfed8c465bc7359d7dce0"
        val aaveUsers = mutableSetOf<String>()
        for (chunk in 0 until 3) {
            val toB = curBlock - (chunk * 950L)
            val fromB = toB - 949L
            val logs = runCatching {
                rpc.getLogs(pubRpc, ChainConstants.BASE_AAVE_V3_POOL, fromB, toB, listOf(aaveBorrowTopic))
            }.getOrNull()
            if (logs != null) {
                for (i in 0 until logs.length()) {
                    val topics = logs.getJSONObject(i).optJSONArray("topics") ?: continue
                    if (topics.length() >= 3) aaveUsers += "0x" + topics.getString(2).takeLast(40)
                }
            }
        }
        println("AAVE_3K_BLOCKS|uniqueBorrowers=${aaveUsers.size}")
        var aaveLiq = 0
        var aaveLowHf = 0
        for (u in aaveUsers.take(60)) {
            val chk = engine.checkAaveV3Borrower(pubRpc, u)
            if (chk.ok && chk.totalDebtUsd > 5.0 && chk.healthFactor <= 1.05) {
                aaveLowHf++
                if (chk.liquidatable) aaveLiq++
                println("  AAVE_HIT|addr=$u|hf=${"%.4f".format(chk.healthFactor)}|debt=${"%.2f".format(chk.totalDebtUsd)}|col=${"%.2f".format(chk.totalCollateralUsd)}|liq=${chk.liquidatable}")
            }
        }
        println("AAVE_SUMMARY|checked=${minOf(60, aaveUsers.size)}|hfUnder105=$aaveLowHf|liquidatable=$aaveLiq")

        val comets = listOf(
            "cUSDCv3" to "0xb125E6687d4313864e53df431d5425969c15Eb2F",
            "cWETHv3" to "0x46e6b214b524310239732D51387075E0e70970bf",
            "cUSDbCv3" to "0x9c4ec768c28520B50860ea7a15bd7213a9fF58bf",
            "cAEROv3" to "0x784B66939a4a9B5F58E38eD5cF06d1B49C88B4Db"
        )
        val isLiqSel = com.example.crypto.EthCrypto.toHex(
            com.example.crypto.EthCrypto.keccak256("isLiquidatable(address)".toByteArray()).copyOfRange(0, 4)
        )
        for ((cName, cAddr) in comets) {
            val accts = mutableSetOf<String>()
            for (chunk in 0 until 2) {
                val toB = curBlock - (chunk * 950L)
                val fromB = toB - 949L
                val logs = runCatching { rpc.getLogs(pubRpc, cAddr, fromB, toB) }.getOrNull() ?: continue
                for (i in 0 until logs.length()) {
                    val topics = logs.getJSONObject(i).optJSONArray("topics") ?: continue
                    for (tIdx in 1 until topics.length()) {
                        val t = topics.getString(tIdx)
                        if (t.startsWith("0x000000000000000000000000") && t.length == 66) {
                            accts += "0x" + t.takeLast(40)
                        }
                    }
                }
            }
            var liqHits = 0
            for (a in accts.take(50)) {
                val callHex = isLiqSel + com.example.crypto.EthCrypto.toHex(com.example.crypto.EthCrypto.encodeAddress(a), prefix = false)
                val res = runCatching { rpc.ethCall(pubRpc, cAddr, callHex) }.getOrNull().orEmpty()
                if (res.endsWith("1")) {
                    liqHits++
                    println("  COMET_LIQ_HIT|$cName|borrower=$a")
                }
            }
            println("COMET_2K|$cName|accounts=${accts.size}|checked=${minOf(50, accts.size)}|liqHits=$liqHits")
        }
    }
}


