package com.example.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GitHubIssueRef(
    val owner: String,
    val repo: String,
    val issueNumber: Int,
    val htmlUrl: String
)

data class RepoFileContent(
    val path: String,
    val sha: String,
    val content: String,
    val sizeBytes: Int,
    val isTruncated: Boolean = false
)

data class GitHubRepoInspection(
    val ref: GitHubIssueRef,
    val defaultBranch: String,
    val primaryLanguage: String,
    val archived: Boolean,
    val hasPushPermission: Boolean,
    val issueState: String,
    val issueTitle: String,
    val issueBody: String,
    val labels: List<String>,
    val assignees: List<String>,
    val competingPrDetected: Boolean,
    val competingPrDetail: String,
    val dcoRequired: Boolean,
    val maintainerHints: List<String>,
    val workflowCommands: List<String>,
    val governanceSummary: String,
    val treePaths: List<String>,
    val hydratedFiles: Map<String, RepoFileContent>,
    val blockReason: String? = null
)

data class PrLiveStatus(
    val ok: Boolean,
    val state: String, // open, closed
    val merged: Boolean,
    val ciConclusion: String, // success, failure, pending, none
    val reviewCommentsCount: Int,
    val detail: String
)

/**
 * Stage 1 & Stage 2 of the GitHub/Opire PR Pipeline:
 * - Pre-flight issue state, assignee, comment claim, and duplicate open-PR conflict checks
 * - Recursive repo tree indexing, CI workflow / CONTRIBUTING / test-stack extraction
 * - Deterministic target file & sibling test localization + exact file hydration
 * - Live PR CI check-run & merge polling
 */
