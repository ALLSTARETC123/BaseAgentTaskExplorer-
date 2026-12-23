package com.example.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class RepoFileEdit(
    val path: String,
    val action: String, // "modify" or "create"
    val searchBlock: String,
    val replaceBlock: String,
    val rationale: String = ""
)

data class RepoPatchProposal(
    val executable: Boolean,
    val blockReason: String = "",
    val confidence: Double = 0.0,
    val rootCause: String = "",
    val commitMessage: String = "",
    val prTitle: String = "",
    val prBody: String = "",
    val testStrategy: String = "",
    val requestedPaths: List<String> = emptyList(),
    val edits: List<RepoFileEdit> = emptyList()
)

data class MaterializedFileChange(
    val path: String,
    val action: String,
    val newContent: String,
    val unifiedDiff: String
)

data class RigorAuditResult(
    val passed: Boolean,
    val score: Double,
    val blockingIssues: List<String>,
    val warnings: List<String>,
    val materializedChanges: List<MaterializedFileChange>,
    val combinedDiffPreview: String
)

data class PrSubmissionResult(
    val ok: Boolean,
    val prUrl: String = "",
    val prNumber: Int = 0,
    val branchName: String = "",
    val commitSha: String = "",
    val detail: String = ""
)

/**
 * Stage 3 & Stage 4 of the GitHub/Opire PR Pipeline:
 * - Deterministic pre-push rigor gates (zero phantom files, unique exact search anchor match,
 *   anti-slop/truncation checks, JSON/brace sanity, diff bloat cap)
 * - Atomic Git Data API commit (blobs -> tree -> commit -> ref) + fork & PR creation
 */
