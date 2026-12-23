package com.example.domain

import com.example.ai.DeterministicTaskWorker
import com.example.ai.GitHubPrSolver
import com.example.data.AgentDao
import com.example.data.DeliveryEntity
import com.example.data.PaymentEntity
import com.example.data.PaymentPurpose
import com.example.data.RunEntity
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.network.GitHubPrExecutor
import com.example.network.GitHubRepoInspection
import com.example.network.GitHubRepoInspector
import com.example.network.RepoFileEdit
import com.example.network.RepoPatchProposal
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Coordinates the multi-stage GitHub/Opire PR workflow:
 * 1) Live repo inspection, open-PR/claim conflict check & real file hydration
 * 2) Adaptive 2nd-hop hydration + hedged surgical patch synthesis
 * 3) Deterministic rigor gate verification + adversarial maintainer critique
 * 4) Atomic Git Tree commit + PR submission + live CI/merge tracking
 */
class GitHubBountyCoordinator(
    private val dao: AgentDao,
    private val inspector: GitHubRepoInspector = GitHubRepoInspector(),
    private val executor: GitHubPrExecutor = GitHubPrExecutor(),
    private val solver: GitHubPrSolver = GitHubPrSolver(),
    private val logger: suspend (source: String, action: String, result: String, errorText: String?) -> Unit
) {

    fun isEligibleGitHubBounty(task: TaskEntity): Boolean =
        task.source in setOf("github_bounties", "opire") &&
            inspector.parseIssueUrl(task.externalUrl) != null

    suspend fun solveWithRigor(
        task: TaskEntity,
        githubToken: String?,
        autoOpenPrWhenReady: Boolean
    ): String {
        val start = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        dao.upsertTask(task.copy(state = TaskState.WORKING, updatedAt = start))

        val inspectRes = inspector.inspectIssueAndRepo(task.externalUrl, githubToken)
        var inspection = inspectRes.getOrElse { err ->
            val msg = err.message ?: "GitHub repo inspection failed"
            if (isTransientMsg(msg)) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        validationSummary = "TRANSIENT: $msg",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                logger(task.source, "github_inspect", "transient", msg)
                return msg
            }
            dao.upsertTask(
                task.copy(
                    state = TaskState.REJECTED,
                    rejectReason = "github_inspect_failed",
                    validationSummary = "ABORTED: $msg",
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger(task.source, "github_inspect", "blocked", msg)
            return msg
        }

        if (inspection.blockReason != null) {
            val reason = inspection.blockReason.orEmpty()
            dao.upsertTask(
                task.copy(
                    state = TaskState.REJECTED,
                    rejectReason = if (inspection.competingPrDetected) "competing_pr_or_claim" else "github_preflight_blocked",
                    validationSummary = "PREFLIGHT BLOCKED: $reason",
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger(task.source, "github_preflight", "rejected", reason)
            return "Blocked before burning tokens: $reason"
        }

        val priorFeedback = task.validationSummary?.takeIf {
            task.retryCount > 0 && !it.startsWith("TRANSIENT")
        }
        dao.upsertRun(
            RunEntity(runId, task.id, "github_pr_rigor", "gemini-4-hydrogen", start, null, 0, 0, 0.0, "running", "Repo-grounded patch + rigor audit on ${inspection.ref.owner}/${inspection.ref.repo}#${inspection.ref.issueNumber}")
        )
        logger(task.source, "github_solve", "hydrating", "${inspection.hydratedFiles.size} files in ${inspection.ref.owner}/${inspection.ref.repo}")

        var patchRes = solver.generateSurgicalPatch(inspection, priorFeedback)
        var proposal = patchRes.getOrElse { err ->
            val msg = err.message ?: "Patch generation error"
            return handleWorkerFailure(task, runId, start, msg)
        }

        // Adaptive 2nd-hop hydration if solver requested additional files from the real tree
        val missingRequested = proposal.requestedPaths
            .map { it.trim().removePrefix("/") }
            .filter { it.isNotBlank() && it !in inspection.hydratedFiles && it in inspection.treePaths }
            .take(3)
        if ((!proposal.executable || proposal.edits.isEmpty()) && missingRequested.isNotEmpty()) {
            val extraFiles = inspector.fetchFiles(
                owner = inspection.ref.owner,
                repo = inspection.ref.repo,
                branch = inspection.defaultBranch,
                paths = missingRequested,
                githubToken = githubToken
            )
            if (extraFiles.isNotEmpty()) {
                inspection = inspection.copy(hydratedFiles = inspection.hydratedFiles + extraFiles)
                logger(task.source, "github_hydrate_hop2", "fetched", extraFiles.keys.joinToString(", "))
                patchRes = solver.generateSurgicalPatch(inspection, priorFeedback)
                proposal = patchRes.getOrElse { err ->
                    return handleWorkerFailure(task, runId, start, err.message ?: "Patch 2nd-hop error")
                }
            }
        }

        val rigor = executor.verifyAndMaterialize(proposal, inspection.hydratedFiles, inspection.treePaths)
        if (!rigor.passed) {
            val blockList = rigor.blockingIssues.joinToString("; ")
            if (!proposal.executable && proposal.requestedPaths.isEmpty()) {
                dao.upsertRun(RunEntity(runId, task.id, "github_pr_rigor", "gemini-4-hydrogen", start, System.currentTimeMillis(), 0, 0, 0.0, "invalid", blockList))
                dao.upsertTask(
                    task.copy(
                        state = TaskState.REJECTED,
                        rejectReason = "insufficient_repo_context",
                        validationSummary = "SOLVER BLOCKED: $blockList",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                logger(task.source, "github_solve", "non_executable", blockList)
                return "Non-executable on real repo: $blockList"
            }
            return handleRigorRetry(task, runId, start, "Rigor gate failed: $blockList")
        }

        // Adversarial Staff-Engineer diff review before exposing PR
        dao.upsertTask(task.copy(state = TaskState.VALIDATING, workOutput = formatDiffPreview(inspection, proposal, rigor.combinedDiffPreview, rigor.score, rigor.warnings), updatedAt = System.currentTimeMillis()))
        val critique = solver.critiquePatch(inspection, proposal, rigor)
        if (!critique.passed) {
            if (critique.isTransientError) {
                val planJson = serializePlan(task.rawJson, proposal, inspection.defaultBranch, rigor.score)
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        workOutput = formatDiffPreview(inspection, proposal, rigor.combinedDiffPreview, rigor.score, rigor.warnings),
                        rawJson = planJson,
                        validationSummary = "TRANSIENT_VALIDATOR: ${critique.summary}",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                return "Saved patch preserved — reviewer blip will retry"
            }
            val critiqueNotes = (listOf(critique.summary) + critique.issues).filter { it.isNotBlank() }.joinToString("; ")
            return handleRigorRetry(task, runId, start, "Adversarial PR review failed (${String.format(Locale.US, "%.2f", critique.score)}): $critiqueNotes")
        }

        val combinedRigor = minOf(rigor.score, critique.score).coerceIn(0.0, 1.0)
        val preview = formatDiffPreview(inspection, proposal, rigor.combinedDiffPreview, combinedRigor, rigor.warnings)
        val planJson = serializePlan(task.rawJson, proposal, inspection.defaultBranch, combinedRigor)
        val summary = "RIGOR PASS (${String.format(Locale.US, "%.2f", combinedRigor)}): ${rigor.materializedChanges.size} file(s) • ${critique.summary}"

        dao.upsertRun(
            RunEntity(
                id = runId,
                taskId = task.id,
                setupId = "github_pr_rigor",
                modelName = "gemini-4-hydrogen",
                startedAt = start,
                endedAt = System.currentTimeMillis(),
                tokensIn = 3500,
                tokensOut = 1500,
                costUsd = 0.0,
                outcome = "valid",
                summary = summary
            )
        )

        val readyTask = task.copy(
            state = TaskState.DELIVERED,
            workOutput = preview,
            rawJson = planJson,
            validationSummary = summary,
            updatedAt = System.currentTimeMillis()
        )
        dao.upsertTask(readyTask)
        dao.upsertDelivery(
            DeliveryEntity(
                id = UUID.randomUUID().toString(),
                taskId = task.id,
                round = task.retryCount + 1,
                payloadPreview = preview.take(240),
                receipt = "verified_pr_bundle:${String.format(Locale.US, "%.2f", combinedRigor)}",
                submittedAt = System.currentTimeMillis()
            )
        )
        logger(task.source, "github_rigor_pass", "ready (${rigor.materializedChanges.size} files, score=${String.format(Locale.US, "%.2f", combinedRigor)})", null)

        val cleanToken = githubToken?.trim().orEmpty()
        if (autoOpenPrWhenReady && cleanToken.isNotEmpty() && combinedRigor >= 0.80) {
            return submitStoredPr(readyTask, cleanToken, asDraft = false)
        }
        return if (cleanToken.isEmpty()) {
            "Verified PR patch ready (${String.format(Locale.US, "%.2f", combinedRigor)}) — add GITHUB_TOKEN in Config → Secrets to open PR in 1 tap"
        } else {
            "Verified PR patch ready (${String.format(Locale.US, "%.2f", combinedRigor)}) — tap Open Verified PR in Live Work"
        }
    }

    suspend fun submitStoredPr(
        task: TaskEntity,
        githubToken: String?,
        asDraft: Boolean = false
    ): String {
        val token = githubToken?.trim().orEmpty()
        if (token.isEmpty()) return "Set GITHUB_TOKEN (with repo/public_repo scope) in Config → Secrets first"
        if (!task.txHash.isNullOrBlank() && "/pull/" in task.txHash) {
            return "PR already opened: ${task.txHash}"
        }
        val proposal = deserializeProposal(task.rawJson)
            ?: return "No verified PR patch stored yet — tap Run Gemini first"

        // Re-inspect upstream live state so we never commit over a just-closed/claimed issue
        val inspection = inspector.inspectIssueAndRepo(task.externalUrl, token).getOrElse { err ->
            return "Live GitHub check failed: ${err.message}"
        }
        if (inspection.blockReason != null) {
            dao.upsertTask(
                task.copy(
                    state = TaskState.REJECTED,
                    rejectReason = "preflight_changed_before_pr",
                    validationSummary = "Stopped before push: ${inspection.blockReason}",
                    updatedAt = System.currentTimeMillis()
                )
            )
            return "Stopped before push: ${inspection.blockReason}"
        }

        // Hydrate exact paths targeted by the stored edits
        val targetPaths = proposal.edits.map { it.path.trim().removePrefix("/") }.filter { it.isNotBlank() }
        val freshFiles = inspector.fetchFiles(
            owner = inspection.ref.owner,
            repo = inspection.ref.repo,
            branch = inspection.defaultBranch,
            paths = targetPaths,
            githubToken = token,
            maxPerFileBytes = 90_000,
            maxTotalBytes = 180_000
        )
        val hydrated = inspection.copy(hydratedFiles = inspection.hydratedFiles + freshFiles)
        val rigor = executor.verifyAndMaterialize(
            proposal = proposal,
            hydratedFiles = hydrated.hydratedFiles,
            treePaths = hydrated.treePaths,
            requireUntruncated = true
        )
        if (!rigor.passed) {
            return "Patch blocked before PR push: ${rigor.blockingIssues.joinToString("; ")}"
        }

        val submitRes = executor.submitPullRequest(hydrated, proposal, rigor, token, asDraft = asDraft)
        return if (submitRes.ok) {
            dao.upsertDelivery(
                DeliveryEntity(
                    id = UUID.randomUUID().toString(),
                    taskId = task.id,
                    round = task.retryCount + 1,
                    payloadPreview = "${proposal.prTitle} (${submitRes.branchName})".take(240),
                    receipt = submitRes.prUrl,
                    submittedAt = System.currentTimeMillis()
                )
            )
            val baseSummary = task.validationSummary?.substringBefore(" | PR ").orEmpty().ifBlank { "RIGOR PASS" }
            dao.upsertTask(
                task.copy(
                    state = TaskState.DELIVERED,
                    txHash = submitRes.prUrl,
                    validationSummary = "$baseSummary | PR #${submitRes.prNumber} OPEN (${submitRes.branchName})",
                    updatedAt = System.currentTimeMillis()
                )
            )
            logger(task.source, "github_pr_opened", submitRes.detail, submitRes.prUrl)
            submitRes.detail
        } else {
            logger(task.source, "github_pr_error", "failed", submitRes.detail)
            submitRes.detail
        }
    }

    suspend fun pollOpenPrStatuses(githubToken: String?) {
        val candidates = dao.getDeliveredOrUnpaidTasks().filter {
            it.source in setOf("github_bounties", "opire") &&
                !it.txHash.isNullOrBlank() &&
                "/pull/" in it.txHash
        }
        for (task in candidates) {
            val prUrl = task.txHash ?: continue
            val st = inspector.pollPullRequestStatus(prUrl, githubToken)
            if (!st.ok) continue
            val prefix = task.validationSummary?.substringBefore(" | PR ").orEmpty().ifBlank { "RIGOR PASS" }
            if (st.merged) {
                if (task.source == "opire" && task.feeAmountUsd > 0.0) {
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.SETTLED,
                            validationSummary = "$prefix | ${st.detail}",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    if (dao.getPaymentByTaskId(task.id) == null) {
                        dao.upsertPayment(
                            PaymentEntity(
                                id = UUID.randomUUID().toString(),
                                taskId = task.id,
                                source = task.source,
                                direction = "in",
                                purpose = PaymentPurpose.TASK_PAYOUT,
                                amountUsd = task.feeAmountUsd,
                                token = "USD",
                                network = "external:github",
                                txHash = prUrl,
                                status = "settled",
                                note = "Merged Opire bounty PR (${st.detail})"
                            )
                        )
                    }
                    logger(task.source, "github_pr_merged", "+$${String.format(Locale.US, "%.2f", task.feeAmountUsd)} USD", prUrl)
                } else {
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.ACCEPTED_UNPAID,
                            validationSummary = "$prefix | ${st.detail} — claim payout on issue",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    logger(task.source, "github_pr_merged", st.detail, prUrl)
                }
            } else if (st.state == "closed") {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.REJECTED,
                        rejectReason = "pr_closed_unmerged",
                        validationSummary = "$prefix | ${st.detail}",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            } else {
                dao.upsertTask(
                    task.copy(
                        validationSummary = "$prefix | ${st.detail}",
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private suspend fun handleWorkerFailure(task: TaskEntity, runId: String, start: Long, msg: String): String {
        dao.upsertRun(RunEntity(runId, task.id, "github_pr_rigor", "gemini-4-hydrogen", start, System.currentTimeMillis(), 0, 0, 0.0, "error", msg))
        if (isTransientMsg(msg)) {
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = "TRANSIENT: $msg", updatedAt = System.currentTimeMillis()))
            return msg
        }
        return handleRigorRetry(task, runId, start, msg)
    }

    private suspend fun handleRigorRetry(task: TaskEntity, runId: String, start: Long, summary: String): String {
        dao.upsertRun(RunEntity(runId, task.id, "github_pr_rigor", "gemini-4-hydrogen", start, System.currentTimeMillis(), 0, 0, 0.0, "invalid", summary))
        val nextRetry = task.retryCount + 1
        val nextState = if (nextRetry >= 3) TaskState.REJECTED else TaskState.CLAIMED
        dao.upsertTask(
            task.copy(
                state = nextState,
                retryCount = nextRetry,
                validationSummary = summary,
                rejectReason = if (nextRetry >= 3) "github_rigor_failed_after_retries" else task.rejectReason,
                updatedAt = System.currentTimeMillis()
            )
        )
        logger(task.source, "github_rigor", if (nextRetry >= 3) "rejected" else "retry_$nextRetry", summary)
        return summary
    }

    private fun isTransientMsg(msg: String): Boolean {
        val m = msg.lowercase(Locale.US)
        return "429" in m || "502" in m || "503" in m || "504" in m || "timeout" in m || "timed out" in m || "rate limit" in m
    }

    companion object {
        private const val PLAN_KEY = "verifiedPrPlan"

        fun hasStoredPrPlan(rawJson: String): Boolean {
            if (rawJson.isBlank() || rawJson == "{}") return false
            return runCatching { JSONObject(rawJson).has(PLAN_KEY) }.getOrDefault(false)
        }

        internal fun serializePlan(
            existingRawJson: String,
            proposal: RepoPatchProposal,
            defaultBranch: String,
            rigorScore: Double
        ): String {
            val root = runCatching {
                if (existingRawJson.isBlank() || existingRawJson == "{}") JSONObject() else JSONObject(existingRawJson)
            }.getOrElse { JSONObject() }

            val editsArr = JSONArray()
            for (e in proposal.edits) {
                editsArr.put(
                    JSONObject()
                        .put("path", e.path)
                        .put("action", e.action)
                        .put("searchBlock", e.searchBlock)
                        .put("replaceBlock", e.replaceBlock)
                        .put("rationale", e.rationale)
                )
            }
            val planObj = JSONObject()
                .put("defaultBranch", defaultBranch)
                .put("rigorScore", rigorScore)
                .put("rootCause", proposal.rootCause)
                .put("commitMessage", proposal.commitMessage)
                .put("prTitle", proposal.prTitle)
                .put("prBody", proposal.prBody)
                .put("testStrategy", proposal.testStrategy)
                .put("edits", editsArr)
            root.put(PLAN_KEY, planObj)
            return root.toString()
        }

        internal fun deserializeProposal(rawJson: String): RepoPatchProposal? = runCatching {
            val root = JSONObject(rawJson)
            val plan = root.optJSONObject(PLAN_KEY) ?: return@runCatching null
            val arr = plan.optJSONArray("edits") ?: return@runCatching null
            val edits = mutableListOf<RepoFileEdit>()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                edits += RepoFileEdit(
                    path = e.optString("path"),
                    action = e.optString("action", "modify"),
                    searchBlock = e.optString("searchBlock"),
                    replaceBlock = e.optString("replaceBlock"),
                    rationale = e.optString("rationale")
                )
            }
            if (edits.isEmpty()) return@runCatching null
            RepoPatchProposal(
                executable = true,
                confidence = plan.optDouble("rigorScore", 0.85),
                rootCause = plan.optString("rootCause"),
                commitMessage = plan.optString("commitMessage"),
                prTitle = plan.optString("prTitle"),
                prBody = plan.optString("prBody"),
                testStrategy = plan.optString("testStrategy"),
                edits = edits
            )
        }.getOrNull()

        private fun formatDiffPreview(
            inspection: GitHubRepoInspection,
            proposal: RepoPatchProposal,
            diff: String,
            rigorScore: Double,
            warnings: List<String>
        ): String = buildString {
            append("## Verified PR Plan (${String.format(Locale.US, "%.0f%%", rigorScore * 100)} Rigor)\n")
            append("**Target**: ${inspection.ref.owner}/${inspection.ref.repo}#${inspection.ref.issueNumber} (`${inspection.defaultBranch}`)\n")
            append("**PR Title**: ${proposal.prTitle}\n")
            append("**Root Cause**: ${proposal.rootCause}\n")
            if (inspection.dcoRequired) append("**DCO**: `Signed-off-by` will be appended automatically\n")
            if (warnings.isNotEmpty()) {
                append("**Warnings**: ${warnings.joinToString("; ")}\n")
            }
            append("\n### Unified Diff\n```diff\n")
            append(diff.take(7000))
            append("\n```\n\n### PR Description\n")
            append(proposal.prBody)
        }
    }
}
