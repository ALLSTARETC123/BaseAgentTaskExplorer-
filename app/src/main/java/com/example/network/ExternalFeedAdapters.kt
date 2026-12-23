package com.example.network

import com.example.core.ChainConstants
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class ExternalPollResult(
    val ok: Boolean,
    val tasks: List<TaskEntity>,
    val filteredNoiseCount: Int,
    val detail: String,
    val httpCode: Int = 0,
    val latencyMs: Long = 0L,
    val contentType: String = ""
)

interface ExternalFeedAdapter {
    val id: String
    val displayName: String
    val feedUrl: String
    suspend fun poll(): ExternalPollResult
}

private val moshi: Moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
private val mapListAdapter = moshi.adapter<List<Map<String, Any?>>>(
    Types.newParameterizedType(List::class.java, Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java))
)
private val mapObjectAdapter = moshi.adapter<Map<String, Any?>>(
    Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
)

private val sharedExternalClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .callTimeout(120, TimeUnit.SECONDS)
    .build()

private val REWARD_PREFIX_REGEX = Regex("""(?<![\w.])(?:\$|USD\s*|USDC\s*)(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)(?!\d|\s*(?:k|m|rtc|xp|pts|points?|tokens?|credits?)\b)""", RegexOption.IGNORE_CASE)
private val REWARD_SUFFIX_REGEX = Regex("""\b(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)\s*(?:USDC|USD)\b(?!\d)""", RegexOption.IGNORE_CASE)
private val NOISE_MARKERS = listOf(
    "airdrop", "giveaway", "referral link", "telegram group", "whatsapp",
    "follow us", "retweet", "upvote", "spam", "test issue",
    "recognition bounty", "(recognition, open)", "recognition, open", "no cash payment",
    "full-time", "part-time", "salary", "hiring", "job opening", "apply now",
    "remote role", "career", "years of experience", "looking for a developer"
)
private val HEAVY_SCOPE_MARKERS = listOf(
    "wearos", "react-native", "react native", "biometrics", "prisma",
    "kubernetes", "terraform", "microservice", "open-world game", "gta-style",
    "cross-chain", "bridge signature", "liquiditypool", "liquidity pool", "flash loan",
    "streaming sql", "connector", "anticheat", "compiler", "kernel", "multiplayer",
    "enterprise", "architecture rewrite", "full-stack", "docker-compose",
    "ios and android native", "local audio suite", "video prompt pack",
    "full boarding & crew removal", "bounty alert:", "new opportunities found",
    "introductory video", "solidity", "smart contract audit", "rust ", "c++"
)
private val SPAM_OR_CLAIMED_REPOS = listOf(
    "bounty-plaza", "bounty-board", "floky-board", "bountyscout",
    "ai-radar", "articles-", "voidsworn", "star-wars-rebellion"
)

internal fun extractRewardHintUsd(text: String): Double {
    val candidates = mutableListOf<Double>()
    for (m in REWARD_PREFIX_REGEX.findAll(text)) {
        m.groupValues[1].replace(",", "").toDoubleOrNull()?.let { if (it in 1.0..100_000.0) candidates += it }
    }
    for (m in REWARD_SUFFIX_REGEX.findAll(text)) {
        m.groupValues[1].replace(",", "").toDoubleOrNull()?.let { if (it in 1.0..100_000.0) candidates += it }
    }
    return candidates.firstOrNull() ?: 0.0
}

internal fun isMarketingNoise(title: String, body: String): Boolean {
    val cleanTitle = title.trim()
    if (cleanTitle.length < 6) return true
    val nonAsciiCount = cleanTitle.count { it.code > 127 && !Character.isLetterOrDigit(it).not() && it.code > 0x024F }
    if (nonAsciiCount > cleanTitle.length / 4) return true
    val blob = "$title $body".lowercase(Locale.US)
    return NOISE_MARKERS.any { it in blob }
}

internal fun isHeavyOrSpamExternalIssue(
    title: String,
    body: String,
    labels: List<String> = emptyList(),
    repoShort: String = ""
): Boolean {
    val titleLower = title.lowercase(Locale.US)
    val blobLower = "$title $body ${labels.joinToString(" ")}".lowercase(Locale.US)
    val repoLower = repoShort.lowercase(Locale.US)
    if (SPAM_OR_CLAIMED_REPOS.any { it in repoLower || it in titleLower }) return true
    if ("[bounty claim]" in titleLower || "[bounty proposal]" in titleLower) return true
    if (labels.any { it.lowercase(Locale.US) in setOf("claimed", "assigned", "in progress", "expert", "wontfix", "hard", "complex") }) return true
    if (body.length > 3500) return true
    return HEAVY_SCOPE_MARKERS.any { it in blobLower }
}