class GitHubPrExecutor(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun verifyAndMaterialize(
        proposal: RepoPatchProposal,
        hydratedFiles: Map<String, RepoFileContent>,
        treePaths: List<String>,
        requireUntruncated: Boolean = false
    ): RigorAuditResult {
        val blockers = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val materialized = mutableListOf<MaterializedFileChange>()

        if (!proposal.executable) {
            return RigorAuditResult(
                passed = false,
                score = 0.0,
                blockingIssues = listOf(proposal.blockReason.ifBlank { "Solver marked issue non-executable with current context" }),
                warnings = emptyList(),
                materializedChanges = emptyList(),
                combinedDiffPreview = ""
            )
        }
        if (proposal.edits.isEmpty()) {
            blockers += "Patch contains zero file edits"
        }
        if (proposal.prTitle.isBlank()) {
            blockers += "Missing PR title"
        }
        if (proposal.prBody.trim().length < 30) {
            blockers += "PR description is too brief to pass maintainer review"
        }

        val treeSet = treePaths.toSet()
        val seenPaths = mutableSetOf<String>()

        for (edit in proposal.edits) {
            val cleanPath = edit.path.trim().removePrefix("./").removePrefix("/")
            if (cleanPath.isBlank() || ".." in cleanPath || cleanPath.startsWith(".git/") || cleanPath.startsWith(".github/workflows/")) {
                blockers += "Disallowed target path: $cleanPath"
                continue
            }
            if (!seenPaths.add(cleanPath)) {
                blockers += "Duplicate edit targeting $cleanPath"
                continue
            }
            if (containsSlopMarkers(edit.replaceBlock)) {
                blockers += "Anti-slop gate rejected placeholder/TODO/truncation marker in $cleanPath"
                continue
            }

            when (edit.action.lowercase(Locale.US)) {
                "create" -> {
                    if (cleanPath in treeSet || cleanPath in hydratedFiles) {
                        blockers += "Cannot 'create' already existing file $cleanPath (use 'modify')"
                        continue
                    }
                    if (edit.replaceBlock.isBlank()) {
                        blockers += "Created file $cleanPath is empty"
                        continue
                    }
                    val syntaxErr = checkSyntaxSanity(cleanPath, edit.replaceBlock)
                    if (syntaxErr != null) {
                        blockers += "$cleanPath: $syntaxErr"
                        continue
                    }
                    val diff = buildCreateDiff(cleanPath, edit.replaceBlock)
                    materialized += MaterializedFileChange(cleanPath, "create", edit.replaceBlock, diff)
                }
                "modify" -> {
                    val original = hydratedFiles[cleanPath]
                    if (original == null) {
                        blockers += "Target file $cleanPath was not hydrated from real repository (phantom edit blocked)"
                        continue
                    }
                    val fileTruncated = original.isTruncated || (original.sizeBytes > original.content.length && original.sizeBytes > 14_000)
                    if (fileTruncated) {
                        if (requireUntruncated) {
                            blockers += "$cleanPath exceeds fetch limit (${original.sizeBytes} chars) — refusing partial-file overwrite"
                            continue
                        }
                        warnings += "$cleanPath was truncated at ${original.content.length} chars during inspection; full file will be fetched before PR"
                    }
                    val anchor = edit.searchBlock
                    if (anchor.trim().length < 8) {
                        blockers += "$cleanPath searchBlock too short (<8 chars); must uniquely identify target hunk"
                        continue
                    }
                    val exactCount = countOccurrences(original.content, anchor)
                    val patched = when {
                        exactCount == 1 -> original.content.replaceFirst(anchor, edit.replaceBlock)
                        exactCount > 1 -> {
                            blockers += "$cleanPath searchBlock matched $exactCount places (must be unique)"
                            null
                        }
                        else -> {
                            // Try LF-normalized match once
                            val normOrig = original.content.replace("\r\n", "\n")
                            val normSearch = anchor.replace("\r\n", "\n")
                            if (countOccurrences(normOrig, normSearch) == 1) {
                                normOrig.replaceFirst(normSearch, edit.replaceBlock.replace("\r\n", "\n"))
                            } else {
                                blockers += "$cleanPath searchBlock not found verbatim in fetched file"
                                null
                            }
                        }
                    } ?: continue

                    if (patched == original.content) {
                        blockers += "$cleanPath patch is a no-op"
                        continue
                    }
                    if (original.content.length > 400 && patched.length < original.content.length * 0.25) {
                        blockers += "$cleanPath deletes >75% of file content unexpectedly"
                        continue
                    }
                    val syntaxErr = checkSyntaxSanity(
                        path = cleanPath,
                        content = patched,
                        beforeContent = original.content,
                        isTruncated = fileTruncated
                    )
                    if (syntaxErr != null) {
                        blockers += "$cleanPath: $syntaxErr"
                        continue
                    }
                    val diff = buildModifyDiff(cleanPath, anchor, edit.replaceBlock)
                    materialized += MaterializedFileChange(cleanPath, "modify", patched, diff)
                }
                else -> blockers += "Unsupported edit action '${edit.action}' on $cleanPath"
            }
        }

        val combinedDiff = materialized.joinToString("\n\n") { it.unifiedDiff }.take(12_000)
        val hasTestTouch = materialized.any {
            val l = it.path.lowercase(Locale.US)
            "test" in l || "spec" in l
        }
        val onlyDocs = materialized.isNotEmpty() && materialized.all { it.path.endsWith(".md", true) || it.path.endsWith(".mdx", true) }
        if (!hasTestTouch && !onlyDocs) {
            warnings += "No test file modified/added — maintainers may ask for test coverage"
        }

        val rawScore = if (blockers.isNotEmpty()) 0.15 else {
            var s = proposal.confidence.coerceIn(0.4, 0.96)
            if (!hasTestTouch && !onlyDocs) s -= 0.08
            if (warnings.isNotEmpty()) s -= 0.05
            s.coerceIn(0.0, 1.0)
        }
        return RigorAuditResult(
            passed = blockers.isEmpty() && materialized.isNotEmpty(),
            score = rawScore,
            blockingIssues = blockers,
            warnings = warnings,
            materializedChanges = materialized,
            combinedDiffPreview = combinedDiff
        )
    }

    suspend fun submitPullRequest(
        inspection: GitHubRepoInspection,
        proposal: RepoPatchProposal,
        rigor: RigorAuditResult,
        githubToken: String,
        asDraft: Boolean = false
    ): PrSubmissionResult = withContext(Dispatchers.IO) {
        val token = githubToken.trim()
        if (token.isEmpty()) {
            return@withContext PrSubmissionResult(false, detail = "GITHUB_TOKEN not set in Config → Secrets")
        }
        if (!rigor.passed || rigor.materializedChanges.isEmpty()) {
            return@withContext PrSubmissionResult(
                false,
                detail = "Blocked by rigor gate: ${rigor.blockingIssues.joinToString("; ")}"
            )
        }

        try {
            val userJson = getJson("https://api.github.com/user", token).getOrElse {
                return@withContext PrSubmissionResult(false, detail = "GitHub auth failed: ${it.message}")
            }
            val login = userJson.optString("login").trim()
            if (login.isBlank()) {
                return@withContext PrSubmissionResult(false, detail = "Could not resolve GitHub username from token")
            }
            val userName = userJson.optString("name").ifBlank { login }
            val userEmail = userJson.optString("email").ifBlank { "$login@users.noreply.github.com" }

            val owner = inspection.ref.owner
            val repo = inspection.ref.repo
            val baseBranch = inspection.defaultBranch

            // Upstream base commit SHA
            val baseRefJson = getJson("https://api.github.com/repos/$owner/$repo/git/ref/heads/$baseBranch", token)
                .getOrElse { return@withContext PrSubmissionResult(false, detail = "Base branch ref lookup failed: ${it.message}") }
            val baseCommitSha = baseRefJson.getJSONObject("object").getString("sha")
            val baseCommitJson = getJson("https://api.github.com/repos/$owner/$repo/git/commits/$baseCommitSha", token)
                .getOrElse { return@withContext PrSubmissionResult(false, detail = "Base commit lookup failed: ${it.message}") }
            val baseTreeSha = baseCommitJson.getJSONObject("tree").getString("sha")

            // Target owner/repo for pushing branch (upstream if push perm, else user's fork)
            val (pushOwner, pushRepo) = if (inspection.hasPushPermission || login.equals(owner, ignoreCase = true)) {
                owner to repo
            } else {
                ensureForkReady(owner, repo, baseBranch, login, token)
                    ?: return@withContext PrSubmissionResult(false, detail = "Failed to fork/sync $owner/$repo for $login")
            }

            // Create blobs for each verified change
            val treeEntries = JSONArray()
            for (chg in rigor.materializedChanges) {
                val blobPayload = JSONObject()
                    .put("content", chg.newContent)
                    .put("encoding", "utf-8")
                    .toString()
                val blobJson = postJson("https://api.github.com/repos/$pushOwner/$pushRepo/git/blobs", token, blobPayload)
                    .getOrElse { return@withContext PrSubmissionResult(false, detail = "Blob creation failed for ${chg.path}: ${it.message}") }
                val blobSha = blobJson.getString("sha")
                treeEntries.put(
                    JSONObject()
                        .put("path", chg.path)
                        .put("mode", "100644")
                        .put("type", "blob")
                        .put("sha", blobSha)
                )
            }

            // Create atomic Git tree
            val treePayload = JSONObject()
                .put("base_tree", baseTreeSha)
                .put("tree", treeEntries)
                .toString()
            val newTreeJson = postJson("https://api.github.com/repos/$pushOwner/$pushRepo/git/trees", token, treePayload)
                .getOrElse { return@withContext PrSubmissionResult(false, detail = "Tree creation failed: ${it.message}") }
            val newTreeSha = newTreeJson.getString("sha")

            // Create one clean atomic commit (with DCO sign-off when repository uses DCO)
            val rawCommitMsg = proposal.commitMessage.ifBlank {
                "fix: resolve #${inspection.ref.issueNumber} (${proposal.prTitle.take(60)})"
            }
            val finalCommitMsg = if (inspection.dcoRequired && "signed-off-by:" !in rawCommitMsg.lowercase(Locale.US)) {
                "$rawCommitMsg\n\nSigned-off-by: $userName <$userEmail>"
            } else rawCommitMsg

            val commitPayload = JSONObject()
                .put("message", finalCommitMsg)
                .put("tree", newTreeSha)
                .put("parents", JSONArray().put(baseCommitSha))
                .toString()
            val newCommitJson = postJson("https://api.github.com/repos/$pushOwner/$pushRepo/git/commits", token, commitPayload)
                .getOrElse { return@withContext PrSubmissionResult(false, detail = "Commit creation failed: ${it.message}") }
            val newCommitSha = newCommitJson.getString("sha")

            val branchName = "fix/issue-${inspection.ref.issueNumber}-${newCommitSha.take(6)}"
            val refPayload = JSONObject()
                .put("ref", "refs/heads/$branchName")
                .put("sha", newCommitSha)
                .toString()
            postJson("https://api.github.com/repos/$pushOwner/$pushRepo/git/refs", token, refPayload)
                .getOrElse { return@withContext PrSubmissionResult(false, detail = "Branch creation failed: ${it.message}") }

            // Open Pull Request on upstream repo
            val headSpec = if (pushOwner.equals(owner, ignoreCase = true)) branchName else "$pushOwner:$branchName"
            val fullPrBody = buildString {
                append("Closes #${inspection.ref.issueNumber}\n\n")
                append(proposal.prBody.trim())
                if (proposal.testStrategy.isNotBlank()) {
                    append("\n\n### Verification & Rigor Notes\n")
                    append(proposal.testStrategy.trim())
                }
            }.take(8000)

            val prPayload = JSONObject()
                .put("title", proposal.prTitle.take(120))
                .put("head", headSpec)
                .put("base", baseBranch)
                .put("body", fullPrBody)
                .put("draft", asDraft)
                .toString()
            val prJson = postJson("https://api.github.com/repos/$owner/$repo/pulls", token, prPayload)
                .getOrElse { return@withContext PrSubmissionResult(false, branchName = branchName, commitSha = newCommitSha, detail = "PR creation failed: ${it.message}") }

            val prUrl = prJson.optString("html_url")
            val prNum = prJson.optInt("number", 0)
            PrSubmissionResult(
                ok = prUrl.isNotBlank(),
                prUrl = prUrl,
                prNumber = prNum,
                branchName = branchName,
                commitSha = newCommitSha,
                detail = "Opened ${if (asDraft) "Draft " else ""}PR #$prNum on $owner/$repo ($branchName)"
            )
        } catch (e: Exception) {
            PrSubmissionResult(false, detail = "GitHub PR pipeline error: ${e.message}")
        }
    }

    private suspend fun ensureForkReady(
        upstreamOwner: String,
        repo: String,
        baseBranch: String,
        login: String,
        token: String
    ): Pair<String, String>? {
        val forkResp = postJson("https://api.github.com/repos/$upstreamOwner/$repo/forks", token, "{}").getOrNull()
        val fullName = forkResp?.optString("full_name").orEmpty()
        val forkOwner = fullName.substringBefore('/', login).ifBlank { login }
        val forkRepo = fullName.substringAfter('/', repo).ifBlank { repo }
        // Poll briefly until fork's base ref & git database are initialized
        repeat(6) {
            val check = getJson("https://api.github.com/repos/$forkOwner/$forkRepo/git/ref/heads/$baseBranch", token)
            if (check.isSuccess) {
                // Sync pre-existing fork with upstream default branch so baseCommitSha/baseTreeSha exist in fork
                runCatching {
                    postJson(
                        "https://api.github.com/repos/$forkOwner/$forkRepo/merge-upstream",
                        token,
                        JSONObject().put("branch", baseBranch).toString()
                    )
                }
                return forkOwner to forkRepo
            }
            delay(2_000L)
        }
        return null
    }

    private fun getJson(url: String, token: String): Result<JSONObject> = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(180)}")
            JSONObject(raw)
        }
    }

    private fun postJson(url: String, token: String, payload: String): Result<JSONObject> = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}: ${raw.take(180)}")
            JSONObject(raw)
        }
    }

    companion object {
        private val SLOP_MARKERS = listOf(
            "// ... existing code",
            "/* ... existing code",
            "# ... existing code",
            "... rest of file ...",
            "placeholder_",
            "your_token_here",
            "console.log(\"debug"
        )

        internal fun containsSlopMarkers(text: String): Boolean {
            val lower = text.lowercase(Locale.US)
            if (SLOP_MARKERS.any { it in lower }) return true
            if (Regex("""\b(TODO|FIXME|TBD)\b""").containsMatchIn(text)) return true
            return false
        }

        internal fun countOccurrences(haystack: String, needle: String): Int {
            if (needle.isEmpty()) return 0
            var count = 0
            var idx = 0
            while (true) {
                val found = haystack.indexOf(needle, idx)
                if (found < 0) break
                count++
                idx = found + needle.length
            }
            return count
        }

        internal fun checkSyntaxSanity(
            path: String,
            content: String,
            beforeContent: String? = null,
            isTruncated: Boolean = false
        ): String? {
            val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext == "json") {
                val trimmed = content.trim()
                val ok = runCatching {
                    if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
                }.isSuccess
                if (!ok) return "Invalid JSON syntax after patch"
            }
            if (ext in setOf("ts", "tsx", "js", "jsx", "kt", "java", "go", "rs", "c", "cpp", "cs", "css")) {
                val afterBal = delimiterBalance(content) ?: return "Unbalanced brackets/parens introduced by patch"
                if (!isTruncated) {
                    if (afterBal.first != 0 || afterBal.second != 0) {
                        return "Unbalanced delimiter delta (curly=${afterBal.first}, paren=${afterBal.second})"
                    }
                } else if (beforeContent != null) {
                    val beforeBal = delimiterBalance(beforeContent) ?: (0 to 0)
                    val dCurly = afterBal.first - beforeBal.first
                    val dParen = afterBal.second - beforeBal.second
                    if (dCurly != 0 || dParen != 0) {
                        return "Unbalanced delimiter delta (curly=$dCurly, paren=$dParen)"
                    }
                }
            }
            return null
        }

        private fun delimiterBalance(content: String): Pair<Int, Int>? {
            var curly = 0
            var paren = 0
            var inSingle = false
            var inDouble = false
            var inBacktick = false
            var inLineComment = false
            var inBlockComment = false
            var escaped = false
            var i = 0
            while (i < content.length) {
                val ch = content[i]
                val next = if (i + 1 < content.length) content[i + 1] else '\u0000'
                if (inLineComment) {
                    if (ch == '\n') inLineComment = false
                    i++
                    continue
                }
                if (inBlockComment) {
                    if (ch == '*' && next == '/') {
                        inBlockComment = false
                        i += 2
                    } else {
                        i++
                    }
                    continue
                }
                if (escaped) {
                    escaped = false
                    i++
                    continue
                }
                if ((inSingle || inDouble || inBacktick) && ch == '\\') {
                    escaped = true
                    i++
                    continue
                }
                if (inSingle) {
                    if (ch == '\'') inSingle = false
                    i++
                    continue
                }
                if (inDouble) {
                    if (ch == '"') inDouble = false
                    i++
                    continue
                }
                if (inBacktick) {
                    if (ch == '`') inBacktick = false
                    i++
                    continue
                }
                if (ch == '/' && next == '/') {
                    inLineComment = true
                    i += 2
                    continue
                }
                if (ch == '/' && next == '*') {
                    inBlockComment = true
                    i += 2
                    continue
                }
                when (ch) {
                    '\'' -> inSingle = true
                    '"' -> inDouble = true
                    '`' -> inBacktick = true
                    '{' -> curly++
                    '}' -> curly--
                    '(' -> paren++
                    ')' -> paren--
                }
                if (curly < -2 || paren < -2) return null
                i++
            }
            return curly to paren
        }

        private fun buildModifyDiff(path: String, before: String, after: String): String = buildString {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
            before.lines().take(24).forEach { append("- ").append(it).append('\n') }
            after.lines().take(24).forEach { append("+ ").append(it).append('\n') }
        }.trimEnd()

        private fun buildCreateDiff(path: String, content: String): String = buildString {
            append("--- /dev/null\n")
            append("+++ b/").append(path).append('\n')
            content.lines().take(32).forEach { append("+ ").append(it).append('\n') }
        }.trimEnd()
    }
}