class GitHubRepoInspector(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
) {

    fun parseIssueUrl(url: String): GitHubIssueRef? {
        val m = ISSUE_URL_REGEX.find(url.trim()) ?: return null
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        val num = m.groupValues[3].toIntOrNull() ?: return null
        return GitHubIssueRef(owner, repo, num, "https://github.com/$owner/$repo/issues/$num")
    }

    fun parsePrUrl(url: String): Triple<String, String, Int>? {
        val m = PR_URL_REGEX.find(url.trim()) ?: return null
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        val num = m.groupValues[3].toIntOrNull() ?: return null
        return Triple(owner, repo, num)
    }

    suspend fun inspectIssueAndRepo(
        issueUrl: String,
        githubToken: String? = null
    ): Result<GitHubRepoInspection> = withContext(Dispatchers.IO) {
        val ref = parseIssueUrl(issueUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Not a GitHub issue URL: $issueUrl"))
        val token = githubToken?.trim()?.takeIf { it.isNotEmpty() }

        val repoJson = getJson("https://api.github.com/repos/${ref.owner}/${ref.repo}", token)
            .getOrElse { return@withContext Result.failure(it) }
        val archived = repoJson.optBoolean("archived", false) || repoJson.optBoolean("disabled", false)
        val defaultBranch = repoJson.optString("default_branch", "main").ifBlank { "main" }
        val language = repoJson.optString("language", "").ifBlank { "Unknown" }
        val hasPush = repoJson.optJSONObject("permissions")?.optBoolean("push", false) ?: false

        val issueJson = getJson("https://api.github.com/repos/${ref.owner}/${ref.repo}/issues/${ref.issueNumber}", token)
            .getOrElse { return@withContext Result.failure(it) }
        val issueState = issueJson.optString("state", "unknown").lowercase(Locale.US)
        val issueTitle = issueJson.optString("title", "").trim()
        val issueBody = issueJson.optString("body", "").trim()
        val labels = jsonStringArray(issueJson.optJSONArray("labels"), "name")
        val assignees = jsonStringArray(issueJson.optJSONArray("assignees"), "login")

        if (archived) {
            return@withContext Result.success(
                emptyBlockedInspection(ref, defaultBranch, language, hasPush, issueState, issueTitle, issueBody, labels, assignees, "Repository is archived/disabled")
            )
        }
        if (issueState != "open") {
            return@withContext Result.success(
                emptyBlockedInspection(ref, defaultBranch, language, hasPush, issueState, issueTitle, issueBody, labels, assignees, "Issue #${ref.issueNumber} is already $issueState")
            )
        }

        val commentsArr = getJsonArray("https://api.github.com/repos/${ref.owner}/${ref.repo}/issues/${ref.issueNumber}/comments?per_page=30", token)
            .getOrDefault(JSONArray())
        val openPullsArr = getJsonArray("https://api.github.com/repos/${ref.owner}/${ref.repo}/pulls?state=open&per_page=30", token)
            .getOrDefault(JSONArray())

        val (competingPr, competingDetail, hints) = analyzeCommentsAndPulls(ref.issueNumber, commentsArr, openPullsArr)
        if (assignees.isNotEmpty()) {
            return@withContext Result.success(
                emptyBlockedInspection(
                    ref, defaultBranch, language, hasPush, issueState, issueTitle, issueBody, labels, assignees,
                    "Issue already assigned to ${assignees.joinToString(", ")}"
                )
            )
        }
        if (competingPr) {
            return@withContext Result.success(
                emptyBlockedInspection(
                    ref, defaultBranch, language, hasPush, issueState, issueTitle, issueBody, labels, assignees,
                    competingDetail
                )
            )
        }

        val treePaths = fetchFilteredTree(ref.owner, ref.repo, defaultBranch, token)
        val govPaths = selectGovernancePaths(treePaths)
        val govFiles = fetchFiles(ref.owner, ref.repo, defaultBranch, govPaths, token, maxPerFileBytes = 6_000, maxTotalBytes = 16_000)

        val dcoRequired = detectDcoRequirement(govFiles.values)
        val workflowCommands = extractWorkflowCommands(govFiles.values)
        val governanceSummary = buildGovernanceSummary(govFiles.values)

        val candidatePaths = selectCandidateFiles(
            issueTitle = issueTitle,
            issueBody = issueBody,
            hints = hints,
            treePaths = treePaths,
            maxFiles = 6
        )
        val hydratedFiles = fetchFiles(ref.owner, ref.repo, defaultBranch, candidatePaths, token, maxPerFileBytes = 14_000, maxTotalBytes = 44_000)

        Result.success(
            GitHubRepoInspection(
                ref = ref,
                defaultBranch = defaultBranch,
                primaryLanguage = language,
                archived = false,
                hasPushPermission = hasPush,
                issueState = issueState,
                issueTitle = issueTitle,
                issueBody = issueBody,
                labels = labels,
                assignees = assignees,
                competingPrDetected = false,
                competingPrDetail = "",
                dcoRequired = dcoRequired,
                maintainerHints = hints,
                workflowCommands = workflowCommands,
                governanceSummary = governanceSummary,
                treePaths = treePaths,
                hydratedFiles = hydratedFiles,
                blockReason = if (hydratedFiles.isEmpty() && treePaths.isNotEmpty()) {
                    "No safe editable source/doc files localized"
                } else null
            )
        )
    }

    suspend fun fetchFiles(
        owner: String,
        repo: String,
        branch: String,
        paths: List<String>,
        githubToken: String? = null,
        maxPerFileBytes: Int = 14_000,
        maxTotalBytes: Int = 40_000
    ): Map<String, RepoFileContent> = withContext(Dispatchers.IO) {
        val out = linkedMapOf<String, RepoFileContent>()
        var remaining = maxTotalBytes
        for (path in paths.distinct()) {
            if (remaining <= 512) break
            val cleanPath = path.trim().removePrefix("/")
            if (cleanPath.isBlank()) continue
            val encodedPath = cleanPath.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
            val json = getJson("https://api.github.com/repos/$owner/$repo/contents/$encodedPath?ref=$branch", githubToken).getOrNull()
                ?: continue
            if (json.optString("type") != "file") continue
            val encoding = json.optString("encoding")
            val sha = json.optString("sha")
            val size = json.optInt("size", 0)
            if (encoding != "base64" || size > 120_000) continue
            val rawB64 = json.optString("content").replace("\n", "").replace("\r", "")
            val decoded = runCatching {
                String(android.util.Base64.decode(rawB64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: continue
            if (decoded.indexOf('\u0000') >= 0) continue // binary
            val isTrunc = decoded.length > maxPerFileBytes
            val trimmed = if (isTrunc) decoded.take(maxPerFileBytes) else decoded
            out[cleanPath] = RepoFileContent(cleanPath, sha, trimmed, decoded.length, isTruncated = isTrunc)
            remaining -= trimmed.length
        }
        out
    }

    suspend fun pollPullRequestStatus(
        prUrl: String,
        githubToken: String? = null
    ): PrLiveStatus = withContext(Dispatchers.IO) {
        val parsed = parsePrUrl(prUrl)
            ?: return@withContext PrLiveStatus(false, "unknown", false, "none", 0, "Invalid PR URL")
        val (owner, repo, prNum) = parsed
        val token = githubToken?.trim()?.takeIf { it.isNotEmpty() }
        val prJson = getJson("https://api.github.com/repos/$owner/$repo/pulls/$prNum", token)
            .getOrElse { return@withContext PrLiveStatus(false, "unknown", false, "none", 0, it.message ?: "PR poll error") }
        val state = prJson.optString("state", "open").lowercase(Locale.US)
        val merged = prJson.optBoolean("merged", false)
        val headSha = prJson.optJSONObject("head")?.optString("sha").orEmpty()
        val reviewCount = prJson.optInt("review_comments", 0) + prJson.optInt("comments", 0)

        var ciConclusion = "none"
        if (headSha.isNotBlank()) {
            val checksJson = getJson("https://api.github.com/repos/$owner/$repo/commits/$headSha/check-runs", token).getOrNull()
            val runs = checksJson?.optJSONArray("check_runs")
            if (runs != null && runs.length() > 0) {
                var anyFail = false
                var anyPending = false
                var anySuccess = false
                for (i in 0 until runs.length()) {
                    val run = runs.optJSONObject(i) ?: continue
                    val status = run.optString("status")
                    val conclusion = run.optString("conclusion")
                    when {
                        status != "completed" -> anyPending = true
                        conclusion in setOf("failure", "timed_out", "action_required", "cancelled") -> anyFail = true
                        conclusion in setOf("success", "neutral", "skipped") -> anySuccess = true
                    }
                }
                ciConclusion = when {
                    anyFail -> "failure"
                    anyPending -> "pending"
                    anySuccess -> "success"
                    else -> "pending"
                }
            }
        }
        val detail = when {
            merged -> "PR #$prNum MERGED ($ciConclusion CI)"
            state == "closed" -> "PR #$prNum closed without merge"
            else -> "PR #$prNum open • CI=$ciConclusion • comments=$reviewCount"
        }
        PrLiveStatus(true, state, merged, ciConclusion, reviewCount, detail)
    }

    private fun fetchFilteredTree(owner: String, repo: String, branch: String, token: String?): List<String> {
        val treeJson = getJson("https://api.github.com/repos/$owner/$repo/git/trees/$branch?recursive=1", token).getOrNull()
            ?: return emptyList()
        val arr = treeJson.optJSONArray("tree") ?: return emptyList()
        val paths = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("type") != "blob") continue
            val path = item.optString("path").trim()
            if (path.isBlank() || isIgnoredTreePath(path)) continue
            paths += path
            if (paths.size >= 450) break
        }
        return paths
    }

    private fun getJson(url: String, token: String?): Result<JSONObject> = runCatching {
        val req = buildGitHubRequest(url, token)
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("GitHub HTTP ${resp.code}: ${raw.take(180)}")
            }
            JSONObject(raw)
        }
    }

    private fun getJsonArray(url: String, token: String?): Result<JSONArray> = runCatching {
        val req = buildGitHubRequest(url, token)
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("GitHub HTTP ${resp.code}: ${raw.take(180)}")
            }
            JSONArray(raw)
        }
    }

    private fun buildGitHubRequest(url: String, token: String?): Request =
        Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply {
                if (!token.isNullOrBlank()) header("Authorization", "Bearer $token")
            }
            .get()
            .build()

    private fun emptyBlockedInspection(
        ref: GitHubIssueRef,
        defaultBranch: String,
        language: String,
        hasPush: Boolean,
        issueState: String,
        issueTitle: String,
        issueBody: String,
        labels: List<String>,
        assignees: List<String>,
        reason: String
    ) = GitHubRepoInspection(
        ref = ref,
        defaultBranch = defaultBranch,
        primaryLanguage = language,
        archived = false,
        hasPushPermission = hasPush,
        issueState = issueState,
        issueTitle = issueTitle,
        issueBody = issueBody,
        labels = labels,
        assignees = assignees,
        competingPrDetected = reason.contains("PR", ignoreCase = true) || reason.contains("claim", ignoreCase = true),
        competingPrDetail = reason,
        dcoRequired = false,
        maintainerHints = emptyList(),
        workflowCommands = emptyList(),
        governanceSummary = "",
        treePaths = emptyList(),
        hydratedFiles = emptyMap(),
        blockReason = reason
    )

    companion object {
        private val ISSUE_URL_REGEX = Regex("""https?://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/issues/(\d+)""")
        private val PR_URL_REGEX = Regex("""https?://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/pull/(\d+)""")
        private val PATH_TOKEN_REGEX = Regex("""[A-Za-z0-9_./-]+\.(?:kt|kts|java|ts|tsx|js|jsx|py|go|rs|rb|php|md|mdx|json|yml|yaml|toml|sql|sh|css|html)""")
        private val IDENTIFIER_REGEX = Regex("""[A-Za-z_][A-Za-z0-9_-]{3,40}""")
        private val IGNORED_PREFIXES = listOf("node_modules/", ".git/", "dist/", "build/", "vendor/", "target/", ".venv/", "__pycache__/")
        private val IGNORED_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "woff", "woff2", "ttf", "otf", "pdf", "zip", "jar", "aar", "so", "lock")

        private val STOPWORDS = setOf(
            "this", "that", "with", "from", "have", "when", "where", "what", "which",
            "should", "could", "would", "there", "their", "about", "issue", "bounty",
            "please", "error", "failed", "http", "https", "github", "using", "support",
            "make", "need", "does", "work", "into", "after", "before", "true", "false"
        )

        internal fun isIgnoredTreePath(path: String): Boolean {
            val lower = path.lowercase(Locale.US)
            if (IGNORED_PREFIXES.any { lower.startsWith(it) || "/$it" in lower }) return true
            val ext = lower.substringAfterLast('.', "")
            if (ext in IGNORED_EXTENSIONS) return true
            if (lower.endsWith("package-lock.json") || lower.endsWith("yarn.lock") || lower.endsWith("pnpm-lock.yaml")) return true
            return false
        }

        internal fun analyzeCommentsAndPulls(
            issueNumber: Int,
            commentsArr: JSONArray,
            openPullsArr: JSONArray
        ): Triple<Boolean, String, List<String>> {
            val hints = mutableListOf<String>()
            val refPattern = Regex("""(?i)(?:fix(?:es|ed)?|close[sd]?|resolve[sd]?|#)\s*$issueNumber\b""")
            for (i in 0 until openPullsArr.length()) {
                val pr = openPullsArr.optJSONObject(i) ?: continue
                val prNum = pr.optInt("number", 0)
                val prTitle = pr.optString("title", "")
                val prBody = pr.optString("body", "")
                if (refPattern.containsMatchIn("$prTitle\n$prBody")) {
                    return Triple(true, "Competing open PR #$prNum already references #$issueNumber", emptyList())
                }
            }
            for (i in 0 until commentsArr.length()) {
                val c = commentsArr.optJSONObject(i) ?: continue
                val userObj = c.optJSONObject("user")
                val login = userObj?.optString("login").orEmpty()
                val userType = userObj?.optString("type").orEmpty()
                val body = c.optString("body", "").trim()
                val lower = body.lowercase(Locale.US)
                val isBot = userType.equals("Bot", ignoreCase = true) || login.endsWith("[bot]")
                if (!isBot && (
                        "/attempt" in lower ||
                            "/claim" in lower ||
                            "opened a pr" in lower ||
                            "submitted a pr" in lower ||
                            ("working on this" in lower && body.length < 300)
                        )
                ) {
                    return Triple(true, "Issue has active claim/PR attempt by @$login", emptyList())
                }
                if (body.isNotBlank() && !isBot && hints.size < 4) {
                    hints += "@$login: ${body.take(350)}"
                }
            }
            return Triple(false, "", hints)
        }

        internal fun selectGovernancePaths(treePaths: List<String>): List<String> {
            val preferred = mutableListOf<String>()
            val exactCandidates = listOf(
                "CONTRIBUTING.md", "contributing.md", ".github/PULL_REQUEST_TEMPLATE.md",
                "package.json", "pyproject.toml", "Cargo.toml", "go.mod", "build.gradle.kts", "tsconfig.json"
            )
            for (cand in exactCandidates) {
                treePaths.firstOrNull { it.equals(cand, ignoreCase = true) }?.let { preferred += it }
            }
            val workflows = treePaths.filter {
                it.startsWith(".github/workflows/", ignoreCase = true) &&
                    (it.endsWith(".yml", ignoreCase = true) || it.endsWith(".yaml", ignoreCase = true))
            }.take(2)
            preferred += workflows
            return preferred.distinct().take(5)
        }

        internal fun detectDcoRequirement(files: Collection<RepoFileContent>): Boolean =
            files.any { f ->
                val lower = f.content.lowercase(Locale.US)
                "signed-off-by" in lower || "dco" in lower || "developer certificate of origin" in lower
            }

        internal fun extractWorkflowCommands(files: Collection<RepoFileContent>): List<String> {
            val cmds = mutableListOf<String>()
            for (f in files) {
                if (f.path.endsWith(".yml", true) || f.path.endsWith(".yaml", true)) {
                    for (line in f.content.lines()) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("run:")) {
                            cmds += trimmed.removePrefix("run:").trim()
                        }
                    }
                } else if (f.path.equals("package.json", true)) {
                    val scripts = runCatching { JSONObject(f.content).optJSONObject("scripts") }.getOrNull()
                    scripts?.keys()?.forEach { key ->
                        if (key in setOf("test", "lint", "typecheck", "build", "check")) {
                            cmds += "npm run $key -> ${scripts.optString(key)}"
                        }
                    }
                }
            }
            return cmds.distinct().take(8)
        }

        internal fun buildGovernanceSummary(files: Collection<RepoFileContent>): String =
            files.joinToString("\n\n") { f ->
                "--- ${f.path} ---\n${f.content.take(1400)}"
            }.take(4000)

        internal fun selectCandidateFiles(
            issueTitle: String,
            issueBody: String,
            hints: List<String>,
            treePaths: List<String>,
            maxFiles: Int = 6
        ): List<String> {
            if (treePaths.isEmpty()) return emptyList()
            val text = "$issueTitle\n$issueBody\n${hints.joinToString("\n")}"
            val mentionedPaths = PATH_TOKEN_REGEX.findAll(text).map { it.value.lowercase(Locale.US) }.toSet()
            val tokens = IDENTIFIER_REGEX.findAll(text)
                .map { it.value.lowercase(Locale.US) }
                .filter { it !in STOPWORDS }
                .toSet()

            val scored = treePaths.mapNotNull { path ->
                val lower = path.lowercase(Locale.US)
                if (lower.startsWith(".github/workflows/")) return@mapNotNull null
                var score = 0
                for (mp in mentionedPaths) {
                    val cleanMp = mp.removePrefix("./")
                    if (lower == cleanMp || lower.endsWith("/$cleanMp")) score += 120
                    else if (cleanMp.substringAfterLast('/') == lower.substringAfterLast('/')) score += 60
                }
                val fileNameNoExt = lower.substringAfterLast('/').substringBeforeLast('.')
                for (tok in tokens) {
                    if (tok == fileNameNoExt) score += 45
                    else if (tok.length >= 4 && tok in lower) score += 14
                }
                if ("doc" in tokens || "readme" in tokens || "typo" in tokens) {
                    if (lower.endsWith(".md") || lower.endsWith(".mdx")) score += 20
                }
                if (score > 0) path to score else null
            }.sortedByDescending { it.second }

            val chosen = scored.take(maxFiles).map { it.first }.toMutableList()
            // Pull matching sibling test files so fixes stay test-aligned
            for (path in chosen.toList()) {
                if (chosen.size >= maxFiles) break
                val stem = path.substringAfterLast('/').substringBeforeLast('.').lowercase(Locale.US)
                if (stem.length < 3 || "test" in stem || "spec" in stem) continue
                val testMatch = treePaths.firstOrNull { cand ->
                    val cl = cand.lowercase(Locale.US)
                    cand !in chosen && stem in cl && ("test" in cl || "spec" in cl)
                }
                if (testMatch != null) chosen += testMatch
            }
            if (chosen.isEmpty()) {
                treePaths.firstOrNull { it.equals("README.md", true) }?.let { chosen += it }
            }
            return chosen.distinct().take(maxFiles)
        }

        private fun jsonStringArray(arr: JSONArray?, key: String): List<String> {
            if (arr == null) return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                obj.optString(key).trim().takeIf { it.isNotEmpty() }?.let { out += it }
            }
            return out
        }
    }
}
