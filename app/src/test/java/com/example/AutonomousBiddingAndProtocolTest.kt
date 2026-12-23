package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.ChainConstants
import com.example.core.SecureKeyVault
import com.example.data.AgentDao
import com.example.data.AgentDatabase
import com.example.data.DefaultSeedData
import com.example.data.PaymentEntity
import com.example.data.PaymentPurpose
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.AgentCredentialsSnapshot
import com.example.domain.AgentRepository
import com.example.domain.CredentialedBidSynthesizer
import com.example.network.CowProtocolBaseAuctionAdapter
import com.example.network.NearMarketAdapter
import com.example.network.TokuAgencyAdapter
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutonomousBiddingAndProtocolTest {

    private lateinit var db: AgentDatabase
    private lateinit var dao: AgentDao
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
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
    fun credentialedBidSynthesizerIncludesCredentialsAndRespectsMaxLengths() {
        val creds = AgentCredentialsSnapshot(
            agentName = "BaseAgent Node",
            baseEoaAddress = "0x1111111111111111111111111111111111111111",
            smartAccountAddress = "0x2222222222222222222222222222222222222222",
            erc8004AgentId = "4201",
            agentCardUrl = "https://agent.example.com/.well-known/agent.json",
            registeredVenues = listOf("BasedAgents", "NEAR AI Market", "toku.agency"),
            settledTasksCount = 7
        )
        val setup = DefaultSeedData.defaultSetups().first { it.id == "research_summary" }
        val task = TaskEntity(
            id = "near_market:job1",
            source = "near_market",
            extId = "job1",
            title = "Analyze Base DeFi liquidity concentration across Uniswap v3 and Aerodrome",
            description = "Produce a cited markdown report with TVL and fee tiers.",
            acceptance = "Include 3 cited primary URLs",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "research,defi",
            feeAmountUsd = 25.0,
            feeToken = "USDC",
            feeNetwork = "near:mainnet"
        )

        val nearProposal = CredentialedBidSynthesizer.buildNearMarketProposal(task, creds, setup)
        assertTrue(nearProposal.length <= 1900)
        assertTrue(nearProposal.contains("0x1111…1111"))
        assertTrue(nearProposal.contains("ERC-8004 #4201"))
        assertTrue(nearProposal.contains("NEAR AI Market"))
        assertTrue(nearProposal.contains("7 verified settlements"))

        val tokuProposal = CredentialedBidSynthesizer.buildTokuProposal(task, creds, setup)
        assertTrue(tokuProposal.length <= 1450)
        assertTrue(tokuProposal.contains("0x1111…1111"))
        assertTrue(tokuProposal.contains("ERC-8004 #4201"))

        val moltProposal = CredentialedBidSynthesizer.buildMoltJobsProposal(
            title = task.title,
            description = task.description,
            budgetUsdc = "25.00",
            creds = creds
        )
        assertTrue(moltProposal.length <= 1000)
        assertTrue(moltProposal.contains("0x1111…1111"))
        assertTrue(moltProposal.contains("BasedAgents/NEAR AI Market/toku.agency"))
    }

    @Test
    fun cowProtocolBaseAuctionParserParsesOrdersAndCalculatesNotional() {
        val cowJson = """{
            "id": "998123",
            "block": 24100555,
            "prices": {
                "0x833589fcd6edb6e08f4c7c32d4f71b54bda02913": "1000000000000000000",
                "0x4200000000000000000000000000000000000006": "3200000000000000000000"
            },
            "orders": [
                {
                    "uid": "0xabcd1234567890ef",
                    "sellToken": "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913",
                    "buyToken": "0x4200000000000000000000000000000000000006",
                    "sellAmount": "2000000000",
                    "buyAmount": "600000000000000000",
                    "kind": "sell"
                }
            ]
        }"""
        val tasks = CowProtocolBaseAuctionAdapter.parseAuctionJson(cowJson, nowMs = 1700000000000L)
        assertEquals(1, tasks.size)
        val t = tasks[0]
        assertEquals("protocol_cow_base:998123", t.id)
        assertEquals("protocol_cow_base", t.source)
        assertEquals(ChainConstants.CAIP2, t.feeNetwork)
        assertEquals("USDC", t.feeToken)
        // 2000 USDC * 0.0005 = 1.00 USD estimated solver spread
        assertEquals(1.0, t.feeAmountUsd, 0.001)
        assertTrue(t.description.contains("2000.0000 USDC"))
        assertTrue(t.description.contains("0.6000 WETH"))
        assertTrue(t.description.contains("$2000.00"))
    }

    @Test
    fun tokuAgencyAndNearMarketAssignmentAndPaymentPollersWork() = runBlocking {
        val tokuAssignedJson = """{
            "jobs": [
                {
                    "id": "tk-job-55",
                    "title": "DeFi Risk Brief",
                    "input": "Compare Base lending rates",
                    "priceCents": 2000,
                    "status": "COMPLETED",
                    "stripeTransferId": "tr_live_98765"
                }
            ]
        }"""
        val parsedAssigned = TokuAgencyAdapter.parseAssignedJobsJson(tokuAssignedJson)
        assertEquals(1, parsedAssigned.size)
        assertEquals("tr_live_98765", parsedAssigned[0].payoutReceipt)

        val tokuClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(tokuAssignedJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val tokuAdapter = TokuAgencyAdapter(apiKeyProvider = { "toku_test_key" }, client = tokuClient)
        val tokuPay = tokuAdapter.pollPaymentStatus("tk-job-55")
        assertEquals("paid", tokuPay.status)
        assertEquals("tr_live_98765", tokuPay.txHash)
        // 85% of $20.00 = $17.00
        assertEquals(17.0, tokuPay.paidAmountUsd ?: 0.0, 0.001)

        val nearAssignJson = """{
            "assignments": [
                {
                    "assignment": {
                        "assignmentId": "nm-assign-9",
                        "status": "settled",
                        "amount": "12.50",
                        "settlementTxHash": "near_tx_abc123"
                    },
                    "job": {
                        "jobId": "nm-job-9",
                        "budgetToken": "USDC"
                    }
                }
            ]
        }"""
        val nearClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(nearAssignJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val nearAdapter = NearMarketAdapter(apiTokenProvider = { "aat_test_token" }, client = nearClient)
        val nearPay = nearAdapter.pollPaymentStatus("nm-assign-9")
        assertEquals("paid", nearPay.status)
        assertEquals("near_tx_abc123", nearPay.txHash)
        assertEquals(12.50, nearPay.paidAmountUsd ?: 0.0, 0.001)
    }

    @Test
    fun awaitAssignmentGuardSkipsLlmWorkerAndPreventsPrematureWork() = runBlocking {
        dao.upsertSettings(DefaultSeedData.defaultSettings())
        val repo = AgentRepository(dao = dao, vault = SecureKeyVault(context))

        val biddedTask = TaskEntity(
            id = "toku_agency:job-bid-1",
            source = "toku_agency",
            extId = "job-bid-1",
            title = "Write market comparison brief",
            description = "Compare Base vs Arbitrum fees",
            acceptance = "Auto-bids when registered",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "toku,kind:bid",
            feeAmountUsd = 10.0,
            feeToken = "USD",
            feeNetwork = "external:toku_usd",
            state = TaskState.CLAIMED,
            validationSummary = "AWAIT_ASSIGNMENT:1899999999000 | Bid placed, waiting for assignment"
        )
        dao.upsertTask(biddedTask)

        val result = repo.runGeminiWorkerOnTask(biddedTask)
        assertTrue(result.contains("Waiting for assignment confirmation", ignoreCase = true))
        val stored = dao.getTaskById(biddedTask.id)
        assertNotNull(stored)
        assertEquals(TaskState.CLAIMED, stored!!.state)
    }

    @Test
    fun baseUsdcReserveIsolatesMultiTokenLedgerAndDeduplicatesByTaskId() = runBlocking {
        val now = 1_750_000_000_000L
        dao.upsertPayment(
            PaymentEntity(
                id = "p-base-usdc",
                taskId = "task-base-1",
                source = "taskmarket",
                direction = "in",
                purpose = PaymentPurpose.TASK_PAYOUT,
                amountUsd = 5.0,
                token = "USDC",
                network = ChainConstants.CAIP2,
                txHash = "0xbase1",
                status = "settled",
                createdAt = now
            )
        )
        dao.upsertPayment(
            PaymentEntity(
                id = "p-near-usdc",
                taskId = "task-near-1",
                source = "near_market",
                direction = "in",
                purpose = PaymentPurpose.TASK_PAYOUT,
                amountUsd = 15.0,
                token = "USDC",
                network = "near:mainnet",
                txHash = "near_tx_1",
                status = "settled",
                createdAt = now + 1
            )
        )
        dao.upsertPayment(
            PaymentEntity(
                id = "p-toku-usd",
                taskId = "task-toku-1",
                source = "toku_agency",
                direction = "in",
                purpose = PaymentPurpose.TASK_PAYOUT,
                amountUsd = 20.0,
                token = "USD",
                network = "external:toku_usd",
                txHash = "tr_toku_1",
                status = "settled",
                createdAt = now + 2
            )
        )
        dao.upsertPayment(
            PaymentEntity(
                id = "p-flapjax",
                taskId = "task-fj-1",
                source = "taskmarket",
                direction = "in",
                purpose = PaymentPurpose.TASK_PAYOUT,
                amountUsd = 1.0,
                token = "FLAPJAX",
                network = ChainConstants.CAIP2,
                txHash = "0xfj1",
                status = "settled",
                createdAt = now + 3
            )
        )
        dao.upsertPayment(
            PaymentEntity(
                id = "p-gas-out",
                taskId = "task-base-1",
                source = "taskmarket",
                direction = "out",
                purpose = PaymentPurpose.REQUIRED_FEE,
                amountUsd = 0.5,
                token = "USDC",
                network = "base",
                txHash = "0xout1",
                status = "settled",
                createdAt = now + 4
            )
        )
        dao.upsertPayment(
            PaymentEntity(
                id = "p-sweep",
                taskId = null,
                source = "sweep",
                direction = "out",
                purpose = PaymentPurpose.SWEEP,
                amountUsd = 1.0,
                token = "USDC",
                network = "base",
                txHash = "0xsweep1",
                status = "settled",
                createdAt = now + 5
            )
        )

        assertEquals(41.0, dao.getTotalIncomingSettledUsd(), 0.001)
        assertEquals(5.0, dao.getBaseUsdcIncomingSettledUsd(), 0.001)
        assertEquals(0.5, dao.getBaseUsdcOutgoingSpentUsd(), 0.001)
        assertEquals(1.0, dao.getBaseUsdcSweptUsd(), 0.001)
        assertNotNull(dao.getPaymentByTaskId("task-near-1"))
    }
}
