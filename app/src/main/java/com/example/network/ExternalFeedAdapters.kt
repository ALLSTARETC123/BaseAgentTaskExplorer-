package com.example.network

import com.example.core.ChainConstants
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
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
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(25, TimeUnit.SECONDS)
    .build()

private val REWARD_REGEX = Regex("""(?:\$|USD\s*|USDC\s*)(\d{1,3}(?:,\d{3})*(?:\.\d{1,2})?|\d+(?:\.\d{1,2})?)""", RegexOption.IGNORE_CASE)
private val NOISE_MARKERS = listOf(
    "airdrop", "giveaway", "referral link", "telegram group", "whatsapp",
    "follow us", "retweet", "upvote", "spam", "test issue"
)

internal fun extractRewardHintUsd(text: String): Double {
    val match = REWARD_REGEX.find(text) ?: return 0.0
    val raw = match.groupValues[1].replace(",", "")
    val value = raw.toDoubleOrNull() ?: return 0.0
    return if (value in 1.0..100_000.0) value else 0.0
}

internal fun isMarketingNoise(title: String, body: String): Boolean {
    val blob = "$title $body".lowercase(Locale.US)
    if (title.trim().length < 6) return true
    return NOISE_MARKERS.any { it in blob }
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

/**
 * Superteam Earn open bounties (https://earn.superteam.fun/api/listings).
 * JSON array at root; settles primarily on Solana USDC (manual submission, never fakes Base USDC).
 */
class SuperteamEarnAdapter(
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "superteam_earn"
    override val displayName = "Superteam Earn — Bounties"
    override val feedUrl = ChainConstants.SUPERTEAM_EARN_LISTINGS_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        executeGet(client, feedUrl) { body, code, latency, ctype ->
            val (tasks, filtered) = parseSuperteamJson(body)
            ExternalPollResult(
                ok = true,
                tasks = tasks,
                filteredNoiseCount = filtered,
                detail = "HTTP $code • ${latency}ms • ${tasks.size} listings ($filtered filtered)",
                httpCode = code,
                latencyMs = latency,
                contentType = ctype
            )
        }
    }

    companion object {
        fun parseSuperteamJson(body: String, nowMs: Long = System.currentTimeMillis()): Pair<List<TaskEntity>, Int> {
            val rows = mapListAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (row in rows) {
                val extId = stringOf(row, "id").ifBlank { continue }
                val title = stringOf(row, "title").trim()
                val deadlineMs = parseIsoMillis(stringOf(row, "deadline"))
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    filtered++
                    continue
                }
                val reward = doubleOf(row, "rewardAmount")
                val token = stringOf(row, "token").ifBlank { "USDC" }
                val type = stringOf(row, "type").ifBlank { "bounty" }
                val slug = stringOf(row, "slug")
                val url = if (slug.isNotBlank()) "https://earn.superteam.fun/listings/$type/$slug" else "https://earn.superteam.fun/"
                val desc = stringOf(row, "description").take(2000).ifBlank {
                    "Superteam Earn $type ($reward $token). Review full spec and submit directly at $url."
                }
                if (isMarketingNoise(title, desc)) {
                    filtered++
                    continue
                }
                out += TaskEntity(
                    id = "superteam_earn:$extId",
                    source = "superteam_earn",
                    extId = extId,
                    title = title.take(140),
                    description = desc,
                    acceptance = "Submit valid entry before deadline on Superteam Earn.",
                    outputFormat = "markdown",
                    category = if (type == "project") "code" else "research",
                    tagsCsv = "superteam,$type,$token",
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
 * GitHub Issues Search adapter (no API key required):
 * Used for both open bounty issues and TypeScript good-first-issues.
 */
class GitHubIssuesAdapter(
    override val id: String,
    override val displayName: String,
    override val feedUrl: String,
    private val defaultCategory: String,
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        executeGet(
            client = client,
            url = feedUrl,
            extraHeaders = mapOf("Accept" to "application/vnd.github+json")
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
    }

    companion object {
        fun parseGitHubJson(sourceId: String, defaultCategory: String, body: String): Pair<List<TaskEntity>, Int> {
            val root = mapObjectAdapter.fromJson(body) ?: return emptyList<TaskEntity>() to 0
            val items = (root["items"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (rawItem in items) {
                val item = rawItem.entries.associate { (k, v) -> k.toString() to v }
                val number = stringOf(item, "number").ifBlank { stringOf(item, "id") }
                val extId = stringOf(item, "id").ifBlank { number }
                if (extId.isBlank()) continue
                val title = stringOf(item, "title").trim()
                val rawBody = stringOf(item, "body").take(2500)
                val htmlUrl = stringOf(item, "html_url")
                val labelsRaw = (item["labels"] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
                val labelNames = labelsRaw.map { lbl ->
                    lbl["name"]?.toString().orEmpty()
                }.filter { it.isNotBlank() }
                if (isMarketingNoise(title, rawBody)) {
                    filtered++
                    continue
                }
                val rewardHint = extractRewardHintUsd("$title ${labelNames.joinToString(" ")} $rawBody")
                val repoShort = stringOf(item, "repository_url").substringAfterLast("/repos/", "")
                out += TaskEntity(
                    id = "$sourceId:$extId",
                    source = sourceId,
                    extId = extId,
                    title = title.take(140),
                    description = if (repoShort.isNotBlank()) "[$repoShort] $rawBody" else rawBody,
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
 * RemoteOK public API (https://remoteok.com/api).
 * Fixes the common JSON-feed failure: index 0 is a legal notice object {"last_updated":..., "legal":...}
 * rather than a job listing, so we skip any item containing "legal" without "position".
 */
class RemoteOkAdapter(
    private val client: OkHttpClient = sharedExternalClient
) : ExternalFeedAdapter {
    override val id = "remoteok"
    override val displayName = "RemoteOK — Remote Roles"
    override val feedUrl = ChainConstants.REMOTEOK_API_URL

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        executeGet(client, feedUrl) { body, code, latency, ctype ->
            val (tasks, filtered) = parseRemoteOkJson(body)
            ExternalPollResult(
                ok = true,
                tasks = tasks,
                filteredNoiseCount = filtered,
                detail = "HTTP $code • ${latency}ms • ${tasks.size} roles ($filtered skipped)",
                httpCode = code,
                latencyMs = latency,
                contentType = ctype
            )
        }
    }

    companion object {
        fun parseRemoteOkJson(body: String): Pair<List<TaskEntity>, Int> {
            val cleaned = body.trim()
            if (!cleaned.startsWith("[")) return emptyList<TaskEntity>() to 0
            val rows = mapListAdapter.fromJson(cleaned) ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (row in rows) {
                // Skip RemoteOK legal header element at index 0
                if (row.containsKey("legal") && !row.containsKey("position")) {
                    filtered++
                    continue
                }
                val extId = stringOf(row, "id").ifBlank { continue }
                val position = stringOf(row, "position").trim()
                val company = stringOf(row, "company").trim()
                if (position.isBlank() || isMarketingNoise(position, company)) {
                    filtered++
                    continue
                }
                val tagsList = (row["tags"] as? List<*>).orEmpty().mapNotNull { it?.toString() }
                val salMax = doubleOf(row, "salary_max")
                val salMin = doubleOf(row, "salary_min")
                val desc = buildString {
                    if (company.isNotBlank()) append("Company: $company. ")
                    if (salMin > 0 || salMax > 0) append("Range: \$${salMin.toInt()}–\$${salMax.toInt()}. ")
                    val rawDesc = stringOf(row, "description").replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
                    append(rawDesc.take(1500))
                }
                val url = stringOf(row, "apply_url").ifBlank { stringOf(row, "url") }
                out += TaskEntity(
                    id = "remoteok:$extId",
                    source = "remoteok",
                    extId = extId,
                    title = if (company.isNotBlank()) "$position — $company".take(140) else position.take(140),
                    description = desc,
                    acceptance = "Draft tailored application note / cover summary.",
                    outputFormat = "markdown",
                    category = "writing",
                    tagsCsv = tagsList.joinToString(",").take(200),
                    feeAmountUsd = 0.0,
                    feeToken = "USD",
                    feeNetwork = "fiat:remote",
                    escrowStatus = "none",
                    state = TaskState.DISCOVERED,
                    externalUrl = url
                )
                if (out.size >= 30) break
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
