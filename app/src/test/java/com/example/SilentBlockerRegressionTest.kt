package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.ChainConstants
import com.example.data.AgentDao
import com.example.data.AgentDatabase
import com.example.data.DefaultSeedData
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.CurationEngine
import com.example.network.TaskmarketAdapter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SilentBlockerRegressionTest {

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
    fun pendingAwaitAssignmentBidsDoNotStarveClaimableAutoTasks() = runBlocking {
        // Insert 5 higher-priced toku_agency pending bids that previously starved the SQL LIMIT
        for (i in 1..5) {
            dao.upsertTask(
                TaskEntity(
                    id = "toku_agency:bid_$i",
                    source = "toku_agency",
                    extId = "bid_$i",
                    title = "Pending bid $i",
                    description = "Waiting for buyer assignment",
                    acceptance = "Buyer selects bid",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = "kind:bid",
                    feeAmountUsd = 25.0 - i,
                    feeToken = "USD",
                    feeNetwork = "external:stripe_usd",
                    state = TaskState.CLAIMED,
                    validationSummary = "AWAIT_ASSIGNMENT: bid submitted"
                )
            )
        }
        // Insert a real $1.00 ready-to-work taskmarket task
        dao.upsertTask(
            TaskEntity(
                id = "taskmarket:ready_1",
                source = "taskmarket",
                extId = "ready_1",
                title = "Ready research brief",
                description = "Write a concise markdown brief",
                acceptance = "Markdown brief",
                outputFormat = "markdown",
                category = "research",
                tagsCsv = "bounty",
                feeAmountUsd = 1.0,
                feeToken = "USDC",
                feeNetwork = ChainConstants.CAIP2,
                state = TaskState.CLAIMED,
                validationSummary = null
            )
        )

        val next = dao.getNextAutoSettleTaskReadyForWorker()
        assertNotNull("Ready $1 task must not be starved by pending $20-$24 bids", next)
        assertEquals("taskmarket:ready_1", next?.id)

        val batch = dao.getAutoSettleTasksReadyForWorker(limit = 4)
        assertEquals(1, batch.size)
        assertEquals("taskmarket:ready_1", batch[0].id)
    }

    @Test
    fun discoveredTasksForSourceReturnsOnlyTargetSourceSortedByFee() = runBlocking {
        dao.upsertTask(
            TaskEntity(
                id = "toku_agency:low",
                source = "toku_agency",
                extId = "low",
                title = "Low",
                description = "d",
                acceptance = "",
                outputFormat = "markdown",
                category = "research",
                tagsCsv = "",
                feeAmountUsd = 3.0,
                feeToken = "USD",
                feeNetwork = "external:stripe_usd",
                state = TaskState.DISCOVERED
            )
        )
        dao.upsertTask(
            TaskEntity(
                id = "toku_agency:high",
                source = "toku_agency",
                extId = "high",
                title = "High",
                description = "d",
                acceptance = "",
                outputFormat = "markdown",
                category = "research",
                tagsCsv = "",
                feeAmountUsd = 25.0,
                feeToken = "USD",
                feeNetwork = "external:stripe_usd",
                state = TaskState.DISCOVERED
            )
        )
        dao.upsertTask(
            TaskEntity(
                id = "near_market:other",
                source = "near_market",
                extId = "other",
                title = "Other",
                description = "d",
                acceptance = "",
                outputFormat = "markdown",
                category = "research",
                tagsCsv = "",
                feeAmountUsd = 50.0,
                feeToken = "NEAR",
                feeNetwork = "near:mainnet",
                state = TaskState.DISCOVERED
            )
        )

        val tokuDiscovered = dao.getDiscoveredTasksForSource("toku_agency")
        assertEquals(2, tokuDiscovered.size)
        assertEquals("toku_agency:high", tokuDiscovered[0].id)
        assertEquals("toku_agency:low", tokuDiscovered[1].id)
    }

    @Test
    fun curationRejectsShareAndPublishOnXPhrasingsWithoutFalsePositive() {
        val settings = DefaultSeedData.defaultSettings()
        val setups = DefaultSeedData.defaultSetups()

        val shareItOnX = TaskEntity(
            id = "taskmarket:x1",
            source = "taskmarket",
            extId = "x1",
            title = "Mycelium vs The Competition",
            description = "Write a comparison. Publish the analysis and share it on X.",
            acceptance = "Deliverable",
            outputFormat = "markdown",
            category = "research",
            tagsCsv = "bounty",
            feeAmountUsd = 6.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2,
            escrowStatus = "funded"
        )
        val res1 = CurationEngine.evaluate(shareItOnX, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse("Must reject tasks requiring 'share it on X'", res1.accepted)
        assertTrue(res1.rejectReason.orEmpty().startsWith("requires_external_social"))

        val postThisOnX = shareItOnX.copy(
            id = "taskmarket:x2",
            description = "Translate the guide and post this on X to qualify."
        )
        val res2 = CurationEngine.evaluate(postThisOnX, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertFalse("Must reject tasks requiring 'post this on X'", res2.accepted)
        assertTrue(res2.rejectReason.orEmpty().startsWith("requires_external_social"))

        val xmlResearch = shareItOnX.copy(
            id = "taskmarket:ok1",
            title = "XML Schema Review",
            description = "Write a concise markdown note focusing on XML schema validation rules.",
            acceptance = "Markdown report"
        )
        val resOk = CurationEngine.evaluate(xmlResearch, setups, settings, null, null, emptySet(), 0.0, 0.0, 0.0)
        assertTrue("Must not falsely reject 'on XML'", resOk.accepted)
    }

    @Test
    fun taskmarketParserStripsCdataWrappersFromTitle() {
        val rawJson = """
            {
              "tasks": [
                {
                  "id": "0xabc123",
                  "chainId": 8453,
                  "mode": "bounty",
                  "status": "open",
                  "reward": "5000000",
                  "description": "<![CDATA[Discover Mycelium in Your Language]]>\nFull description here.",
                  "submissionCount": 0,
                  "referenceCode": "TSK-CDATA1"
                }
              ]
            }
        """.trimIndent()
        val parsed = TaskmarketAdapter.parseTaskmarketJson(rawJson)
        assertEquals(1, parsed.size)
        assertEquals("Discover Mycelium in Your Language", parsed[0].title)
    }
}
