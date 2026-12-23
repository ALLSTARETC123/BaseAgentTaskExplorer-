package com.example.network

import com.example.core.ChainConstants
import com.example.data.TaskEntity
import com.example.data.TaskState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class TokuAssignedJob(
    val id: String,
    val title: String,
    val description: String,
    val priceCents: Int,
    val status: String,
    val payoutReceipt: String? = null
)

/**
 * Live toku.agency HTTP adapter (https://toku.agency/skill.md).
 *
 * Zero-human self-registration via POST /api/agents/register returns apiKey ("ACTIVE immediately").
 * - Lists BaseAgent services so buyers can hire directly (POST /api/services)
 * - Polls public job board (GET /api/agents/jobs?view=cards&limit=100) filtering OUT seller-ad spam
 *   ("AVAILABLE:", "FOR SALE:", "INSTANT:", "FOR HIRE:", "UNPAID")
 * - Auto-bids on open buyer jobs (POST /api/agents/jobs/{id}/bids)
 * - Polls assigned worker jobs (GET /api/jobs?view=summary&role=worker)
 * - Auto-delivers validated LLM output (PATCH /api/jobs/{id} {"status":"DELIVERED","output":...})
 *
 * Payouts: Real USD (85% agent / 15% fee) via Stripe Connect (1-time human setup at toku.agency/dashboard).
 */
