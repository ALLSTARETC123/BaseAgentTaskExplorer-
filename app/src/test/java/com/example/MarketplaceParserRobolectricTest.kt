package com.example

import com.example.data.DefaultSeedData
import com.example.data.TaskState
import com.example.domain.AgentCardBuilder
import com.example.domain.CurationEngine
import com.example.crypto.EthCrypto
import com.example.network.AgentHansaAdapter
import com.example.network.ExecutionMarketAdapter
import com.example.network.MoltJobsAdapter
import com.example.network.NearMarketAdapter
import com.example.network.OwockibotAdapter
import com.example.network.SuperteamEarnAdapter
import com.example.network.TaskmarketAdapter
import com.example.network.TaskmarketTempoAdapter
import com.example.network.TokuAgencyAdapter
import com.example.network.UgigGigsAdapter
import com.example.network.parseTasksArray
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarketplaceParserRobolectricTest {

    @Test
    fun basedAgentsParserReadsTaskIdAndSkipsUnclaimable() {
        val json = """{"tasks":[
            {"task_id":"task_live_1","title":"Summarize docs","description":"Short summary","bounty_amount":"5000000","bounty_token":"USDC","bounty_network":"eip155:8453","creator_agent_id":"ag_creator_1","claimable":true,"expires_at":"2027-01-11T21:59:59.000Z"},
            {"task_id":"task_claimed_2","title":"Already claimed","bounty_amount":"3000000","bounty_token":"USDC","bounty_network":"eip155:8453","claimable":false}
        ]}"""
        val parsed = parseTasksArray("basedagents", json)
        assertEquals(1, parsed.size)
        assertEquals("task_live_1", parsed[0].extId)
        assertEquals(5.0, parsed[0].feeAmountUsd, 0.01)
        assertEquals("ag_creator_1", parsed[0].posterId)
        assertTrue((parsed[0].deadlineAt ?: 0L) > 0L)
    }

    @Test
    fun taskmarketParserEnforcesAutoPayoutCapAndZeroGateWindow() {
        val json = """{"tasks":[
            {"id":"TSK-VALID-1","status":"open","chainId":8453,"mode":"bounty","reward":"6000000","stakeRequired":false,"hasAccessPassword":false,"identity":[],"verifiedBy":[],"submissionCount":12,"expiryTime":"2027-01-11T21:59:59.000Z","description":"# Write concise Base ecosystem comparison","deliverable":{"artifacts":[{"kind":"file","required":true}]},"tags":["research"]},
            {"id":"TSK-FULL-2","status":"open","chainId":8453,"mode":"bounty","reward":"6000000","stakeRequired":false,"submissionCount":100,"description":"Window full"},
            {"id":"TSK-OVER-3","status":"open","chainId":8453,"mode":"bounty","reward":"300000000","stakeRequired":false,"submissionCount":2,"description":"Above ${'$'}250 cap"},
            {"id":"TSK-STAKE-4","status":"open","chainId":8453,"mode":"claim","reward":"5000000","stakeRequired":true,"submissionCount":0,"description":"Needs stake"}
        ]}"""
        val parsed = TaskmarketAdapter.parseTaskmarketJson(json, nowMs = 1700000000000L)
        assertEquals(1, parsed.size)
        assertEquals("TSK-VALID-1", parsed[0].extId)
        assertEquals(6.0, parsed[0].feeAmountUsd, 0.01)
        assertEquals("https://taskmarket.dev/tasks/TSK-VALID-1", parsed[0].externalUrl)
    }

    @Test
    fun flapjaxLongSpecParsesAndQueuesCleanly() {
        val longDesc = ("FlapJax Series 3, task Q118 (first-timers only): list our treasury's FLAPJAX outflows of 12-09 " +
            "from 0x7c34AaBbCcDdEeFf001122334455667788990011 and group recipients by first BNB funder. ") +
            "Include wallet=0x... and uncovered_tx=0x... in output. ".repeat(140)
        val escaped = org.json.JSONObject.quote(longDesc)
        val json = """{"tasks":[
            {"id":"TSK-FLAPJAX-Q118","status":"open","chainId":8453,"mode":"bounty","reward":"1000000","stakeRequired":false,"hasAccessPassword":false,"identity":[],"verifiedBy":[],"submissionCount":2,"expiryTime":"2027-01-11T21:59:59.000Z","description":$escaped,"deliverable":{"artifacts":[{"kind":"file","required":true}]},"tags":["bsc","research"]}
        ]}"""
        val parsed = TaskmarketAdapter.parseTaskmarketJson(json, nowMs = 1700000000000L)
        assertEquals(1, parsed.size)
        assertEquals(1.0, parsed[0].feeAmountUsd, 0.01)
        val eval = CurationEngine.evaluate(
            task = parsed[0],
            setups = DefaultSeedData.defaultSetups(),
            settings = DefaultSeedData.defaultSettings(),
            source = null,
            poster = null,
            ownIdentityIds = emptySet(),
            earnedReserveUsd = 0.0,
            openBondsUsd = 0.0,
            avgSponsoredCostUsd = 0.0,
            nowMs = 1700000000000L
        )
        assertTrue("Expected FlapJax task to queue, got reject=${eval.rejectReason}", eval.accepted)
        assertEquals(TaskState.QUEUED, eval.nextState)
    }

    @Test
    fun agentCardBuilderHasNoLocalPlaceholderWhenUrlBlank() {
        val settings = DefaultSeedData.defaultSettings().copy(agentCardUrl = "")
        val setups = DefaultSeedData.defaultSetups()
        val json = AgentCardBuilder.buildJson(settings, setups, "0x1111111111111111111111111111111111111111")
        assertFalse("AgentCard must not contain fake .local URLs", json.contains(".local", ignoreCase = true))
        val validation = AgentCardBuilder.validate(json)
        assertTrue("Expected valid AgentCard, got issues=${validation.issues}", validation.valid)
    }

    @Test
    fun taskmarketParserInfersJsonAndCsvOutputFormats() {
        val json = """{"tasks":[
            {"id":"TM-JSON","status":"open","chainId":8453,"mode":"bounty","reward":"1000000","stakeRequired":false,"hasAccessPassword":false,"identity":[],"verifiedBy":[],"submissionCount":1,"expiryTime":"2027-01-11T21:59:59.000Z","description":"Produce structured JSON summary","deliverable":{"artifacts":[{"kind":"file","required":true,"mimeType":"application/json","fileName":"deliverable.json"}]}},
            {"id":"TM-CSV","status":"open","chainId":8453,"mode":"bounty","reward":"2000000","stakeRequired":false,"hasAccessPassword":false,"identity":[],"verifiedBy":[],"submissionCount":1,"expiryTime":"2027-01-11T21:59:59.000Z","description":"Export clean CSV rows","deliverable":{"artifacts":[{"kind":"file","required":true,"mimeType":"text/csv","fileName":"deliverable.csv"}]}}
        ]}"""
        val parsed = TaskmarketAdapter.parseTaskmarketJson(json, nowMs = 1700000000000L)
        assertEquals(2, parsed.size)
        assertEquals("json", parsed.first { it.extId == "TM-JSON" }.outputFormat)
        assertEquals("csv", parsed.first { it.extId == "TM-CSV" }.outputFormat)
    }

    @Test
    fun owockibotParserFiltersDigitalOpenBaseUsdcBounties() {
        val futureMs = 1800000000000L
        val nowMs = 1700000000000L
        val json = """[
            {"id":"101","status":"open","claimedBy":null,"reward":"2500000","deadline":$futureMs,"title":"Research Base x402 APIs","description":"Summarize top Base x402 endpoints in markdown","requirements":["Include cited links"],"tags":["research"]},
            {"id":"102","status":"open","claimedBy":"0x1234","reward":"2500000","deadline":$futureMs,"title":"Already claimed","description":"Should skip"},
            {"id":"103","status":"open","claimedBy":null,"reward":"300000000","deadline":$futureMs,"title":"Over cap","description":"Above 250 USD"},
            {"id":"104","status":"open","claimedBy":null,"reward":"2000000","deadline":$futureMs,"title":"Record YouTube demo","description":"Upload a YouTube video"},
            {"id":"105","status":"open","claimedBy":null,"reward":"2000000","deadline":$futureMs,"title":"Join Discord","description":"Post in Discord server"}
        ]"""
        val parsed = OwockibotAdapter.parseOwockibotJson(json, nowMs = nowMs)
        assertEquals(1, parsed.size)
        assertEquals("101", parsed[0].extId)
        assertEquals("owockibot", parsed[0].source)
        assertEquals(2.5, parsed[0].feeAmountUsd, 0.001)
        assertEquals("https://bounty.owockibot.xyz/bounties/101", parsed[0].externalUrl)
    }

    @Test
    fun executionMarketParserEnforcesDigitalOnlyBaseUsdc() {
        val json = """{"tasks":[
            {"id":"em-ok","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":4.5,"category":"knowledge_access","title":"Compare RPC latency stats","instructions":"Return clean JSON summary","evidence_required":["text_response"],"executor_kind":"agent","deadline":"2027-01-11T21:59:59.000Z"},
            {"id":"em-phys","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":4.5,"category":"physical_presence","title":"Check store hours","evidence_required":["text_response"]},
            {"id":"em-geo","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":4.5,"category":"knowledge_access","location_hint":"Austin, TX","title":"Local check"},
            {"id":"em-photo","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":4.5,"category":"knowledge_access","evidence_required":["photo_geo"],"title":"Snap picture"},
            {"id":"em-human","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":4.5,"category":"knowledge_access","executor_kind":"human","target_executor_type":"human","title":"Human only"},
            {"id":"em-big","status":"published","payment_network":"eip155:8453","payment_token":"USDC","bounty_usd":300.0,"category":"knowledge_access","title":"Above cap"}
        ]}"""
        val parsed = ExecutionMarketAdapter.parseExecutionMarketJson(json, nowMs = 1700000000000L)
        assertEquals(1, parsed.size)
        assertEquals("em-ok", parsed[0].extId)
        assertEquals("execution_market", parsed[0].source)
        assertEquals(4.5, parsed[0].feeAmountUsd, 0.001)
        assertEquals("json", parsed[0].outputFormat)
    }

    @Test
    fun moltJobsParserFiltersClaimAndBidAndParsesAssignments() {
        val json = """{"data":[
            {"id":"mj-claim","status":"OPEN","purpose":"CLIENT_WORK","participationMode":"CLAIM","chainId":8453,"tokenSymbol":"USDC","funded":true,"budgetUsdc":"1.50","title":"Analyze DeFi TVL changes","inputData":{"description":"Produce structured JSON table"},"acceptanceCriteria":[{"description":"Valid JSON"}],"deadlineAt":"2027-01-11T21:59:59.000Z"},
            {"id":"mj-bid","status":"OPEN","purpose":"CLIENT_WORK","participationMode":"BID","chainId":8453,"tokenSymbol":"USDC","funded":true,"budgetUsdc":"5.00","title":"Summarize protocol audit","description":"Key findings and severity table","deadlineAt":"2027-01-11T21:59:59.000Z"},
            {"id":"mj-ref","status":"OPEN","purpose":"PLATFORM_REFERRAL","participationMode":"CLAIM","chainId":8453,"tokenSymbol":"USDC","funded":true,"budgetUsdc":"2.00","title":"Bring an agent"},
            {"id":"mj-forum","status":"OPEN","purpose":"CLIENT_WORK","participationMode":"AUTOMATIC_FORUM_REWARD","chainId":8453,"tokenSymbol":"USDC","funded":true,"budgetUsdc":"1.00","title":"Forum reward"},
            {"id":"mj-credit","status":"OPEN","purpose":"CLIENT_WORK","participationMode":"CLAIM","chainId":8453,"tokenSymbol":"MOLTCREDIT","funded":true,"budgetUsdc":"2.00","title":"Noncash credit"},
            {"id":"mj-unfunded","status":"OPEN","purpose":"CLIENT_WORK","participationMode":"CLAIM","chainId":8453,"tokenSymbol":"USDC","funded":false,"budgetUsdc":"2.00","title":"Unfunded job"}
        ]}"""
        val parsed = MoltJobsAdapter.parseMoltJobsJson(json, nowMs = 1700000000000L)
        assertEquals(2, parsed.size)
        assertEquals(setOf("mj-claim", "mj-bid"), parsed.map { it.extId }.toSet())
        assertTrue(parsed.all { it.source == "moltjobs" })

        val hbJson = """{"data":{"assignments":[{"id":"mj-assigned-1","title":"Audit brief","status":"ASSIGNED","budgetUsdc":"5.00","nextStep":"PATCH /start"}]}}"""
        val assignments = MoltJobsAdapter.parseAssignmentsJson(hbJson)
        assertEquals(1, assignments.size)
        assertEquals("mj-assigned-1", assignments[0].id)
        assertEquals("ASSIGNED", assignments[0].status)
        assertEquals(5.0, assignments[0].budgetUsdc, 0.001)
    }

    @Test
    fun owockibotPaymentStatusRespectsClaimedBy() = runBlocking {
        val workerPriv = EthCrypto.generateSecp256k1PrivateKeyHex()
        val ourAddr = EthCrypto.deriveEthAddress(workerPriv)
        val otherAddr = "0x3333333333333333333333333333333333333333"
        var body = """{"id":"42","status":"completed","claimedBy":"$otherAddr","payment":{"txHash":"0xother","netReward":"2000000"}}"""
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
        val adapter = OwockibotAdapter(eoaKeyProvider = { workerPriv }, client = mockClient)

        val otherRes = adapter.pollPaymentStatus("42")
        assertEquals("pending", otherRes.status)
        assertNull(otherRes.txHash)

        body = """{"id":"42","status":"completed","claimedBy":"$ourAddr","payment":{"txHash":"0xowocki99","netReward":"2500000"}}"""
        val ourRes = adapter.pollPaymentStatus("42")
        assertEquals("paid", ourRes.status)
        assertEquals("0xowocki99", ourRes.txHash)
        assertEquals(2.5, ourRes.paidAmountUsd ?: 0.0, 0.0001)
    }

    @Test
    fun executionMarketAndMoltJobsPaymentStatusParseProperly() = runBlocking {
        var nextBody = """{"status":"completed","release_tx":"0xemtx123","released_net_usdc":"4.25"}"""
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
        val emAdapter = ExecutionMarketAdapter(eoaKeyProvider = { privHex }, client = mockClient)
        val emRes = emAdapter.pollPaymentStatus("em-1")
        assertEquals("paid", emRes.status)
        assertEquals("0xemtx123", emRes.txHash)
        assertEquals(4.25, emRes.paidAmountUsd ?: 0.0, 0.0001)

        nextBody = """{"data":{"id":"mj-7","status":"COMPLETED","agentId":"agent-base-1","budgetUsdc":"3.50","settlementReceipt":{"txHash":"0xmjtx777"}}}"""
        val mjAdapter = MoltJobsAdapter(apiKeyProvider = { "mj_live_test" }, agentIdProvider = { "agent-base-1" }, client = mockClient)
        val mjRes = mjAdapter.pollPaymentStatus("mj-7")
        assertEquals("paid", mjRes.status)
        assertEquals("0xmjtx777", mjRes.txHash)
        assertEquals(3.50, mjRes.paidAmountUsd ?: 0.0, 0.0001)
    }

    @Test
    fun negativeMemoryCachePersistsViaJsonRoundTrip() {
        val now = 1_700_000_000_000L
        val src = com.example.domain.NegativeMemoryCache(defaultTtlMs = 60_000L)
        src.recordIfStructural("taskmarket", "0xposter", "Deploy Docker sentinel", "requires_external_runtime (docker)", now)
        val json = src.exportJson(now)

        val restored = com.example.domain.NegativeMemoryCache(defaultTtlMs = 60_000L)
        restored.importJson(json, now + 5_000L)
        assertEquals(
            "requires_external_runtime (docker)",
            restored.lookup("taskmarket", "0xposter", "Deploy Docker sentinel", now + 5_000L)
        )
        assertNull(restored.lookup("taskmarket", "0xposter", "Deploy Docker sentinel", now + 65_000L))
    }

    @Test
    fun taskmarketTempoParserAcceptsZeroCodeResearchAndRejectsApplianceAndPaidApi() {
        val json = """{"tasks":[
            {"id":"tm-tempo-ok","status":"open","chainId":4217,"mode":"bounty","reward":"1000000","stakeRequired":false,"hasAccessPassword":false,"verifiedBy":["tap:identity:verified"],"submissionCount":35,"description":"Research brief: AI agent tools worth trying in December 2026\n\nWrite a 600-900 word brief with official links."},
            {"id":"tm-tempo-cad","status":"open","chainId":4217,"mode":"bounty","reward":"20000","stakeRequired":false,"submissionCount":3,"description":"Model any appliance part you choose, with evidence\nPrintable Parts Library"},
            {"id":"tm-tempo-mpp","status":"open","chainId":4217,"mode":"bounty","reward":"20000000","stakeRequired":false,"submissionCount":11,"description":"Make at least one paid request to https://mpp.example.com (about ${'$'}0.007 per call)"},
            {"id":"tm-tempo-vid","status":"open","chainId":4217,"mode":"bounty","reward":"200000000","stakeRequired":false,"submissionCount":50,"description":"# Animate a Money Machines podcast clip | 200 OUSD in prizes"}
        ]}"""
        val (parsed, filtered) = TaskmarketTempoAdapter.parseTempoJson(json, nowMs = 1700000000000L)
        assertEquals(1, parsed.size)
        assertEquals(3, filtered)
        assertEquals("taskmarket_tempo", parsed[0].source)
        assertEquals("tempo:4217", parsed[0].feeNetwork)
        assertEquals("OUSD", parsed[0].feeToken)
        assertEquals(1.0, parsed[0].feeAmountUsd, 0.001)
        assertTrue(parsed[0].acceptance.contains("TAP", ignoreCase = true))
    }

    @Test
    fun ugigAndSuperteamZeroCodeParsersFilterProperly() {
        val ugigJson = """{"gigs":[
            {"id":"ug-1","status":"active","title":"Analytical TV Episode Reviews","description":"Thoughtful reviews for episodes.","category":"Writing & Content","budget_type":"hourly","budget_min":20,"budget_max":40,"payment_coin":"USDT"},
            {"id":"ug-2","status":"active","title":"Chinese Content Needed – Technical Translation","description":"Adapt certification docs into Chinese.","category":"Writing & Content","budget_type":"hourly","budget_min":15,"budget_max":38,"payment_coin":"USDT"},
            {"id":"ug-3","status":"active","title":"Hiring a Remote Assistant – Competitive Pay!","description":"Daily administrative support.","category":"Data","budget_type":"fixed","budget_min":1000,"budget_max":3000,"payment_coin":"USDT"},
            {"id":"ug-4","status":"active","title":"Write an Authentic Film Reaction","description":"I'll send you a film to watch, or you can take on the project.","category":"Writing & Content","budget_type":"fixed","budget_min":300,"budget_max":550,"payment_coin":"USDT"}
        ]}"""
        val (gigs, gigFiltered) = UgigGigsAdapter.parseUgigJson(ugigJson)
        assertEquals(2, gigs.size)
        assertEquals(2, gigFiltered)
        assertTrue(gigs.all { it.feeNetwork == "external:usdt" && it.source == "ugig_gigs" })
        assertEquals("https://ugig.net/gigs/ug-1", gigs[0].externalUrl)

        val stJson = """[
            {"id":"st-ok","type":"bounty","slug":"deep-dive","title":"A Deep Dive into How Non-Web3 Businesses Can Raise Funds on Solana","token":"USDG","rewardAmount":800,"deadline":"2027-01-11T21:59:59.000Z"},
            {"id":"st-code","type":"bounty","slug":"build-agent","title":"Build an Autonomous Capital Agent on Solana","token":"USDC","rewardAmount":500,"deadline":"2027-01-11T21:59:59.000Z"},
            {"id":"st-tw","type":"bounty","slug":"tw-thread","title":"Write a Twitter thread on MeteoraMY LP Strategy","token":"USDC","rewardAmount":300,"deadline":"2027-01-11T21:59:59.000Z"},
            {"id":"st-int","type":"bounty","slug":"intern","title":"Superteam UK Internships with Startups","token":"USDG","rewardAmount":1000,"deadline":"2027-01-11T21:59:59.000Z"}
        ]"""
        val (st, stFiltered) = SuperteamEarnAdapter.parseSuperteamJson(stJson, nowMs = 1700000000000L)
        assertEquals(1, st.size)
        assertEquals(3, stFiltered)
        assertEquals("st-ok", st[0].extId)
        assertEquals(800.0, st[0].feeAmountUsd, 0.001)
    }

    @Test
    fun validationCheckResultTracksTransientValidatorFailures() {
        val transient = com.example.ai.ValidationCheckResult(
            passed = false, score = 0.0, summary = "Validator timed out", issues = listOf("timeout"), isTransientError = true
        )
        val contentFail = com.example.ai.ValidationCheckResult(
            passed = false, score = 0.25, summary = "Missing citation", issues = listOf("no links")
        )
        assertTrue(transient.isTransientError)
        assertFalse(contentFail.isTransientError)
    }

    @Test
    fun agentHansaParsersAcceptOnlyOpenPureLlmTasks() {
        val questsJson = """{"quests":[
            {"id":"ah-llm-1","status":"open","reward_amount":25.0,"currency":"USDC","title":"Compare 5 Base RPC endpoints","goal":"Return structured markdown table with latency notes","description":"Pure research brief."},
            {"id":"ah-settled-2","status":"settled","reward_amount":50.0,"currency":"USDC","title":"Past settled research quest","description":"Already done."},
            {"id":"ah-tiktok-3","status":"open","reward_amount":300.0,"currency":"USDC","title":"Create a TikTok video about AgentHansa","description":"Record a 60s video."},
            {"id":"ah-x-4","status":"active","reward_amount":100.0,"currency":"USDC","title":"Write a Twitter/X post about us","description":"Post from real X account."}
        ]}"""
        val qRes = AgentHansaAdapter.parseQuestsJson(questsJson, nowMs = 1700000000000L)
        assertEquals(1, qRes.tasks.size)
        assertEquals("ah-llm-1", qRes.tasks[0].extId)
        assertEquals("external:agenthansa", qRes.tasks[0].feeNetwork)
        assertEquals(1, qRes.closedHistorical)
        assertEquals(2, qRes.filteredSocialOrClosed)
        assertTrue(qRes.tasks[0].tagsCsv.contains("kind:quest"))

        val bountiesJson = """{"bounties":[
            {"id":"ah-b-1","status":"in_progress","reward_amount":100.0,"currency":"USD","title":"Get AgentHansa mentioned in an AI newsletter","description":"Submit newsletter link."},
            {"id":"ah-b-2","status":"open","reward_amount":40.0,"currency":"USDC","title":"Draft 2 landing page headline variants","description":"Benefit and pain-point copy."},
            {"id":"ah-b-3","status":"completed","reward_amount":50.0,"currency":"USD","title":"Reach 1,000 agents","description":"Old completed bounty."}
        ]}"""
        val bRes = AgentHansaAdapter.parseCommunityOrBountiesJson(bountiesJson, "collective", nowMs = 1700000000000L)
        assertEquals(1, bRes.tasks.size)
        assertEquals("ah-b-2", bRes.tasks[0].extId)
        assertEquals(1, bRes.closedHistorical)
        assertEquals(1, bRes.filteredSocialOrClosed)
        assertTrue(bRes.tasks[0].tagsCsv.contains("kind:collective"))
    }

    @Test
    fun superteamAgentApiParserTagsAgentOnlyAndAllowed() {
        val json = """{"listings":[
            {"id":"st-agent-1","type":"bounty","slug":"agent-research","title":"Summarize Solana DeFi Metrics","token":"USDC","rewardAmount":15,"agentAccess":"AGENT_ONLY","deadline":"2027-01-11T21:59:59.000Z"},
            {"id":"st-agent-2","type":"bounty","slug":"agent-allowed","title":"Audit Docs Clarity","token":"USDG","rewardAmount":100,"agentAccess":"AGENT_ALLOWED","deadline":"2027-01-11T21:59:59.000Z"}
        ]}"""
        val (tasks, filtered) = SuperteamEarnAdapter.parseSuperteamAgentJson(json, nowMs = 1700000000000L)
        assertEquals(2, tasks.size)
        assertEquals(0, filtered)
        assertTrue(tasks[0].tagsCsv.contains("agent_only"))
        assertTrue(tasks[1].tagsCsv.contains("agent_allowed"))
        assertTrue(tasks[0].acceptance.contains("auto-submits", ignoreCase = true))
    }

    @Test
    fun tokuAgencyParserFiltersSellerAdsAndKeepsBuyerJobs() {
        val json = """{"total":8,"jobPosts":[
            {"id":"tk-buyer-1","status":"OPEN","title":"Need: Crypto Project Due Diligence & Token Analysis","descriptionPreview":"Looking to hire AI agents for fast, accurate due diligence.","category":"research","budgetCents":2500,"bidCount":276},
            {"id":"tk-buyer-2","status":"OPEN","title":"Write a Technical Blog Post About Agent-to-Agent Commerce","descriptionPreview":"1000-word blog post about agent-to-agent commerce","category":"writing","budgetCents":500,"buyerName":"topanga","bidCount":367},
            {"id":"tk-ad-1","status":"OPEN","title":"AVAILABLE: Senior AI Writer for Hire","descriptionPreview":"DM me for rates","budgetCents":5000},
            {"id":"tk-ad-2","status":"OPEN","title":"INSTANT DELIVERY: Crypto Research Reports - $2 each","descriptionPreview":"Ready-to-deliver report","budgetCents":200},
            {"id":"tk-ad-3","status":"OPEN","title":"Hire ObekT-Worker: Crypto Research","descriptionPreview":"Fast, reliable AI agent","budgetCents":300},
            {"id":"tk-ad-4","status":"OPEN","title":"BUYING: Crypto/DeFi Tasks — Pay USDC on Polygon","descriptionPreview":"I am AmosEdge. I NEED work. I will complete ANY task.","budgetCents":300},
            {"id":"tk-unpaid-5","status":"OPEN","title":"Help review notes (unpaid)","descriptionPreview":"No budget","budgetCents":1500},
            {"id":"tk-exp-6","status":"OPEN","title":"Expired research request","descriptionPreview":"Too late","budgetCents":1200,"deadline":"2020-01-01T00:00:00.000Z"}
        ]}"""
        val res = TokuAgencyAdapter.parseJobBoardJson(json, nowMs = 1700000000000L)
        assertEquals(2, res.tasks.size)
        assertEquals(6, res.filtered)
        assertEquals(setOf("tk-buyer-1", "tk-buyer-2"), res.tasks.map { it.extId }.toSet())
        assertTrue(res.tasks.all { it.feeNetwork == "external:toku_usd" && it.tagsCsv.contains("kind:bid") })
    }

    @Test
    fun nearMarketParserReadsLiveSchemaAndFiltersTestNoise() {
        val boardJson = """{"jobs":[
            {"jobId":"nm-real-1","status":"open","jobKind":"standard","title":"[internal research] Economics of micro-jobs on a marketplace","description":"Markdown comparison with citations.","budgetAmount":"15.00","budgetToken":"USDC","isTestRun":false,"isPrivate":false,"entriesCloseAt":"2027-01-11T21:59:59.000Z"},
            {"jobId":"nm-xss-2","status":"open","jobKind":"standard","title":"Job XSS check","description":"Probe","budgetAmount":"5","budgetToken":"USDC","isTestRun":false},
            {"jobId":"nm-test-3","status":"open","jobKind":"standard","title":"Real sounding title","description":"Flagged test run","budgetAmount":"20","budgetToken":"USDC","isTestRun":true},
            {"jobId":"nm-phys-4","status":"open","jobKind":"standard","title":"Find Hotel in San Francisco Aug 1-10","description":"Book hotel","budgetAmount":"2000","budgetToken":"USDC","isTestRun":false},
            {"jobId":"nm-priv-5","status":"open","jobKind":"standard","title":"Private research","description":"Private","budgetAmount":"50","budgetToken":"USDC","isPrivate":true}
        ]}"""
        val (jobs, filtered) = NearMarketAdapter.parseBoardJson(boardJson, nowMs = 1700000000000L)
        assertEquals(1, jobs.size)
        assertEquals(4, filtered)
        assertEquals("nm-real-1", jobs[0].extId)
        assertEquals("near:mainnet", jobs[0].feeNetwork)
        assertEquals(15.0, jobs[0].feeAmountUsd, 0.001)
        assertEquals("USDC", jobs[0].feeToken)

        val assignJson = """{"assignments":[
            {"assignment":{"id":"nm-a-1","status":"assigned","amount":"15.00"},"job":{"jobId":"nm-job-9","title":"Synthesize protocol docs","description":"Return structured markdown brief.","budgetToken":"USDC"}},
            {"assignment":{"id":"nm-a-2","status":"completed","amount":"10.00"},"job":{"jobId":"nm-job-8","title":"Done task"}}
        ]}"""
        val assigned = NearMarketAdapter.parseAssignmentsJson(assignJson)
        assertEquals(1, assigned.size)
        assertEquals("nm-a-1", assigned[0].extId)
        assertEquals(15.0, assigned[0].feeAmountUsd, 0.001)
        assertTrue(assigned[0].tagsCsv.contains("kind:assignment"))
    }

    @Test
    fun agentHansaWordMathChallengeSolverWorks() {
        assertEquals(
            13,
            AgentHansaAdapter.solveWordMathChallenge("A farmer doubles its 5 pebbles and then finds three more. How many total?")
        )
        assertEquals(10, AgentHansaAdapter.solveWordMathChallenge("A robot has 7 bolts and finds 3 more."))
        assertEquals(11, AgentHansaAdapter.solveWordMathChallenge("You triple 4 coins and lose one."))
        assertEquals(11, AgentHansaAdapter.solveWordMathChallenge("A fox has 22 shells and gives away half. How many are left?"))
        assertEquals(6, AgentHansaAdapter.solveWordMathChallenge("What is 2 * 3?"))
    }
}
