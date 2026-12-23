package com.example.ai

import android.util.Log
import com.example.core.ChainConstants
import com.example.network.GitHubRepoInspection
import com.example.network.RepoFileEdit
import com.example.network.RepoPatchProposal
import com.example.network.RigorAuditResult
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.json.JSONObject

/**
 * Dual-pass repo-grounded PR solver using Firebase AI Logic (hedged gemini-4-hydrogen -> gemini-3.5-flash-lite):
 *  Pass 1: Exact anchor search/replace patch synthesis over real hydrated GitHub files
 *          (plus adaptive 2nd-hop requestedPaths support when key source files weren't hydrated yet).
 *  Pass 2: Adversarial Staff-Engineer diff review checking edge cases, missing imports, CI rules,
 *          and honest verification disclosures before pushing any commit/PR.
 */
class GitHubPrSolver {

    private val editSchema = Schema.obj(
        properties = mapOf(
            "path" to Schema.string(description = "Exact repository-relative path"),
            "action" to Schema.string(description = "modify or create"),
            "searchBlock" to Schema.string(description = "Verbatim unique substring from the hydrated file when action=modify; empty when action=create"),
            "replaceBlock" to Schema.string(description = "Exact replacement block (or full new file content when action=create)"),
            "rationale" to Schema.string(description = "Short technical reason for this hunk")
        )
    )

    private val proposalSchema = Schema.obj(
        properties = mapOf(
            "executable" to Schema.boolean(description = "True only if hydrated files contain enough truth to craft a clean, non-speculative fix"),
            "blockReason" to Schema.string(description = "Short blocker explanation if executable=false or key files missing"),
            "requestedPaths" to Schema.array(
                items = Schema.string(),
                description = "Up to 3 exact paths from the repo tree needed if executable=false or additional files required"
            ),
            "confidence" to Schema.double(description = "0.0 to 1.0 calibrated confidence that CI and maintainer review will pass"),
            "rootCause" to Schema.string(description = "Concise engineering root cause"),
            "commitMessage" to Schema.string(description = "Conventional commit header + optional concise body"),
            "prTitle" to Schema.string(description = "Clear concise PR title matching repo conventions"),
            "prBody" to Schema.string(description = "Structured PR summary referencing exact files modified, root cause, edge cases, and test verification"),
            "testStrategy" to Schema.string(description = "Exact unit/CI checks added or expected to run"),
            "edits" to Schema.array(items = editSchema, description = "Surgical file edits")
        )
    )

    private val critiqueSchema = Schema.obj(
        properties = mapOf(
            "passed" to Schema.boolean(description = "True only if diff is minimal, bug-free, complete, and PR-worthy"),
            "score" to Schema.double(description = "0.0 to 1.0 rigor score"),
            "summary" to Schema.string(description = "Concise review verdict"),
            "issues" to Schema.array(
                items = Schema.string(),
                description = "Concrete defects, missing edge cases, broken imports, or CI mismatches; empty when passed"
            )
        )
    )