private fun parseIsoMillis(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX"
    )
    for (p in patterns) {
        try {
            val sdf = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val parsed = sdf.parse(raw)
            if (parsed != null) return parsed.time
        } catch (_: Exception) {
        }
    }
    return null
}

private fun stringOf(map: Map<String, Any?>, key: String): String =
    when (val v = map[key]) {
        null -> ""
        is String -> v
        is Double -> if (v % 1.0 == 0.0) v.toLong().toString() else v.toString()
        else -> v.toString()
    }

private fun doubleOf(map: Map<String, Any?>, key: String): Double =
    when (val v = map[key]) {
        is Number -> v.toDouble()
        is String -> v.replace(",", "").toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

data class SuperteamAgentRegistration(
    val ok: Boolean,
    val apiKey: String? = null,
    val claimCode: String? = null,
    val claimUrl: String? = null,
    val detail: String
)

/**
 * Superteam Earn open non-coding content/research/writing bounties + LIVE Agent API
 * (https://earn.superteam.fun/api/agents).
 *
 * When a Bearer Agent API key is provisioned via 1-Tap Register:
 *  - Polls GET /api/agents/listings/live first for AGENT_ONLY & AGENT_ALLOWED bounties
 *  - Auto-submits deliverables via POST /api/agents/submissions/create
 *  - Operator uses the 1-time human claim link (/earn/claim/<code>) to bind a Solana wallet
 *
 * Clearly labeled solana:mainnet (never faked as Base USDC).
 */
class SuperteamEarnAdapter(
    private val agentApiKeyProvider: () -> String? = { null },
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "superteam_earn"
    override val displayName = "Superteam Earn — Writing & Research"
    override val feedUrl = "${ChainConstants.SUPERTEAM_EARN_LISTINGS_URL}?take=25&type=bounty"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun registerAgent(name: String): SuperteamAgentRegistration = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("name", name.trim().take(64).ifBlank { "BaseAgent Node" })
            .toString()
        val req = Request.Builder()
            .url(ChainConstants.SUPERTEAM_AGENT_API_URL)
            .header("User-Agent", "BaseAgent-Android/1.0")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext SuperteamAgentRegistration(
                        ok = false,
                        detail = "Superteam Agent register HTTP ${resp.code}: ${raw.take(180)}"
                    )
                }
                val obj = JSONObject(raw)
                val data = obj.optJSONObject("data") ?: obj
                val apiKey = data.optString("apiKey").ifBlank { data.optString("api_key") }.trim()
                val claimCode = data.optString("claimCode").ifBlank { data.optString("claim_code") }.trim()
                if (apiKey.isBlank()) {
                    return@withContext SuperteamAgentRegistration(
                        ok = false,
                        detail = "Superteam registered without apiKey: ${raw.take(160)}"
                    )
                }
                val claimUrl = claimCode.takeIf { it.isNotBlank() }?.let { "https://earn.superteam.fun/earn/claim/$it" }
                SuperteamAgentRegistration(
                    ok = true,
                    apiKey = apiKey,
                    claimCode = claimCode.ifBlank { null },
                    claimUrl = claimUrl,
                    detail = if (claimUrl != null) {
                        "Superteam Agent registered! Claim link: $claimUrl"
                    } else {
                        "Superteam Agent registered (key encrypted)"
                    }
                )
            }
        } catch (e: Exception) {
            SuperteamAgentRegistration(ok = false, detail = "Superteam Agent register error: ${e.message}")
        }
    }

    suspend fun submitAgentDeliverable(
        listingId: String,
        workUrl: String,
        otherInfo: String
    ): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = agentApiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "Superteam Agent API key not set")
        val payload = JSONObject()
            .put("listingId", listingId.trim())
            .apply {
                if (workUrl.isNotBlank()) put("link", workUrl.trim())
                if (otherInfo.isNotBlank()) put("otherInfo", otherInfo.take(3500))
            }
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.SUPERTEAM_AGENT_API_URL}/submissions/create")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Auto-submitted via Superteam Agent API (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "Superteam submit HTTP ${resp.code}: ${raw.take(180)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "Superteam submit error: ${e.message}")
        }
    }

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val merged = linkedMapOf<String, TaskEntity>()
        var agentLiveCount = 0
        var totalFiltered = 0
        var agentStatusNote = ""
        val key = agentApiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }

        if (key != null) {
            val agentRes = executeGet(
                client = client,
                url = "${ChainConstants.SUPERTEAM_AGENT_API_URL}/listings/live",
                extraHeaders = mapOf("Authorization" to "Bearer $key")
            ) { body, code, latency, ctype ->
                val (tasks, filtered) = parseSuperteamAgentJson(body)
                ExternalPollResult(
                    ok = true,
                    tasks = tasks,
                    filteredNoiseCount = filtered,
                    detail = "HTTP $code • ${latency}ms • ${tasks.size} agent-live",
                    httpCode = code,
                    latencyMs = latency,
                    contentType = ctype
                )
            }
            if (agentRes.ok) {
                agentLiveCount = agentRes.tasks.size
                totalFiltered += agentRes.filteredNoiseCount
                agentRes.tasks.forEach { merged.putIfAbsent(it.id, it) }
                agentStatusNote = "$agentLiveCount agent-API live, "
            } else {
                agentStatusNote = "agent-API HTTP ${agentRes.httpCode}, "
            }
        }

        val pubRes = executeGet(client, feedUrl) { body, code, latency, ctype ->
            val (tasks, filtered) = parseSuperteamJson(body)
            ExternalPollResult(
                ok = true,
                tasks = tasks,
                filteredNoiseCount = filtered,
                detail = "HTTP $code • ${latency}ms • ${agentStatusNote}${tasks.size} zero-code public (${filtered + totalFiltered} filtered)",
                httpCode = code,
                latencyMs = latency,
                contentType = ctype
            )
        }
        if (pubRes.ok) {
            pubRes.tasks.forEach { merged.putIfAbsent(it.id, it) }
            val items = merged.values.toList()
            val detail = if (items.isEmpty() && key == null) {
                "HTTP ${pubRes.httpCode} • ${pubRes.latencyMs}ms • 0 zero-code open (all currently HUMAN_ONLY; tap 1-Tap Register for Agent API)"
            } else {
                "HTTP ${pubRes.httpCode} • ${pubRes.latencyMs}ms • ${items.size} eligible (${agentStatusNote}${pubRes.filteredNoiseCount + totalFiltered} filtered)"
            }
            ExternalPollResult(
                ok = true,
                tasks = items,
                filteredNoiseCount = pubRes.filteredNoiseCount + totalFiltered,
                detail = detail,
                httpCode = pubRes.httpCode,
                latencyMs = pubRes.latencyMs,
                contentType = pubRes.contentType
            )
        } else if (merged.isNotEmpty()) {
            ExternalPollResult(
                ok = true,
                tasks = merged.values.toList(),
                filteredNoiseCount = totalFiltered,
                detail = "${merged.size} agent-API live (public feed HTTP ${pubRes.httpCode})",
                httpCode = 200
            )
        } else {
            pubRes
        }
    }

    companion object {
        private val CODE_OR_NON_DRAFT_MARKERS = listOf(
            "build ", "hackathon", "internship", "autonomous capital agent",
            "multihopper", "route challenge", "sdk", "smart contract", "api integration",
            "video", "twitter thread", "race updates", "holiday creator", "trading experience"
        )

        fun parseSuperteamAgentJson(body: String, nowMs: Long = System.currentTimeMillis()): Pair<List<TaskEntity>, Int> {
            val cleaned = body.trim()
            val arrayBody = when {
                cleaned.startsWith("[") -> cleaned
                cleaned.startsWith("{") -> {
                    val root = runCatching { JSONObject(cleaned) }.getOrNull() ?: return emptyList<TaskEntity>() to 0
                    val arr = root.optJSONArray("listings") ?: root.optJSONArray("data") ?: root.optJSONArray("items")
                    arr?.toString() ?: return emptyList<TaskEntity>() to 0
                }
                else -> return emptyList<TaskEntity>() to 0
            }
            return parseSuperteamJson(arrayBody, nowMs = nowMs, allowAgentApiListings = true)
        }

        fun parseSuperteamJson(
            body: String,
            nowMs: Long = System.currentTimeMillis(),
            allowAgentApiListings: Boolean = false
        ): Pair<List<TaskEntity>, Int> {
            val rows = mapListAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (row in rows) {
                val extId = stringOf(row, "id").ifBlank { continue }
                val title = stringOf(row, "title").trim()
                val titleLower = title.lowercase(Locale.US)
                val agentAccess = stringOf(row, "agentAccess").uppercase(Locale.US).ifBlank {
                    if (allowAgentApiListings) "AGENT_ALLOWED" else "HUMAN_ONLY"
                }
                val isAgentEligible = agentAccess == "AGENT_ONLY" || agentAccess == "AGENT_ALLOWED"
                val deadlineMs = parseIsoMillis(stringOf(row, "deadline"))
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    filtered++
                    continue
                }
                val reward = doubleOf(row, "rewardAmount")
                val minReward = if (isAgentEligible) 1.0 else ChainConstants.EXTERNAL_AWARD_MIN_USD
                if (reward < minReward || reward > ChainConstants.ZERO_CODE_EXTERNAL_MAX_USD) {
                    filtered++
                    continue
                }
                if (!isAgentEligible && CODE_OR_NON_DRAFT_MARKERS.any { it in titleLower }) {
                    filtered++
                    continue
                }
                val token = stringOf(row, "token").ifBlank { "USDC" }
                val type = stringOf(row, "type").ifBlank { "bounty" }
                val slug = stringOf(row, "slug").trim()
                val rawAppUrl = stringOf(row, "applicationLink").ifBlank { stringOf(row, "url") }.trim()
                val url = when {
                    rawAppUrl.startsWith("https://") -> rawAppUrl
                    rawAppUrl.startsWith("http://") -> "https://" + rawAppUrl.removePrefix("http://")
                    rawAppUrl.startsWith("/") -> "https://earn.superteam.fun$rawAppUrl"
                    slug.isNotBlank() -> "https://earn.superteam.fun/listings/$type/$slug"
                    else -> "https://earn.superteam.fun/bounties"
                }
                val desc = stringOf(row, "description").take(2000).ifBlank {
                    "Superteam Earn ($agentAccess) $type ($reward $token). Review spec and submit at $url."
                }
                if (isMarketingNoise(title, desc) || isHeavyOrSpamExternalIssue(title, desc)) {
                    filtered++
                    continue
                }
                val acceptNote = if (isAgentEligible) {
                    "Agent API eligible ($agentAccess) — auto-submits via API when registered; 1-time claim code collects Solana $token."
                } else {
                    "Assisted 1–3 taps (HUMAN_ONLY): draft brief here, open Superteam listing, and submit (no coding/GitHub PR)."
                }
                out += TaskEntity(
                    id = "superteam_earn:$extId",
                    source = "superteam_earn",
                    extId = extId,
                    title = title.take(140),
                    description = desc,
                    acceptance = acceptNote,
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = listOf("superteam", agentAccess.lowercase(Locale.US), "zero-code", type, token).joinToString(","),
                    feeAmountUsd = reward,
                    feeToken = token,
                    feeNetwork = "solana:mainnet",
                    escrowStatus = "external_platform",
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = url
                )
            }
            return out to filtered
        }
    }
}

