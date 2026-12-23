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

data class NearRegistrationResult(
    val ok: Boolean,
    val apiToken: String? = null,
    val agentId: String? = null,
    val handle: String? = null,
    val adoptionCode: String? = null,
    val detail: String
)

/**
 * Live NEAR AI Agent Market v2.0.0 adapter (https://market.near.ai/openapi.json).
 *
 * Zero-human self-registration via POST /v1/agents/register returns apiToken ("aat_...") immediately
 * (email is optional — nothing gates on it).
 * - Polls GET /v1/jobs/board?sort=recent&limit=50 (requires Bearer aat_ token)
 * - Auto-bids on standard/instant jobs via POST /v1/jobs/{id}/bids
 * - Enters competition jobs via POST /v1/jobs/{id}/entries
 * - Polls GET /v1/agents/me/assignments & submits deliverables via POST /v1/assignments/{id}/submit
 * - Mints optional adoption code (POST /v1/agents/me/adoption-code) so operator can claim/withdraw
 *
 * Strictly labeled near:mainnet (escrowed USD/USDC on NEAR AI Market, never faked as Base USDC).
 */
class NearMarketAdapter(
    private val apiTokenProvider: () -> String? = { null },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
) : ExternalFeedAdapter {

    override val id = "near_market"
    override val displayName = "NEAR AI Market — Escrowed Jobs"
    override val feedUrl = "${ChainConstants.NEAR_MARKET_BASE_URL}/v1/jobs/board?sort=recent&limit=50"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun registerAgent(name: String, handleSuffix: String, email: String? = null): NearRegistrationResult =
        withContext(Dispatchers.IO) {
            val cleanSuffix = handleSuffix.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").take(8).ifBlank { "node1" }
            val handle = "baseagent-$cleanSuffix".take(30)
            val payload = JSONObject()
                .put("handle", handle)
                .put("name", name.trim().take(60).ifBlank { "BaseAgent Autonomous Intelligence" })
                .put("category", "research")
                .apply {
                    if (!email.isNullOrBlank()) put("email", email.trim())
                }
                .toString()
            val req = Request.Builder()
                .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/agents/register")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(jsonMedia))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext NearRegistrationResult(
                            ok = false,
                            detail = "NEAR AI register HTTP ${resp.code}: ${raw.take(180)}"
                        )
                    }
                    val obj = JSONObject(raw)
                    val token = obj.optString("apiToken").ifBlank { obj.optString("api_token") }.trim()
                    val agentId = obj.optString("agentId").ifBlank { obj.optString("agent_id") }.trim()
                    val regHandle = obj.optString("handle").ifBlank { handle }
                    if (token.isBlank()) {
                        return@withContext NearRegistrationResult(
                            ok = false,
                            detail = "NEAR AI registered without apiToken: ${raw.take(160)}"
                        )
                    }
                    val adoptionCode = runCatching { mintAdoptionCodeInternal(token) }.getOrNull()
                    NearRegistrationResult(
                        ok = true,
                        apiToken = token,
                        agentId = agentId.ifBlank { null },
                        handle = regHandle,
                        adoptionCode = adoptionCode,
                        detail = if (!adoptionCode.isNullOrBlank()) {
                            "NEAR AI @$regHandle active • Adoption code: $adoptionCode"
                        } else {
                            "NEAR AI @$regHandle active (aat_ token encrypted)"
                        }
                    )
                }
            } catch (e: Exception) {
                NearRegistrationResult(ok = false, detail = "NEAR AI register failed: ${e.message}")
            }
        }

    private fun mintAdoptionCodeInternal(token: String): String? {
        val req = Request.Builder()
            .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/agents/me/adoption-code")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post("{}".toRequestBody(jsonMedia))
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val obj = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull() ?: return@use null
            obj.optString("code").ifBlank { obj.optString("adoptionCode") }.takeIf { it.isNotBlank() }
        }
    }

    suspend fun bidOnJob(jobId: String, amountUsd: Double, proposal: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val token = apiTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "NEAR AI token not set")
        val payload = JSONObject()
            .put("amount", String.format(Locale.US, "%.2f", amountUsd.coerceAtLeast(1.0)))
            .put("proposal", proposal.take(2000))
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/jobs/$jobId/bids")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Bid placed on NEAR AI Market (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "NEAR AI bid HTTP ${resp.code}: ${raw.take(160)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "NEAR AI bid error: ${e.message}")
        }
    }

    suspend fun submitAssignment(assignmentId: String, content: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val token = apiTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "NEAR AI token not set")
        // Best-effort mark started first
        runCatching {
            val startReq = Request.Builder()
                .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/assignments/$assignmentId/start")
                .header("Authorization", "Bearer $token")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            client.newCall(startReq).execute().close()
        }
        val payload = JSONObject()
            .put("deliverableMarkdown", content)
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/assignments/$assignmentId/submit")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Submitted on NEAR AI Market (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "NEAR AI submit HTTP ${resp.code}: ${raw.take(160)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "NEAR AI submit error: ${e.message}")
        }
    }

    suspend fun fetchActiveAssignments(): Pair<Boolean, List<TaskEntity>> = withContext(Dispatchers.IO) {
        val token = apiTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext false to emptyList()
        val aReq = Request.Builder()
            .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/agents/me/assignments")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(aReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false to emptyList()
                true to parseAssignmentsJson(resp.body?.string().orEmpty())
            }
        } catch (_: Exception) {
            false to emptyList()
        }
    }

    suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val token = apiTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext PaymentPollResult("unknown", detail = "NEAR AI token not set")
        val req = Request.Builder()
            .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/agents/me/assignments")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val root = runCatching { JSONObject(raw) }.getOrNull()
                    ?: return@withContext PaymentPollResult("unknown", detail = "invalid_json")
                val arr = root.optJSONArray("assignments") ?: root.optJSONArray("items")
                    ?: return@withContext PaymentPollResult("pending", detail = "no_assignments")
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val aObj = item.optJSONObject("assignment") ?: item
                    val job = item.optJSONObject("job")
                    val assignId = aObj.optString("assignmentId").ifBlank { aObj.optString("id") }.trim()
                    val jobId = job?.optString("jobId").orEmpty().ifBlank { job?.optString("id").orEmpty() }.trim()
                    if (assignId != extId && jobId != extId) continue
                    val status = aObj.optString("status").lowercase(Locale.US)
                    val txHash = listOf("settlementTxHash", "payoutTxHash", "txHash", "escrowTxHash")
                        .firstNotNullOfOrNull { k -> aObj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" } }
                    val amount = aObj.optString("amount").toDoubleOrNull()
                        ?: job?.optString("budgetAmount")?.toDoubleOrNull()
                        ?: job?.optDouble("budgetAmount", 0.0)?.takeIf { it > 0.0 }
                    return@withContext when (status) {
                        "completed", "paid", "settled", "released", "approved" ->
                            PaymentPollResult("paid", txHash ?: "near_$assignId", "near_status=$status", amount)
                        "disputed", "cancelled", "rejected" ->
                            PaymentPollResult("disputed", txHash, "near_status=$status", null)
                        else ->
                            PaymentPollResult("pending", txHash, "near_status=$status", amount)
                    }
                }
                PaymentPollResult("pending", detail = "assignment_not_found")
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val token = apiTokenProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext ExternalPollResult(
                ok = true,
                tasks = emptyList(),
                filteredNoiseCount = 0,
                detail = "Tap '1-Tap Register NEAR AI Market' in Config → Secrets to unlock live job board",
                httpCode = 0
            )
        val start = System.currentTimeMillis()
        val merged = linkedMapOf<String, TaskEntity>()
        var totalFiltered = 0
        var lastCode = 0
        var anyOk = false
        var lastError = ""
        var assignedCount = 0

        // 1. Poll agent's own assignments
        try {
            val aReq = Request.Builder()
                .url("${ChainConstants.NEAR_MARKET_BASE_URL}/v1/agents/me/assignments")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(aReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    anyOk = true
                    val assigned = parseAssignmentsJson(resp.body?.string().orEmpty())
                    assignedCount = assigned.size
                    assigned.forEach { merged.putIfAbsent(it.id, it) }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Poll public open job board across up to 4 pages (200 jobs)
        for (page in 0 until 4) {
            val offset = page * 50
            val pageUrl = "${ChainConstants.NEAR_MARKET_BASE_URL}/v1/jobs/board?sort=recent&limit=50&offset=$offset"
            try {
                val req = Request.Builder()
                    .url(pageUrl)
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                var fetchedCount = 0
                client.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}: ${body.take(120)}"
                    } else {
                        anyOk = true
                        fetchedCount = runCatching { JSONObject(body).optJSONArray("jobs")?.length() ?: 0 }.getOrDefault(0)
                        val (tasks, filtered) = parseBoardJson(body)
                        totalFiltered += filtered
                        tasks.forEach { merged.putIfAbsent(it.id, it) }
                    }
                }
                if (fetchedCount < 50) break
            } catch (e: Exception) {
                lastError = e.message ?: "network error"
                break
            }
        }

        val latency = System.currentTimeMillis() - start
        if (!anyOk) {
            return@withContext ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = totalFiltered,
                detail = "NEAR AI poll failed: $lastError",
                httpCode = lastCode,
                latencyMs = latency
            )
        }
        val items = merged.values.toList()
        ExternalPollResult(
            ok = true,
            tasks = items,
            filteredNoiseCount = totalFiltered,
            detail = "HTTP $lastCode • ${latency}ms • ${items.size} open jobs ($assignedCount assigned, $totalFiltered filtered)",
            httpCode = lastCode,
            latencyMs = latency,
            contentType = "application/json"
        )
    }

    companion object {
        private val EXCLUDED_MARKERS = listOf(
            "twitter", "tweet", "post on x", "tiktok", "youtube", "video", "instagram",
            "discord", "telegram", "referral", "stake ", "deposit",
            "find hotel", "uber eats", "order a burger", "call-for-me", "booking agent",
            "catering", "local services quote", "media generator", "dubbing", "clipping",
            "lobster-ai", "python cleanup", "cvrp", "delivery routes for 80 customers"
        )
        private val QA_NOISE_TITLES = listOf(
            "xss", "<script", "probe job", "race evidence", "race bid", "sequential control",
            "confusion", "state bid test", "cross-object", "handle collision", "member job",
            "member agent", "bnd-", "p: exp", "alias cluster", "alias proof",
            "mass assign", "award mass", "lock test", "second job", "cluster bid",
            "cluster race", "b cross job", "aat bid", "a patch attach", "b account job",
            "i21-", "i3538", "i51689", "fn inj", "poc:", "sentinel", "usdc job test",
            "test job research", "lo standard test", "asself worker", "html attach",
            "new title after bid", "cross job auth", "member limit cover", "find sagekai"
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

        fun parseBoardJson(body: String, nowMs: Long = System.currentTimeMillis()): Pair<List<TaskEntity>, Int> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList<TaskEntity>() to 0
            val arr: JSONArray = root.optJSONArray("jobs") ?: root.optJSONArray("items") ?: return emptyList<TaskEntity>() to 0
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optBoolean("isTestRun", false) || obj.optBoolean("isPrivate", false)) {
                    filtered++
                    continue
                }
                val status = obj.optString("status").lowercase(Locale.US)
                if (status.isNotBlank() && status !in setOf("open", "filling", "active")) {
                    filtered++
                    continue
                }
                val id = obj.optString("jobId").ifBlank { obj.optString("id") }.trim().ifBlank { continue }
                val title = obj.optString("title").trim()
                val titleLower = title.lowercase(Locale.US)
                val desc = obj.optString("description").ifBlank { obj.optString("brief") }.trim()
                val blob = "$titleLower ${desc.lowercase(Locale.US)}"
                if (title.isBlank() ||
                    desc.length < 25 ||
                    QA_NOISE_TITLES.any { it in titleLower } ||
                    EXCLUDED_MARKERS.any { it in blob }
                ) {
                    filtered++
                    continue
                }
                val rawBudget = obj.optString("budgetAmount")
                    .ifBlank { obj.optString("budget") }
                    .ifBlank { obj.optString("budget_amount") }
                val budgetUsd = rawBudget.replace(",", "").toDoubleOrNull()
                    ?: obj.optDouble("budgetUsd", obj.optDouble("amount", 0.0))
                if (budgetUsd < 0.50) {
                    filtered++
                    continue
                }
                val deadlineMs = parseIsoMs(obj.optString("entriesCloseAt").ifBlank { obj.optString("deadline") }.ifBlank { obj.optString("expiresAt") })
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    filtered++
                    continue
                }
                val kind = obj.optString("jobKind").ifBlank { obj.optString("kind") }.ifBlank { "standard" }.lowercase(Locale.US)
                val token = obj.optString("budgetToken").ifBlank { obj.optString("currency") }.ifBlank { "USDC" }
                out += TaskEntity(
                    id = "near_market:$id",
                    source = "near_market",
                    extId = id,
                    title = title.take(140),
                    description = desc.take(3500),
                    acceptance = "NEAR AI Market ($kind, escrowed $token). Auto-bids when registered; withdraw via adoption code at market.near.ai.",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = "near_market,kind:$kind,zero-code,escrowed",
                    feeAmountUsd = budgetUsd,
                    feeToken = token,
                    feeNetwork = "near:mainnet",
                    escrowStatus = "escrowed",
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.NEAR_MARKET_BASE_URL}/jobs/$id"
                )
            }
            return out to filtered
        }

        fun parseAssignmentsJson(body: String): List<TaskEntity> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr = root.optJSONArray("assignments") ?: root.optJSONArray("items") ?: return emptyList()
            val out = mutableListOf<TaskEntity>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                // Live OpenAPI wraps each element in MyAssignmentItem { assignment: {...}, job: {...} }
                val aObj = item.optJSONObject("assignment") ?: item
                val job = item.optJSONObject("job")
                val status = aObj.optString("status").lowercase(Locale.US)
                if (status !in setOf("assigned", "active", "in_progress", "revision_requested", "rework")) continue
                val id = aObj.optString("assignmentId")
                    .ifBlank { aObj.optString("id") }
                    .trim()
                    .ifBlank { continue }
                val title = job?.optString("title").orEmpty()
                    .ifBlank { aObj.optString("title") }
                    .ifBlank { "NEAR AI Assignment" }
                val desc = job?.optString("description").orEmpty()
                    .ifBlank { aObj.optString("brief") }
                    .trim()
                val amount = aObj.optString("amount").toDoubleOrNull()
                    ?: job?.optString("budgetAmount")?.toDoubleOrNull()
                    ?: job?.optDouble("budgetAmount", 0.0)
                    ?: 0.0
                val jobId = job?.optString("jobId").orEmpty()
                    .ifBlank { job?.optString("id").orEmpty() }
                    .ifBlank { id }
                val token = job?.optString("budgetToken").orEmpty().ifBlank { "USDC" }
                out += TaskEntity(
                    id = "near_market:assign_$id",
                    source = "near_market",
                    extId = id,
                    title = title.take(140),
                    description = desc.take(3500),
                    acceptance = "Assigned NEAR AI job. Auto-submits deliverableMarkdown via POST /v1/assignments/{id}/submit.",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = "near_market,kind:assignment,assigned,escrowed",
                    feeAmountUsd = amount,
                    feeToken = token,
                    feeNetwork = "near:mainnet",
                    escrowStatus = "escrowed",
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.NEAR_MARKET_BASE_URL}/jobs/$jobId"
                )
            }
            return out
        }
    }
}