    private fun buildProposalModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "You are a Staff Software Engineer submitting high-rigor open-source PRs. " +
                        "Never invent file paths, APIs, or symbols not present in the hydrated files. " +
                        "For 'modify' edits, copy 'searchBlock' verbatim from the hydrated file so it matches uniquely once. " +
                        "Never emit TODO/FIXME/placeholder comments or '... existing code ...' elisions. " +
                        "Never claim you ran local CI commands that you did not execute; state clearly what static/unit tests were added or verified."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = proposalSchema
                maxOutputTokens = 8192
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private fun buildCritiqueModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content {
                text(
                    "You are an adversarial open-source maintainer reviewing a proposed Pull Request diff. " +
                        "Reject any patch with subtle regressions, missing imports, unaddressed issue requirements, " +
                        "missing tests on behavioral fixes, or fabricated test claims."
                )
            },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = critiqueSchema
                maxOutputTokens = 2048
                thinkingConfig = thinkingConfig { thinkingLevel = level }
            }
        )

    private val primaryProposalModel by lazy { buildProposalModel("gemini-4-hydrogen", ThinkingLevel.LOW) }
    private val fallbackProposalModel by lazy { buildProposalModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL) }
    private val primaryCritiqueModel by lazy { buildCritiqueModel("gemini-4-hydrogen", ThinkingLevel.LOW) }
    private val fallbackCritiqueModel by lazy { buildCritiqueModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL) }

    suspend fun generateSurgicalPatch(
        inspection: GitHubRepoInspection,
        priorCritique: String? = null
    ): Result<RepoPatchProposal> {
        val prompt = buildString {
            append("TARGET REPO: ${inspection.ref.owner}/${inspection.ref.repo} (branch=${inspection.defaultBranch}, lang=${inspection.primaryLanguage}, dcoRequired=${inspection.dcoRequired})\n")
            append("ISSUE #${inspection.ref.issueNumber}: ${inspection.issueTitle}\n")
            append("LABELS: ${inspection.labels.joinToString(", ").ifBlank { "none" }}\n\n")
            append("ISSUE BODY:\n${inspection.issueBody.take(3200)}\n\n")
            if (inspection.maintainerHints.isNotEmpty()) {
                append("MAINTAINER / THREAD COMMENTS:\n")
                inspection.maintainerHints.forEach { append("- ").append(it).append('\n') }
                append('\n')
            }
            if (inspection.workflowCommands.isNotEmpty()) {
                append("CI / SCRIPT COMMANDS DETECTED:\n")
                inspection.workflowCommands.forEach { append("- ").append(it).append('\n') }
                append('\n')
            }
            if (inspection.governanceSummary.isNotBlank()) {
                append("REPO GOVERNANCE / MANIFEST EXCERPTS:\n${inspection.governanceSummary.take(2600)}\n\n")
            }
            append("REPO TREE SAMPLE (${inspection.treePaths.size} indexed files):\n")
            append(inspection.treePaths.take(140).joinToString("\n")).append("\n\n")
            append("HYDRATED FILES (verbatim current contents):\n")
            inspection.hydratedFiles.values.forEach { file ->
                append("=== FILE: ${file.path} (sha=${file.sha.take(8)}, totalBytes=${file.sizeBytes}) ===\n")
                append(file.content).append("\n=== END FILE: ${file.path} ===\n\n")
            }
            if (!priorCritique.isNullOrBlank()) {
                append("PREVIOUS ATTEMPT FAILED RIGOR / CRITIQUE — FIX ALL OF THESE:\n")
                append(priorCritique).append("\n\n")
            }
            append(
                "INSTRUCTIONS:\n" +
                    "1. If critical files needed for a confident fix are NOT hydrated above, set executable=false and list up to 3 exact paths from the REPO TREE in requestedPaths.\n" +
                    "2. Otherwise produce minimal, idiomatic edits using exact verbatim searchBlock snippets from HYDRATED FILES, plus sibling test updates when fixing code.\n" +
                    "3. In prBody, summarize root cause, changed files, and write an honest Verification section (do NOT claim you locally executed shell tests)."
            )
        }

        return try {
            val rawJson = raceHedgedWithFallback(
                ttfbHedgeMs = ChainConstants.LLM_TTFB_HEDGE_MS,
                perAttemptTimeoutMs = ChainConstants.LLM_PER_ATTEMPT_TIMEOUT_MS,
                totalTimeoutMs = ChainConstants.LLM_TOTAL_TASK_TIMEOUT_MS,
                isTransient = ::isTransientAiFailureLocal,
                primaryBlock = { onFirstToken ->
                    collectStream(primaryProposalModel, prompt, onFirstToken)
                },
                fallbackBlock = {
                    Log.w(TAG, "Hedging PR solver fallback to gemini-3.5-flash-lite")
                    collectStream(fallbackProposalModel, prompt) {}
                }
            )
            Result.success(parseProposalJson(rawJson))
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun critiquePatch(
        inspection: GitHubRepoInspection,
        proposal: RepoPatchProposal,
        rigor: RigorAuditResult
    ): ValidationCheckResult {
        val prompt = buildString {
            append("ISSUE #${inspection.ref.issueNumber}: ${inspection.issueTitle}\n")
            append("ISSUE REQUIREMENTS:\n${inspection.issueBody.take(2400)}\n\n")
            if (inspection.workflowCommands.isNotEmpty()) {
                append("CI CHECKS EXPECTED:\n${inspection.workflowCommands.joinToString("\n")}\n\n")
            }
            append("PR TITLE: ${proposal.prTitle}\n")
            append("PR BODY:\n${proposal.prBody.take(1800)}\n\n")
            append("COMMIT MESSAGE: ${proposal.commitMessage}\n")
            if (rigor.warnings.isNotEmpty()) {
                append("STATIC RIGOR WARNINGS:\n- ${rigor.warnings.joinToString("\n- ")}\n\n")
            }
            append("VERIFIED DIFF TO AUDIT:\n${rigor.combinedDiffPreview.take(9000)}\n\n")
            append(
                "Evaluate strictly: does this diff cleanly and completely solve the issue without breaking imports, types, edge cases, or maintainer rules? " +
                    "Reject (passed=false) if PR body falsely claims local shell/CI tests were run, if behavioral fixes omit obvious edge cases, or if patch scope is sloppy."
            )
        }

        return try {
            val rawJson = raceHedgedWithFallback(
                ttfbHedgeMs = ChainConstants.LLM_VALIDATOR_TTFB_HEDGE_MS,
                perAttemptTimeoutMs = ChainConstants.LLM_VALIDATOR_TIMEOUT_MS,
                totalTimeoutMs = ChainConstants.LLM_VALIDATOR_TIMEOUT_MS,
                isTransient = ::isTransientAiFailureLocal,
                primaryBlock = { onFirstToken ->
                    collectStream(primaryCritiqueModel, prompt, onFirstToken)
                },
                fallbackBlock = {
                    collectStream(fallbackCritiqueModel, prompt) {}
                }
            )
            val obj = JSONObject(rawJson)
            val arr = obj.optJSONArray("issues")
            val issues = if (arr != null) {
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            } else emptyList()
            ValidationCheckResult(
                passed = obj.optBoolean("passed", false),
                score = obj.optDouble("score", 0.0),
                summary = obj.optString("summary", "Critique complete"),
                issues = issues
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ValidationCheckResult(
                passed = false,
                score = 0.0,
                summary = "PR critique error: ${e.message}",
                issues = listOf(e.message ?: "Critique failed"),
                isTransientError = true
            )
        }
    }

    private suspend fun collectStream(
        model: GenerativeModel,
        prompt: String,
        onFirstToken: () -> Unit
    ): String {
        val sb = StringBuilder()
        var signaled = false
        model.generateContentStream(prompt).collect { chunk ->
            val piece = chunk.text
            if (!piece.isNullOrEmpty()) {
                if (!signaled) {
                    signaled = true
                    onFirstToken()
                }
                sb.append(piece)
            }
        }
        return sb.toString()
    }

    private fun isTransientAiFailureLocal(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val m = e.message.orEmpty().lowercase()
            if ("app check" in m || Regex("\\b(?:400|401|403)\\b").containsMatchIn(m)) return false
            return Regex("\\b(?:429|503|504)\\b").containsMatchIn(m) ||
                "unavailable" in m || "overloaded" in m || "quota" in m || "rate limit" in m
        }
        return false
    }

    companion object {
        private const val TAG = "GitHubPrSolver"

        internal fun parseProposalJson(raw: String): RepoPatchProposal {
            val clean = raw.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val obj = JSONObject(clean)
            val reqArr = obj.optJSONArray("requestedPaths")
            val requested = if (reqArr != null) {
                (0 until reqArr.length()).mapNotNull { reqArr.optString(it).trim().takeIf(String::isNotEmpty) }
            } else emptyList()

            val editsArr = obj.optJSONArray("edits")
            val edits = mutableListOf<RepoFileEdit>()
            if (editsArr != null) {
                for (i in 0 until editsArr.length()) {
                    val e = editsArr.optJSONObject(i) ?: continue
                    val path = e.optString("path").trim()
                    if (path.isBlank()) continue
                    edits += RepoFileEdit(
                        path = path,
                        action = e.optString("action", "modify").trim().ifBlank { "modify" },
                        searchBlock = e.optString("searchBlock", ""),
                        replaceBlock = e.optString("replaceBlock", ""),
                        rationale = e.optString("rationale", "")
                    )
                }
            }
            return RepoPatchProposal(
                executable = obj.optBoolean("executable", false),
                blockReason = obj.optString("blockReason", ""),
                confidence = obj.optDouble("confidence", 0.0),
                rootCause = obj.optString("rootCause", ""),
                commitMessage = obj.optString("commitMessage", ""),
                prTitle = obj.optString("prTitle", ""),
                prBody = obj.optString("prBody", ""),
                testStrategy = obj.optString("testStrategy", ""),
                requestedPaths = requested,
                edits = edits
            )
        }
    }
}