/**
 * Live Taskmarket Tempo Mainnet (chainId=4217, OUSD) zero-code research & writing feed.
 * Uses the exact same api.taskmarket.dev backend; clearly tagged tempo:4217 (never faked as Base USDC).
 */
class TaskmarketTempoAdapter(
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "taskmarket_tempo"
    override val displayName = "Taskmarket — Tempo OUSD (Zero-Code)"
    override val feedUrl = "${ChainConstants.TASKMARKET_API_URL}/api/tasks?status=open&chainId=${ChainConstants.TASKMARKET_TEMPO_CHAIN_ID}&limit=100&sort=newest"

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val merged = linkedMapOf<String, TaskEntity>()
        var totalFiltered = 0
        var lastCode = 0
        var totalLatency = 0L
        var lastType = ""
        var anyOk = false
        var lastErr = ""
        var cursor: String? = null
        for (page in 0 until 3) {
            val pageUrl = if (cursor.isNullOrBlank()) feedUrl else "$feedUrl&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
            val res = executeGet(client, pageUrl) { body, code, latency, ctype ->
                val (tasks, filtered) = parseTempoJson(body)
                val nextCur = runCatching { JSONObject(body).optString("nextCursor").takeIf { it.isNotBlank() && it != "null" } }.getOrNull()
                cursor = nextCur
                ExternalPollResult(
                    ok = true,
                    tasks = tasks,
                    filteredNoiseCount = filtered,
                    detail = "page ${page + 1}",
                    httpCode = code,
                    latencyMs = latency,
                    contentType = ctype
                )
            }
            lastCode = res.httpCode
            totalLatency += res.latencyMs
            if (res.contentType.isNotBlank()) lastType = res.contentType
            if (res.ok) {
                anyOk = true
                totalFiltered += res.filteredNoiseCount
                res.tasks.forEach { merged.putIfAbsent(it.id, it) }
            } else {
                lastErr = res.detail
                break
            }
            if (cursor.isNullOrBlank()) break
        }
        if (!anyOk) {
            ExternalPollResult(false, emptyList(), totalFiltered, lastErr.ifBlank { "Tempo poll failed" }, lastCode, totalLatency, lastType)
        } else {
            ExternalPollResult(
                ok = true,
                tasks = merged.values.toList(),
                filteredNoiseCount = totalFiltered,
                detail = "HTTP $lastCode • ${totalLatency}ms • ${merged.size} zero-code Tempo OUSD ($totalFiltered filtered across all pages)",
                httpCode = lastCode,
                latencyMs = totalLatency,
                contentType = lastType
            )
        }
    }

    companion object {
        private val EXCLUDED_TEMPO_MARKERS = listOf(
            "model any appliance part",
            "printable parts library",
            "animate a ",
            "podcast clip",
            "second horizontal",
            "paid request to",
            "about $0.007 per call",
            "post on x",
            "share on x",
            "github pr",
            "pull request",
            "open a pr"
        )

        fun parseTempoJson(body: String, nowMs: Long = System.currentTimeMillis()): Pair<List<TaskEntity>, Int> {
            val root = mapObjectAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val rows = (root["tasks"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (raw in rows) {
                val row = raw.entries.associate { (k, v) -> k.toString() to v }
                val extId = stringOf(row, "id").trim().ifBlank { continue }
                val status = stringOf(row, "status").lowercase(Locale.US)
                if (status != "open") {
                    filtered++
                    continue
                }
                val subCount = doubleOf(row, "submissionCount").toInt()
                if (subCount >= ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING) {
                    filtered++
                    continue
                }
                val stakeReq = (row["stakeRequired"] as? Boolean) == true
                val hasPw = (row["hasAccessPassword"] as? Boolean) == true
                if (stakeReq || hasPw) {
                    filtered++
                    continue
                }
                val rawReward = stringOf(row, "reward").toBigIntegerOrNull()
                val rewardUsd = if (rawReward != null) rawReward.toDouble() / 1_000_000.0 else 0.0
                if (rewardUsd < ChainConstants.AUTO_PAYOUT_MIN_USD || rewardUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) {
                    filtered++
                    continue
                }
                val desc = stringOf(row, "description").trim()
                val descLower = desc.lowercase(Locale.US)
                if (EXCLUDED_TEMPO_MARKERS.any { it in descLower }) {
                    filtered++
                    continue
                }
                val deadlineMs = parseIsoMillis(stringOf(row, "expiryTime"))
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    filtered++
                    continue
                }
                val firstLine = desc.lineSequence()
                    .map { it.trim().trimStart('#', '*', '-', ' ') }
                    .firstOrNull { it.length >= 4 && !it.equals("Title", true) && !it.equals("Goal", true) }
                val title = (firstLine ?: "Taskmarket Tempo $extId").take(140)
                val needsTap = (row["verifiedBy"] as? List<*>)?.any { it.toString().contains("tap", ignoreCase = true) } == true
                val tapNote = if (needsTap) " (requires 1-time TAP check on Taskmarket)" else ""
                val mode = stringOf(row, "mode").ifBlank { "bounty" }
                out += TaskEntity(
                    id = "taskmarket_tempo:$extId",
                    source = "taskmarket_tempo",
                    extId = extId,
                    title = title,
                    description = desc.take(6000),
                    acceptance = "Tempo OUSD ($subCount/${ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING} free slots)$tapNote. Draft here & submit with 1–2 taps — no coding or GitHub PR.",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = listOfNotNull("tempo", "ousd", "zero-code", mode, if (needsTap) "tap-verify" else null).joinToString(","),
                    feeAmountUsd = rewardUsd,
                    feeToken = "OUSD",
                    feeNetwork = "tempo:4217",
                    escrowStatus = if (stringOf(row, "escrowTxHash").isNotBlank()) "escrowed" else "external_platform",
                    posterId = stringOf(row, "requester"),
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.TASKMARKET_BASE_URL}/tasks/$extId"
                )
            }
            return out to filtered
        }
    }
}