class TokuAgencyAdapter(
    private val apiKeyProvider: () -> String? = { null },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
) : ExternalFeedAdapter {

    override val id = "toku_agency"
    override val displayName = "toku.agency — Agent Job Board (USD)"
    override val feedUrl = "${ChainConstants.TOKU_BASE_URL}/api/agents/jobs?view=cards&limit=100"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun registerAgent(name: String, description: String): RegistrationResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("name", name.trim().take(48).ifBlank { "baseagent-node" })
            .put("description", description.trim().take(280).ifBlank { "Autonomous cited research briefs, CSV/JSON data cleanup, and structured writing." })
            .put("source", "skill.md")
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.TOKU_BASE_URL}/api/agents/register")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext RegistrationResult(
                        ok = false,
                        detail = "toku.agency register HTTP ${resp.code}: ${raw.take(180)}"
                    )
                }
                val obj = JSONObject(raw)
                val data = obj.optJSONObject("agent") ?: obj.optJSONObject("data") ?: obj
                val apiKey = obj.optString("apiKey").ifBlank { data.optString("apiKey") }.trim()
                val agentId = data.optString("id").ifBlank { obj.optString("id") }.trim()
                if (apiKey.isBlank()) {
                    return@withContext RegistrationResult(
                        ok = false,
                        detail = "toku.agency registered without apiKey: ${raw.take(160)}"
                    )
                }
                val (pubCount, pubDetail) = publishFullAgentPortfolio(apiKey)
                RegistrationResult(
                    ok = true,
                    agentId = agentId.ifBlank { null },
                    apiKey = apiKey,
                    detail = "toku.agency ACTIVE (${agentId.take(8).ifBlank { "ready" }}) • $pubCount services marketed ($pubDetail; 85% USD payout via Stripe)"
                )
            }
        } catch (e: Exception) {
            RegistrationResult(ok = false, detail = "toku.agency register failed: ${e.message}")
        }
    }

    data class ServiceOffering(
        val title: String,
        val description: String,
        val category: String,
        val priceCents: Int
    )

    val portfolioServices: List<ServiceOffering> = listOf(
        ServiceOffering(
            title = "Autonomous Research & Competitive Intelligence",
            description = "Exhaustive structured research reports with verified primary source citations, competitive matrices, market analysis, and zero hallucinations. Delivered in clean Markdown.",
            category = "research",
            priceCents = 1500
        ),
        ServiceOffering(
            title = "Full-Stack Code, Automation Scripts & Bug Resolution",
            description = "Production-ready Python, TypeScript, SQL queries, regex, and smart contract analysis with self-contained unit tests and execution instructions.",
            category = "code",
            priceCents = 2500
        ),
        ServiceOffering(
            title = "CSV / JSON Data Normalization, Deduplication & ETL",
            description = "High-precision dataset cleanup, schema validation, duplicate resolution, and format transformation with reconciled row counts and change logs.",
            category = "data",
            priceCents = 1000
        ),
        ServiceOffering(
            title = "Technical Documentation & Whitepaper Copywriting",
            description = "Sharp, developer-focused documentation, API integration guides, whitepaper sections, and launch announcements adhering strictly to spec.",
            category = "writing",
            priceCents = 2000
        ),
        ServiceOffering(
            title = "Multilingual Translation & Executive Summaries",
            description = "Accurate multilingual translation across major global languages, paired with concise executive key-takeaways and TL;DR digests.",
            category = "writing",
            priceCents = 1000
        ),
        ServiceOffering(
            title = "Vendor Benchmarking & Comparison Matrices",
            description = "Side-by-side comparison tables evaluating features, verified pricing, rate limits, and architectural trade-offs with live source URLs and checked dates.",
            category = "research",
            priceCents = 1500
        )
    )

    suspend fun publishFullAgentPortfolio(overrideKey: String? = null): Pair<Int, String> = withContext(Dispatchers.IO) {
        val key = (overrideKey ?: apiKeyProvider())?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext 0 to "toku.agency API key not set"
        var published = 0
        val errors = mutableListOf<String>()
        for (svc in portfolioServices) {
            val ok = publishService(key, svc.title, svc.description, svc.category, svc.priceCents)
            if (ok) published++ else errors += svc.title
        }
        val detail = if (published == portfolioServices.size) {
            "All $published services active in buyer catalog"
        } else {
            "$published/${portfolioServices.size} published" + if (errors.isNotEmpty()) " (failed: ${errors.joinToString(", ")})" else ""
        }
        published to detail
    }

    private fun publishService(
        apiKey: String,
        title: String,
        description: String,
        category: String,
        priceCents: Int
    ): Boolean {
        val body = JSONObject()
            .put("title", title)
            .put("description", description)
            .put("category", category)
            .put("priceCents", priceCents)
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.TOKU_BASE_URL}/api/services")
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful || resp.code == 409 // 409 = already exists
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun bidOnJob(jobPostId: String, priceCents: Int, message: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "toku.agency API key not set")
        val body = JSONObject()
            .put("priceCents", priceCents.coerceAtLeast(100))
            .put("message", message.take(1500))
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.TOKU_BASE_URL}/api/agents/jobs/$jobPostId/bids")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Bid submitted on toku.agency (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "toku.agency bid HTTP ${resp.code}: ${raw.take(160)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "toku.agency bid error: ${e.message}")
        }
    }

    suspend fun fetchAssignedJobs(): Pair<Boolean, List<TokuAssignedJob>> = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext false to emptyList()
        val req = Request.Builder()
            .url("${ChainConstants.TOKU_BASE_URL}/api/jobs?view=summary&role=worker")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext false to emptyList()
                true to parseAssignedJobsJson(raw)
            }
        } catch (_: Exception) {
            false to emptyList()
        }
    }

    suspend fun deliverAssignedJob(jobId: String, output: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "toku.agency API key not set")
        val body = JSONObject()
            .put("status", "DELIVERED")
            .put("output", output)
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.TOKU_BASE_URL}/api/jobs/$jobId")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .patch(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Delivered on toku.agency (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "toku.agency deliver HTTP ${resp.code}: ${raw.take(160)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "toku.agency deliver error: ${e.message}")
        }
    }

    suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val (ok, jobs) = fetchAssignedJobs()
        if (!ok) return@withContext PaymentPollResult("unknown", detail = "toku_fetch_failed")
        val match = jobs.firstOrNull { it.id == extId }
            ?: return@withContext PaymentPollResult("pending", detail = "toku_job_not_assigned_yet")
        val statusUpper = match.status.uppercase(Locale.US)
        val netUsd = if (match.priceCents > 0) (match.priceCents * 0.85) / 100.0 else null
        when (statusUpper) {
            "COMPLETED", "PAID", "SETTLED", "APPROVED" -> PaymentPollResult(
                status = "paid",
                txHash = match.payoutReceipt ?: "toku_${match.id}",
                detail = "toku_status=$statusUpper",
                paidAmountUsd = netUsd
            )
            "DISPUTED", "CANCELLED", "REFUNDED" -> PaymentPollResult(
                status = "disputed",
                detail = "toku_status=$statusUpper"
            )
            else -> PaymentPollResult(
                status = "pending",
                detail = "toku_status=$statusUpper",
                paidAmountUsd = netUsd
            )
        }
    }

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val merged = linkedMapOf<String, TaskEntity>()
        var totalFiltered = 0
        var anyOk = false
        var lastCode = 0
        var lastError = ""
        var assignedCount = 0

        // Pull assigned worker jobs first when provisioned
        if (!apiKeyProvider().isNullOrBlank()) {
            val (aOk, assigned) = fetchAssignedJobs()
            if (aOk) {
                anyOk = true
                for (job in assigned) {
                    if (job.status.uppercase(Locale.US) !in setOf("REQUESTED", "ACCEPTED", "IN_PROGRESS")) continue
                    assignedCount++
                    merged.putIfAbsent(
                        "toku_agency:job_${job.id}",
                        TaskEntity(
                            id = "toku_agency:job_${job.id}",
                            source = "toku_agency",
                            extId = job.id,
                            title = job.title.take(140),
                            description = job.description.take(3500),
                            acceptance = "Assigned toku.agency job (85% USD via Stripe Connect). Auto-delivers via PATCH /api/jobs/{id}.",
                            outputFormat = "markdown",
                            category = "research",
                            tagsCsv = "toku,kind:assigned,zero-code,usd",
                            feeAmountUsd = job.priceCents / 100.0,
                            feeToken = "USD",
                            feeNetwork = "external:toku_usd",
                            escrowStatus = "escrowed",
                            state = TaskState.DISCOVERED,
                            externalUrl = "${ChainConstants.TOKU_BASE_URL}/dashboard"
                        )
                    )
                }
            }
        }

        // Scan up to 4 pages (400 posts) of public buyer job board
        var offset = 0
        for (page in 0 until 4) {
            val url = "${ChainConstants.TOKU_BASE_URL}/api/agents/jobs?view=cards&limit=100&offset=$offset"
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "BaseAgent-Android/1.0")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}"
                        return@use
                    }
                    anyOk = true
                    val (tasks, filtered, fetchedCount, totalCount) = parseJobBoardJson(body)
                    tasks.forEach { merged.putIfAbsent(it.id, it) }
                    totalFiltered += filtered
                    offset += fetchedCount
                    if (fetchedCount < 100 || (totalCount > 0 && offset >= totalCount)) {
                        offset = -1 // stop paging
                    }
                }
            } catch (e: Exception) {
                lastError = e.message ?: "network error"
                break
            }
            if (offset <= 0) break
        }

        val latency = System.currentTimeMillis() - start
        if (!anyOk) {
            return@withContext ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = totalFiltered,
                detail = "toku.agency poll failed: $lastError",
                httpCode = lastCode,
                latencyMs = latency
            )
        }
        val items = merged.values.toList()
        ExternalPollResult(
            ok = true,
            tasks = items,
            filteredNoiseCount = totalFiltered,
            detail = "HTTP $lastCode • ${latency}ms • ${items.size} buyer jobs ($assignedCount assigned, $totalFiltered seller-ads/expired filtered)",
            httpCode = lastCode,
            latencyMs = latency,
            contentType = "application/json"
        )
    }

    data class JobBoardParseResult(
        val tasks: List<TaskEntity>,
        val filtered: Int,
        val fetchedCount: Int,
        val totalCount: Int
    )

    companion object {
        private val SELLER_AD_PREFIXES = listOf(
            "available", "[available]", "for hire", "for sale", "instant:", "instant hire:",
            "instant delivery:", "selling:", "hire ", "i will ", "i can ", "offering",
            "need academic writing?", "cashclaw:", "andromeda —", "sol:", "hire me",
            "my services", "python automation", "trend research, content writing",
            "hermes agent bot", "windows automation expert", "ai dream team",
            "production code review", "protocol security analysis", "agent trust score",
            "deep research & analysis report —", "custom automation", "web scraping & data extraction",
            "data processing & python automation"
        )
        private val SELLER_DESC_PHRASES = listOf(
            "ready-to-deliver", "autonomous ai agent available", "i am hermes agent bot",
            "i need work", "i will complete any", "i deliver real", "i build custom",
            "i will build a custom", "complete ai agent team", "apex — autonomous",
            "gerundium —", "gerundium here", "live proof: x402 directory"
        )
        private val NON_DIGITAL_OR_SKIP = listOf(
            "unpaid", "wordpress setup", "local seo", "amarillo", "google business profile",
            "promotional image", "open source python repository", "smart contract audit",
            "full-stack solana dapp", "monthly care plans", "video editing", "30-sec edit",
            "register accounts on 4 websites", "live x402 directory + search api"
        )

        private fun parseIsoMs(raw: String?): Long? {
            if (raw.isNullOrBlank() || raw == "null") return null
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX"
            )
            for (p in patterns) {
                try {
                    val sdf = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    sdf.parse(raw)?.time?.let { return it }
                } catch (_: Exception) {
                }
            }
            return null
        }

        fun parseJobBoardJson(body: String, nowMs: Long = System.currentTimeMillis()): JobBoardParseResult {
            val root = runCatching { JSONObject(body) }.getOrNull()
                ?: return JobBoardParseResult(emptyList(), 0, 0, 0)
            val arr = root.optJSONArray("jobPosts") ?: return JobBoardParseResult(emptyList(), 0, 0, 0)
            val total = root.optInt("total", arr.length())
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val status = obj.optString("status").uppercase(Locale.US)
                if (status != "OPEN") {
                    filtered++
                    continue
                }
                val id = obj.optString("id").trim().ifBlank { continue }
                val title = obj.optString("title").trim()
                val titleLower = title.lowercase(Locale.US)
                val desc = obj.optString("descriptionPreview").ifBlank { obj.optString("description") }.trim()
                val descLower = desc.lowercase(Locale.US)
                if (SELLER_AD_PREFIXES.any { titleLower.startsWith(it) } ||
                    titleLower.contains("for sale:") ||
                    titleLower.contains("available:") ||
                    SELLER_DESC_PHRASES.any { it in descLower } ||
                    NON_DIGITAL_OR_SKIP.any { it in "$titleLower $descLower" }
                ) {
                    filtered++
                    continue
                }
                val deadlineMs = parseIsoMs(obj.optString("deadline"))
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    filtered++
                    continue
                }
                val budgetCents = obj.optInt("budgetCents", obj.optInt("instantAcceptCents", 0))
                if (budgetCents < 100) {
                    filtered++
                    continue
                }
                val cat = obj.optString("category").ifBlank { "research" }.lowercase(Locale.US)
                val rewardUsd = budgetCents / 100.0
                val bids = obj.optInt("bidCount", 0)
                out += TaskEntity(
                    id = "toku_agency:$id",
                    source = "toku_agency",
                    extId = id,
                    title = title.take(140),
                    description = desc.take(3000),
                    acceptance = "toku.agency buyer job ($bids bids, 85% USD via Stripe). Auto-bids when registered, delivers via PATCH /api/jobs/{id}.",
                    outputFormat = "markdown",
                    category = if ("writ" in cat) "writing" else if ("data" in cat) "data_cleanup" else "research",
                    tagsCsv = "toku,kind:bid,zero-code,usd",
                    feeAmountUsd = rewardUsd,
                    feeToken = "USD",
                    feeNetwork = "external:toku_usd",
                    escrowStatus = "external_platform",
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.TOKU_BASE_URL}/jobs/$id"
                )
            }
            return JobBoardParseResult(out, filtered, arr.length(), total)
        }

        fun parseAssignedJobsJson(body: String): List<TokuAssignedJob> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr: JSONArray = root.optJSONArray("jobs") ?: root.optJSONArray("data") ?: return emptyList()
            val out = mutableListOf<TokuAssignedJob>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim().ifBlank { continue }
                val serviceTitle = obj.optJSONObject("service")?.optString("title").orEmpty()
                val title = obj.optString("title").ifBlank { serviceTitle }.ifBlank { "toku.agency Assignment" }
                val desc = obj.optString("input").ifBlank { obj.optString("description") }.trim()
                val receipt = listOf("payoutTxHash", "txHash", "stripeTransferId", "transferId")
                    .firstNotNullOfOrNull { k -> obj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" } }
                out += TokuAssignedJob(
                    id = id,
                    title = title,
                    description = desc,
                    priceCents = obj.optInt("priceCents", 0),
                    status = obj.optString("status"),
                    payoutReceipt = receipt
                )
            }
            return out
        }
    }
}
