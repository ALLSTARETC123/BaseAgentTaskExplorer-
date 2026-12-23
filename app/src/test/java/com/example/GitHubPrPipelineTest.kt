package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.GitHubPrSolver
import com.example.data.AgentDao
import com.example.data.AgentDatabase
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.GitHubBountyCoordinator
import com.example.network.GitHubIssueRef
import com.example.network.GitHubPrExecutor
import com.example.network.GitHubRepoInspection
import com.example.network.GitHubRepoInspector
import com.example.network.RepoFileContent
import com.example.network.RepoFileEdit
import com.example.network.RepoPatchProposal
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GitHubPrPipelineTest {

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
    fun preFlightConflictDetectionBlocksCompetingPrsAndClaims() {
        val noComments = JSONArray()
        val competingPulls = JSONArray().put(
            JSONObject().put("number", 88).put("title", "fix: handle null parser (#42)").put("body", "Closes #42")
        )
        val (blockedPr, detailPr, _) = GitHubRepoInspector.analyzeCommentsAndPulls(42, noComments, competingPulls)
        assertTrue(blockedPr)
        assertTrue(detailPr.contains("#88"))

        val claimComments = JSONArray().put(
            JSONObject()
                .put("user", JSONObject().put("login", "dev_alice").put("type", "User"))
                .put("body", "/attempt")
        )
        val (blockedClaim, detailClaim, _) = GitHubRepoInspector.analyzeCommentsAndPulls(42, claimComments, JSONArray())
        assertTrue(blockedClaim)
        assertTrue(detailClaim.contains("@dev_alice"))

        val maintainerComments = JSONArray().put(
            JSONObject()
                .put("user", JSONObject().put("login", "maintainer_bob").put("type", "User"))
                .put("body", "Make sure empty array inputs return 0 instead of throwing.")
        )
        val (blockedOk, _, hints) = GitHubRepoInspector.analyzeCommentsAndPulls(42, maintainerComments, JSONArray())
        assertFalse(blockedOk)
        assertEquals(1, hints.size)
        assertTrue(hints[0].contains("empty array"))
    }

    @Test
    fun fileLocalizationSelectsMentionedFilesAndSiblingTests() {
        val tree = listOf(
            "node_modules/pkg/parser.ts",
            ".github/workflows/ci.yml",
            "assets/logo.png",
            "src/auth/tokenValidator.ts",
            "src/auth/tokenValidator.test.ts",
            "src/index.ts",
            "README.md"
        ).filterNot { GitHubRepoInspector.isIgnoredTreePath(it) }

        assertFalse(tree.any { it.startsWith("node_modules/") || it.endsWith(".png") })
        val selected = GitHubRepoInspector.selectCandidateFiles(
            issueTitle = "tokenValidator.ts throws on expired JWT",
            issueBody = "Please check src/auth/tokenValidator.ts expiration comparison.",
            hints = emptyList(),
            treePaths = tree,
            maxFiles = 4
        )
        assertTrue(selected.contains("src/auth/tokenValidator.ts"))
        assertTrue(selected.contains("src/auth/tokenValidator.test.ts"))
    }

    @Test
    fun rigorGateRejectsPhantomSlopAndUnbalancedBracesAndAcceptsExactPatch() {
        val executor = GitHubPrExecutor()
        val realContent = """
            export function parseFee(raw: string): number {
              if (!raw) return 0;
              return Number(raw);
            }
        """.trimIndent()
        val hydrated = mapOf(
            "src/fee.ts" to RepoFileContent("src/fee.ts", "sha1", realContent, realContent.length)
        )
        val tree = listOf("src/fee.ts", "package.json")

        // 1) Phantom file rejection
        val phantom = RepoPatchProposal(
            executable = true,
            confidence = 0.9,
            prTitle = "fix: fee",
            prBody = "Detailed fix description covering edge cases and tests.",
            edits = listOf(RepoFileEdit("src/nonexistent.ts", "modify", "anything here", "new code"))
        )
        val phantomRes = executor.verifyAndMaterialize(phantom, hydrated, tree)
        assertFalse(phantomRes.passed)
        assertTrue(phantomRes.blockingIssues.any { "not hydrated" in it })

        // 2) Slop marker rejection
        val slop = RepoPatchProposal(
            executable = true,
            confidence = 0.9,
            prTitle = "fix: fee",
            prBody = "Detailed fix description covering edge cases and tests.",
            edits = listOf(RepoFileEdit("src/fee.ts", "modify", "if (!raw) return 0;", "// ... existing code ...\n  if (!raw) return 0;"))
        )
        val slopRes = executor.verifyAndMaterialize(slop, hydrated, tree)
        assertFalse(slopRes.passed)
        assertTrue(slopRes.blockingIssues.any { "Anti-slop" in it })

        // 3) Unbalanced brace rejection
        val brokenBrace = RepoPatchProposal(
            executable = true,
            confidence = 0.9,
            prTitle = "fix: fee",
            prBody = "Detailed fix description covering edge cases and tests.",
            edits = listOf(RepoFileEdit("src/fee.ts", "modify", "if (!raw) return 0;", "if (!raw) { return 0;"))
        )
        val braceRes = executor.verifyAndMaterialize(brokenBrace, hydrated, tree)
        assertFalse(braceRes.passed)
        assertTrue(braceRes.blockingIssues.any { "Unbalanced" in it || "delimiter" in it })

        // 4) Clean surgical modify + sibling test file create -> PASS
        val clean = RepoPatchProposal(
            executable = true,
            confidence = 0.92,
            prTitle = "fix: reject NaN in parseFee",
            prBody = "Fixes NaN leakage when parseFee receives non-numeric strings and adds unit test coverage.",
            edits = listOf(
                RepoFileEdit(
                    path = "src/fee.ts",
                    action = "modify",
                    searchBlock = "  if (!raw) return 0;\n  return Number(raw);",
                    replaceBlock = "  if (!raw) return 0;\n  const parsed = Number(raw);\n  return Number.isFinite(parsed) ? parsed : 0;"
                ),
                RepoFileEdit(
                    path = "src/fee.test.ts",
                    action = "create",
                    searchBlock = "",
                    replaceBlock = "import { parseFee } from './fee';\ntest('handles invalid', () => expect(parseFee('abc')).toBe(0));\n"
                )
            )
        )
        val cleanRes = executor.verifyAndMaterialize(clean, hydrated, tree)
        assertTrue(cleanRes.passed)
        assertTrue(cleanRes.score >= 0.85)
        assertEquals(2, cleanRes.materializedChanges.size)
        assertTrue(cleanRes.combinedDiffPreview.contains("Number.isFinite(parsed)"))
    }

    @Test
    fun atomicGitTreesSubmissionCreatesOneCommitWithDcoAndOpensPr() = runBlocking {
        var capturedCommitMsg = ""
        var capturedPrHead = ""
        var capturedPrBody = ""

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                val method = req.method
                val reqBody = req.body?.let { b ->
                    val buf = Buffer()
                    b.writeTo(buf)
                    buf.readUtf8()
                }.orEmpty()

                val jsonResp = when {
                    method == "GET" && url.endsWith("/user") ->
                        """{"login":"botdev","name":"Bot Dev","email":"botdev@users.noreply.github.com"}"""
                    method == "GET" && url.contains("/git/ref/heads/main") ->
                        """{"object":{"sha":"basecommit111111"}}"""
                    method == "GET" && url.contains("/git/commits/basecommit111111") ->
                        """{"tree":{"sha":"basetree222222"}}"""
                    method == "POST" && url.endsWith("/forks") ->
                        """{"full_name":"botdev/demo-repo"}"""
                    method == "POST" && url.endsWith("/git/blobs") ->
                        """{"sha":"blobsha333333"}"""
                    method == "POST" && url.endsWith("/git/trees") ->
                        """{"sha":"newtreesha444444"}"""
                    method == "POST" && url.endsWith("/git/commits") -> {
                        capturedCommitMsg = JSONObject(reqBody).optString("message")
                        """{"sha":"newcommitsha555555"}"""
                    }
                    method == "POST" && url.endsWith("/git/refs") ->
                        """{"ref":"refs/heads/fix/issue-9-newcom"}"""
                    method == "POST" && url.endsWith("/pulls") -> {
                        val obj = JSONObject(reqBody)
                        capturedPrHead = obj.optString("head")
                        capturedPrBody = obj.optString("body")
                        """{"number":107,"html_url":"https://github.com/acme/demo-repo/pull/107"}"""
                    }
                    else -> """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(jsonResp.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val executor = GitHubPrExecutor(mockClient)
        val src = "const x = 1;\n"
        val hydrated = mapOf("index.js" to RepoFileContent("index.js", "s1", src, src.length))
        val proposal = RepoPatchProposal(
            executable = true,
            confidence = 0.90,
            rootCause = "Incorrect constant",
            commitMessage = "fix: update constant x",
            prTitle = "fix: update constant x",
            prBody = "Updates constant x cleanly to resolve issue #9.",
            testStrategy = "Verified JS delimiter balance statically.",
            edits = listOf(RepoFileEdit("index.js", "modify", "const x = 1;", "const x = 2;"))
        )
        val rigor = executor.verifyAndMaterialize(proposal, hydrated, listOf("index.js"))
        assertTrue(rigor.passed)

        val inspection = GitHubRepoInspection(
            ref = GitHubIssueRef("acme", "demo-repo", 9, "https://github.com/acme/demo-repo/issues/9"),
            defaultBranch = "main",
            primaryLanguage = "JavaScript",
            archived = false,
            hasPushPermission = false,
            issueState = "open",
            issueTitle = "Wrong constant",
            issueBody = "Change 1 to 2",
            labels = emptyList(),
            assignees = emptyList(),
            competingPrDetected = false,
            competingPrDetail = "",
            dcoRequired = true,
            maintainerHints = emptyList(),
            workflowCommands = emptyList(),
            governanceSummary = "",
            treePaths = listOf("index.js"),
            hydratedFiles = hydrated
        )
        val res = executor.submitPullRequest(inspection, proposal, rigor, "ghp_test_token")
        assertTrue(res.ok)
        assertEquals(107, res.prNumber)
        assertEquals("https://github.com/acme/demo-repo/pull/107", res.prUrl)
        assertTrue(capturedCommitMsg.contains("Signed-off-by: Bot Dev <botdev@users.noreply.github.com>"))
        assertTrue(capturedPrHead.startsWith("botdev:fix/issue-9-"))
        assertTrue(capturedPrBody.contains("Closes #9"))
    }

    @Test
    fun mergedOpirePrSettlesExternalLedgerWithoutInflatingBaseUsdc() = runBlocking {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = when {
                    url.endsWith("/pulls/15") ->
                        """{"state":"closed","merged":true,"head":{"sha":"abc123"},"comments":1,"review_comments":2}"""
                    url.contains("/check-runs") ->
                        """{"check_runs":[{"status":"completed","conclusion":"success"}]}"""
                    else -> """{}"""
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

        val inspector = GitHubRepoInspector(mockClient)
        val coordinator = GitHubBountyCoordinator(
            dao = dao,
            inspector = inspector,
            executor = GitHubPrExecutor(mockClient),
            solver = GitHubPrSolver(),
            logger = { _, _, _, _ -> }
        )

        dao.upsertTask(
            TaskEntity(
                id = "opire:op-1",
                source = "opire",
                extId = "op-1",
                title = "Fix pagination offset bug",
                description = "Escrowed Opire bounty",
                acceptance = "Merge PR",
                outputFormat = "code",
                category = "code",
                tagsCsv = "opire,escrowed",
                feeAmountUsd = 75.0,
                feeToken = "USD",
                feeNetwork = "external:github",
                escrowStatus = "escrowed",
                state = TaskState.DELIVERED,
                txHash = "https://github.com/acme/app/pull/15",
                externalUrl = "https://github.com/acme/app/issues/14",
                validationSummary = "RIGOR PASS (0.91): 2 file(s)"
            )
        )

        coordinator.pollOpenPrStatuses("ghp_test")
        val updated = dao.getTaskById("opire:op-1")!!
        assertEquals(TaskState.SETTLED, updated.state)
        assertEquals(75.0, dao.getTotalIncomingSettledUsd(), 0.001)
        assertEquals(0.0, dao.getBaseUsdcIncomingSettledUsd(), 0.001)
    }

    @Test
    fun truncatedFileGuardBlocksPartialPrOverwriteAndDaoQueuesOpireFirst() = runBlocking {
        val executor = GitHubPrExecutor()
        val bigSrc = "export function ok(): string {\n  // ignore comment {\n  return `val {ok}`;\n}\n"
        val truncFile = RepoFileContent(
            path = "src/big.ts",
            sha = "abc",
            content = bigSrc,
            sizeBytes = 120_000,
            isTruncated = true
        )
        val proposal = RepoPatchProposal(
            executable = true,
            confidence = 0.9,
            prTitle = "fix: tweak return value",
            prBody = "Updates return string cleanly after verifying template literal handling.",
            edits = listOf(RepoFileEdit("src/big.ts", "modify", "  return `val {ok}`;", "  return `val {fixed}`;"))
        )
        val inspectPass = executor.verifyAndMaterialize(
            proposal,
            mapOf("src/big.ts" to truncFile),
            listOf("src/big.ts"),
            requireUntruncated = false
        )
        assertTrue("Expected non-push check to pass with warning on comment/backtick braces", inspectPass.passed)

        val pushBlocked = executor.verifyAndMaterialize(
            proposal,
            mapOf("src/big.ts" to truncFile),
            listOf("src/big.ts"),
            requireUntruncated = true
        )
        assertFalse("Expected requireUntruncated=true to block overwriting a truncated file", pushBlocked.passed)
        assertTrue(pushBlocked.blockingIssues.any { "exceeds fetch limit" in it })

        dao.upsertTask(
            TaskEntity(
                id = "github_bounties:g1",
                source = "github_bounties",
                extId = "g1",
                title = "Fix regex",
                description = "Desc",
                acceptance = "Merge PR",
                outputFormat = "code",
                category = "code",
                tagsCsv = "github",
                feeAmountUsd = 100.0,
                feeToken = "USD",
                feeNetwork = "external:github",
                state = TaskState.CLAIMED
            )
        )
        dao.upsertTask(
            TaskEntity(
                id = "opire:o1",
                source = "opire",
                extId = "o1",
                title = "Fix offset",
                description = "Desc",
                acceptance = "Merge PR",
                outputFormat = "code",
                category = "code",
                tagsCsv = "opire",
                feeAmountUsd = 50.0,
                feeToken = "USD",
                feeNetwork = "external:usd",
                state = TaskState.CLAIMED
            )
        )
        val staged = dao.getClaimedGitHubTasksReadyForWorker(limit = 2)
        assertEquals(2, staged.size)
        assertEquals("opire", staged[0].source)
        assertEquals(2, dao.countActiveGitHubBountyTasks())
    }
}