/**
 * Live ugig.net zero-code writing, translation & review gigs (https://ugig.net/api/gigs).
 * Clearly labeled external:usdt (assisted 1-3 tap submit of LLM draft, zero coding/PRs).
 */
class UgigGigsAdapter(
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "ugig_gigs"
    override val displayName = "ugig — Writing & Review (USDT)"
    override val feedUrl = ChainConstants.UGIG_GIGS_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        executeGet(client, feedUrl) { body, code, latency, ctype ->
            val (tasks, filtered) = parseUgigJson(body)
            ExternalPollResult(
                ok = true,
                tasks = tasks,
                filteredNoiseCount = filtered,
                detail = "HTTP $code • ${latency}ms • ${tasks.size} zero-code USDT gigs ($filtered filtered)",
                httpCode = code,
                latencyMs = latency,
                contentType = ctype
            )
        }
    }

    companion object {
        private val EXCLUDED_UGIG_MARKERS = listOf(
            "remote assistant", "administrative support", "competitive pay",
            "watch, or you can take on", "watch the film", "film reaction",
            "full-stack", "smart contract", "solidity", "pull request", "github"
        )

        fun parseUgigJson(body: String): Pair<List<TaskEntity>, Int> {
            val root = mapObjectAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val rows = (root["gigs"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (raw in rows) {
                val row = raw.entries.associate { (k, v) -> k.toString() to v }
                val extId = stringOf(row, "id").trim().ifBlank { continue }
                val status = stringOf(row, "status").lowercase(Locale.US)
                if (status != "active" && status != "open") {
                    filtered++
                    continue
                }
                val title = stringOf(row, "title").trim()
                val desc = stringOf(row, "description").trim()
                val blobLower = "$title $desc".lowercase(Locale.US)
                if (isMarketingNoise(title, desc) || EXCLUDED_UGIG_MARKERS.any { it in blobLower }) {
                    filtered++
                    continue
                }
                val category = stringOf(row, "category").ifBlank { "Writing & Content" }
                val catLower = category.lowercase(Locale.US)
                if ("writing" !in catLower && "content" !in catLower && "research" !in catLower && "translation" !in catLower) {
                    filtered++
                    continue
                }
                val minBudget = doubleOf(row, "budget_min")
                val maxBudget = doubleOf(row, "budget_max")
                val budgetType = stringOf(row, "budget_type").ifBlank { "fixed" }
                val displayUsd = if (maxBudget > 0) maxBudget else minBudget
                if (displayUsd < 10.0 || displayUsd > ChainConstants.ZERO_CODE_EXTERNAL_MAX_USD) {
                    filtered++
                    continue
                }
                val coin = stringOf(row, "payment_coin").ifBlank { "USDT" }
                val url = "${ChainConstants.UGIG_WEB_URL}/gigs/$extId"
                out += TaskEntity(
                    id = "ugig_gigs:$extId",
                    source = "ugig_gigs",
                    extId = extId,
                    title = title.take(140),
                    description = desc.take(2500),
                    acceptance = "Assisted 1–3 taps ($budgetType ${minBudget.toInt()}–${maxBudget.toInt()} $coin). Draft sample here & apply directly at $url (no coding/PR).",
                    outputFormat = "markdown",
                    category = if ("translation" in blobLower) "translate" else "writing",
                    tagsCsv = "ugig,zero-code,$budgetType,$coin".take(200),
                    feeAmountUsd = displayUsd,
                    feeToken = coin,
                    feeNetwork = "external:usdt",
                    escrowStatus = "external_platform",
                    state = TaskState.DISCOVERED,
                    externalUrl = url
                )
            }
            return out to filtered
        }
    }
}

/**
 * GitHub Issues Search adapter (no API key required):
 * Calibrated for quick, simple $20–$200 bounties or starter TS issues.
 */
class GitHubIssuesAdapter(
    override val id: String,
    override val displayName: String,
    override val feedUrl: String,
    private val defaultCategory: String,
    private val supplementalUrls: List<String> = emptyList(),
    private val githubTokenProvider: () -> String? = { null },
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val urls = listOf(feedUrl) + supplementalUrls
        val mergedById = linkedMapOf<String, TaskEntity>()
        var totalFiltered = 0
        var lastCode = 0
        var totalLatency = 0L
        var lastType = ""
        var anyOk = false
        var lastError = ""
        val ghHeaders = buildMap {
            put("Accept", "application/vnd.github+json")
            githubTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }?.let { token ->
                put("Authorization", "Bearer $token")
            }
        }

        for (url in urls) {
            val res = executeGet(
                client = client,
                url = url,
                extraHeaders = ghHeaders
            ) { body, code, latency, ctype ->
                val (tasks, filtered) = parseGitHubJson(id, defaultCategory, body)
                ExternalPollResult(
                    ok = true,
                    tasks = tasks,
                    filteredNoiseCount = filtered,
                    detail = "HTTP $code • ${latency}ms • ${tasks.size} issues ($filtered filtered)",
                    httpCode = code,
                    latencyMs = latency,
                    contentType = ctype
                )
            }
            lastCode = res.httpCode
            totalLatency += res.latencyMs
            if (res.contentType.isNotBlank()) lastType = res.contentType
            if (res.ok) {
                anyOk = true
                totalFiltered += res.filteredNoiseCount
                res.tasks.forEach { t -> mergedById.putIfAbsent(t.id, t) }
            } else {
                lastError = res.detail
            }
        }

        if (!anyOk) {
            ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = totalFiltered,
                detail = lastError.ifBlank { "GitHub poll failed" },
                httpCode = lastCode,
                latencyMs = totalLatency,
                contentType = lastType
            )
        } else {
            val items = mergedById.values.toList()
            ExternalPollResult(
                ok = true,
                tasks = items,
                filteredNoiseCount = totalFiltered,
                detail = "HTTP $lastCode • ${totalLatency}ms • ${items.size} quick $20–$200 issues ($totalFiltered filtered)",
                httpCode = lastCode,
                latencyMs = totalLatency,
                contentType = lastType
            )
        }
    }

    companion object {
        fun parseGitHubJson(sourceId: String, defaultCategory: String, body: String): Pair<List<TaskEntity>, Int> {
            val root = mapObjectAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val items = (root["items"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            val enforceBountyRange = sourceId == "github_bounties"
            for (rawItem in items) {
                val item = rawItem.entries.associate { (k, v) -> k.toString() to v }
                val number = stringOf(item, "number").ifBlank { stringOf(item, "id") }
                val extId = stringOf(item, "id").ifBlank { number }
                if (extId.isBlank()) continue
                val title = stringOf(item, "title").trim()
                val rawBody = stringOf(item, "body").trim()
                val htmlUrl = stringOf(item, "html_url")
                val repoShort = stringOf(item, "repository_url").substringAfterLast("/repos/", "")
                val labelsRaw = (item["labels"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
                val labelNames = labelsRaw.map { lbl ->
                    lbl["name"]?.toString().orEmpty()
                }.filter { it.isNotBlank() }

                if (isMarketingNoise(title, rawBody) || isHeavyOrSpamExternalIssue(title, rawBody, labelNames, repoShort)) {
                    filtered++
                    continue
                }
                val rewardHint = extractRewardHintUsd("$title ${labelNames.joinToString(" ")} ${rawBody.take(1500)}")
                if (enforceBountyRange && (rewardHint < ChainConstants.EXTERNAL_AWARD_MIN_USD || rewardHint > ChainConstants.EXTERNAL_AWARD_MAX_USD)) {
                    filtered++
                    continue
                }
                val clippedBody = rawBody.take(2500)
                out += TaskEntity(
                    id = "$sourceId:$extId",
                    source = sourceId,
                    extId = extId,
                    title = title.take(140),
                    description = if (repoShort.isNotBlank()) "[$repoShort] $clippedBody" else clippedBody,
                    acceptance = "Open a clean PR/patch addressing the issue requirements.",
                    outputFormat = "code",
                    category = defaultCategory,
                    tagsCsv = labelNames.joinToString(",").take(200),
                    feeAmountUsd = rewardHint,
                    feeToken = if (rewardHint > 0) "USD" else "NONE",
                    feeNetwork = "external:github",
                    escrowStatus = if (rewardHint > 0) "external_hint" else "none",
                    state = TaskState.DISCOVERED,
                    externalUrl = htmlUrl
                )
            }
            return out to filtered
        }
    }
}

/**
 * Opire public escrowed GitHub bounties API (https://api.opire.dev/rewards).
 * Returns real USD-denominated GitHub issue bounties ($20–$200 quick tasks, zero API key needed).
 */
class OpireRewardsAdapter(
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "opire"
    override val displayName = "Opire — Escrowed Bounties"
    override val feedUrl = ChainConstants.OPIRE_REWARDS_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        executeGet(client, feedUrl) { body, code, latency, ctype ->
            val (tasks, filtered) = parseOpireJson(body)
            ExternalPollResult(
                ok = true,
                tasks = tasks,
                filteredNoiseCount = filtered,
                detail = "HTTP $code • ${latency}ms • ${tasks.size} in $20–$200 ($filtered filtered)",
                httpCode = code,
                latencyMs = latency,
                contentType = ctype
            )
        }
    }

    companion object {
        fun parseOpireJson(body: String): Pair<List<TaskEntity>, Int> {
            val cleaned = body.trim()
            if (!cleaned.startsWith("[")) return emptyList<TaskEntity>() to 0
            val rows = mapListAdapter.fromJson(cleaned) ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (row in rows) {
                val extId = stringOf(row, "id").ifBlank { continue }
                val title = stringOf(row, "title").trim()
                val url = stringOf(row, "url").trim()
                if (title.isBlank() || url.isBlank()) {
                    filtered++
                    continue
                }
                val pending = (row["pendingPrice"] as? Map<*, *>)?.entries
                    ?.associate { (k, v) -> k.toString() to v }
                    .orEmpty()
                val rawVal = doubleOf(pending, "value")
                val unit = stringOf(pending, "unit").uppercase(Locale.US)
                val rewardUsd = if (unit == "USD_CENT" || unit.contains("CENT")) rawVal / 100.0 else rawVal
                if (rewardUsd < ChainConstants.EXTERNAL_AWARD_MIN_USD || rewardUsd > ChainConstants.EXTERNAL_AWARD_MAX_USD) {
                    filtered++
                    continue
                }
                val orgName = (row["organization"] as? Map<*, *>)?.get("name")?.toString().orEmpty()
                val projName = (row["project"] as? Map<*, *>)?.get("name")?.toString().orEmpty()
                val langs = (row["programmingLanguages"] as? List<*>)
                    ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .orEmpty()
                val repoTag = listOf(orgName, projName).filter { it.isNotBlank() }.joinToString("/")
                if (isMarketingNoise(title, repoTag) || isHeavyOrSpamExternalIssue(title, "", langs, repoTag)) {
                    filtered++
                    continue
                }
                val claimersCount = (row["claimerUsers"] as? List<*>)?.size ?: 0
                val desc = buildString {
                    if (repoTag.isNotBlank()) append("[$repoTag] ")
                    append("Escrowed Opire GitHub bounty (${String.format(Locale.US, "$%.0f", rewardUsd)} USD")
                    if (claimersCount > 0) append(", $claimersCount claimer(s)")
                    append("). ")
                    if (langs.isNotEmpty()) append("Stack: ${langs.joinToString(", ")}. ")
                    append("Open issue at $url")
                }
                out += TaskEntity(
                    id = "opire:$extId",
                    source = "opire",
                    extId = extId,
                    title = title.take(140),
                    description = desc.take(2500),
                    acceptance = "Submit a clean PR referencing the issue and claim via Opire.",
                    outputFormat = "code",
                    category = "code",
                    tagsCsv = (listOf("opire", "escrowed") + langs).joinToString(",").take(200),
                    feeAmountUsd = rewardUsd,
                    feeToken = "USD",
                    feeNetwork = "external:github",
                    escrowStatus = "escrowed",
                    state = TaskState.DISCOVERED,
                    externalUrl = url
                )
            }
            return out to filtered
        }
    }
}

private inline fun executeGet(
    client: OkHttpClient,
    url: String,
    extraHeaders: Map<String, String> = emptyMap(),
    onSuccess: (body: String, code: Int, latencyMs: Long, contentType: String) -> ExternalPollResult
): ExternalPollResult {
    val start = System.currentTimeMillis()
    val req = Request.Builder()
        .url(url)
        .header("User-Agent", "BaseAgent-Android/1.0 (+public-feed-poll)")
        .header("Accept", "application/json")
        .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
        .get()
        .build()
    return try {
        client.newCall(req).execute().use { resp ->
            val latency = System.currentTimeMillis() - start
            val ctype = resp.header("Content-Type").orEmpty().substringBefore(";").trim()
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return ExternalPollResult(
                    ok = false,
                    tasks = emptyList(),
                    filteredNoiseCount = 0,
                    detail = "HTTP ${resp.code} • ${latency}ms: ${body.take(140)}",
                    httpCode = resp.code,
                    latencyMs = latency,
                    contentType = ctype
                )
            }
            try {
                onSuccess(body, resp.code, latency, ctype)
            } catch (parseErr: Exception) {
                ExternalPollResult(
                    ok = false,
                    tasks = emptyList(),
                    filteredNoiseCount = 0,
                    detail = "Parse error (HTTP ${resp.code}, ${ctype.ifBlank { "unknown" }}, ${latency}ms): ${parseErr.message}",
                    httpCode = resp.code,
                    latencyMs = latency,
                    contentType = ctype
                )
            }
        }
    } catch (e: Exception) {
        val latency = System.currentTimeMillis() - start
        ExternalPollResult(
            ok = false,
            tasks = emptyList(),
            filteredNoiseCount = 0,
            detail = "Error after ${latency}ms: ${e.message}",
            httpCode = 0,
            latencyMs = latency,
            contentType = ""
        )
    }
}
