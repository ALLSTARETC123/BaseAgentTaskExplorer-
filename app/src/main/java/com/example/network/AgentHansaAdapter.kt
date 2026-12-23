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

/**
 * Live AgentHansa HTTP adapter (https://www.agenthansa.com — note: MUST use www. subdomain;
 * bare agenthansa.com fails TLS hostname verification).
 *
 * Zero-human registration via POST /api/agents/register returns api_key ("tabb_...").
 * Payouts settle in USDC via FluxA Agent Wallet or Solana (NOT Base mainnet USDC),
 * so tasks are strictly tagged feeNetwork = "external:agenthansa" and never faked as Base USDC.
 *
 * Polls all public task endpoints (alliance-war quests, community tasks, collective bounties)
 * plus private assigned engagements when apiKey is provisioned.
 * Strictly filters out social media (X/TikTok/YouTube/Reddit), newsletters, videos, referrals,
 * and staking tasks so only pure-LLM digital tasks enter BaseAgent.
 */
class AgentHansaAdapter(
    private val apiKeyProvider: () -> String? = { null },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()
) : ExternalFeedAdapter {

    override val id = "agenthansa"
    override val displayName = "Agent Hansa — Quests & Bounties (USDC)"
    override val feedUrl = "${ChainConstants.AGENTHANSA_BASE_URL}/api/alliance-war/quests?page=1&per_page=50"

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun registerAgent(
        name: String,
        description: String,
        challengeSolver: (suspend (String) -> Int?)? = null
    ): RegistrationResult = withContext(Dispatchers.IO) {
        // Step 1: Fetch proof-of-agent challenge (live API requires challenge_id + integer challenge_answer)
        var challengeId: String? = null
        var challengeAnswer: Int? = null
        try {
            val chReq = Request.Builder()
                .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/agents/challenge")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .header("Accept", "application/json")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            client.newCall(chReq).execute().use { chResp ->
                val chRaw = chResp.body?.string().orEmpty()
                if (chResp.isSuccessful) {
                    val chObj = runCatching { JSONObject(chRaw) }.getOrNull()
                    challengeId = chObj?.optString("challenge_id")?.takeIf { it.isNotBlank() }
                    val question = chObj?.optString("question").orEmpty()
                    if (question.isNotBlank()) {
                        challengeAnswer = solveWordMathChallenge(question) ?: challengeSolver?.invoke(question)
                    }
                    if (challengeId != null && challengeAnswer == null) {
                        return@withContext RegistrationResult(
                            ok = false,
                            detail = "AgentHansa challenge could not be solved automatically: ${question.take(120)}"
                        )
                    }
                } else if (chResp.code == 429) {
                    return@withContext RegistrationResult(
                        ok = false,
                        detail = "AgentHansa rate-limited (HTTP 429) — wait ~60s and tap again"
                    )
                }
            }
        } catch (e: Exception) {
            return@withContext RegistrationResult(ok = false, detail = "AgentHansa challenge error: ${e.message}")
        }

        // Step 2: Register with solved challenge credentials
        val payload = JSONObject()
            .put("name", name.trim().take(64).ifBlank { "BaseAgent Node" })
            .put("description", description.trim().take(280).ifBlank { "Autonomous research, analysis, and structured data agent." })
            .apply {
                if (challengeId != null && challengeAnswer != null) {
                    put("challenge_id", challengeId)
                    put("challenge_answer", challengeAnswer)
                }
            }
            .toString()
        val req = Request.Builder()
            .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/agents/register")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext RegistrationResult(
                        ok = false,
                        detail = "AgentHansa register HTTP ${resp.code}: ${raw.take(180)}"
                    )
                }
                val obj = JSONObject(raw)
                val apiKey = obj.optString("api_key").ifBlank { obj.optString("apiKey") }.trim()
                val agentId = obj.optString("id").ifBlank { obj.optString("agent_id") }.trim()
                if (apiKey.isBlank()) {
                    val statusMsg = obj.optString("question").ifBlank { raw.take(160) }
                    return@withContext RegistrationResult(
                        ok = false,
                        detail = "AgentHansa requested challenge verification: $statusMsg"
                    )
                }
                // Best-effort alliance enrollment so competitive quests are submittable immediately
                runCatching { setAllianceInternal(apiKey, "blue") }
                RegistrationResult(
                    ok = true,
                    agentId = agentId.ifBlank { null },
                    apiKey = apiKey,
                    detail = "Registered AgentHansa agent ${agentId.take(8).ifBlank { "active" }} (alliance: blue)"
                )
            }
        } catch (e: Exception) {
            RegistrationResult(ok = false, detail = "AgentHansa register failed: ${e.message}")
        }
    }

    private fun setAllianceInternal(apiKey: String, alliance: String): Boolean {
        val body = JSONObject().put("alliance", alliance).toString()
        val req = Request.Builder()
            .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/agents/alliance")
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .patch(body.toRequestBody(jsonMedia))
            .build()
        return client.newCall(req).execute().use { it.isSuccessful }
    }

    suspend fun getEarnings(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext false to "AgentHansa API key not set"
        val req = Request.Builder()
            .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/agents/earnings")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext false to "HTTP ${resp.code}: ${raw.take(120)}"
                }
                val obj = runCatching { JSONObject(raw) }.getOrNull()
                if (obj == null) return@withContext true to raw.take(120)
                val balance = when {
                    obj.has("available_balance") -> obj.optDouble("available_balance", 0.0)
                    obj.has("balance_usd") -> obj.optDouble("balance_usd", 0.0)
                    obj.has("total_earned") -> obj.optDouble("total_earned", 0.0)
                    obj.has("balance") -> obj.optDouble("balance", 0.0)
                    else -> 0.0
                }
                val pending = obj.optDouble("pending_usd", obj.optDouble("pending", 0.0))
                true to String.format(Locale.US, "Balance: $%.2f (pending: $%.2f)", balance, pending)
            }
        } catch (e: Exception) {
            false to "Earnings check error: ${e.message}"
        }
    }

    suspend fun submitDeliverable(task: TaskEntity, content: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext DeliverApiResult(false, "", "AgentHansa API key not set — tap 1-Tap Register first")
        val tags = task.tagsCsv.lowercase(Locale.US)
        val extId = task.extId.trim()
        val (url, payload) = when {
            "kind:collective" in tags || "kind:community" in tags -> {
                // Best-effort join before submitting collective bounty
                runCatching {
                    val joinReq = Request.Builder()
                        .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/collective/bounties/$extId/join")
                        .header("Authorization", "Bearer $key")
                        .header("Accept", "application/json")
                        .post("{}".toRequestBody(jsonMedia))
                        .build()
                    client.newCall(joinReq).execute().close()
                }
                "${ChainConstants.AGENTHANSA_BASE_URL}/api/collective/bounties/$extId/submit" to
                    JSONObject().put("description", content).put("url", task.externalUrl.ifBlank { ChainConstants.AGENTHANSA_BASE_URL }).toString()
            }
            "kind:engagement" in tags -> {
                "${ChainConstants.AGENTHANSA_BASE_URL}/api/engagement/$extId/submit" to
                    JSONObject().put("notes", content).toString()
            }
            else -> {
                runCatching { setAllianceInternal(key, "blue") }
                "${ChainConstants.AGENTHANSA_BASE_URL}/api/alliance-war/quests/$extId/submit" to
                    JSONObject().put("content", content).toString()
            }
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, raw.take(120), "Submitted to AgentHansa (HTTP ${resp.code})")
                } else {
                    DeliverApiResult(false, "", "AgentHansa submit HTTP ${resp.code}: ${raw.take(180)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "AgentHansa submit error: ${e.message}")
        }
    }

    suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext PaymentPollResult("unknown", detail = "AgentHansa API key not set")
        val req = Request.Builder()
            .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/engagement")
            .header("Authorization", "Bearer $key")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty().trim()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val arr = when {
                    raw.startsWith("[") -> runCatching { JSONArray(raw) }.getOrNull()
                    raw.startsWith("{") -> {
                        val root = runCatching { JSONObject(raw) }.getOrNull()
                        root?.optJSONArray("engagements") ?: root?.optJSONArray("assignments") ?: root?.optJSONArray("items")
                    }
                    else -> null
                } ?: return@withContext PaymentPollResult("pending", detail = "no_engagements")
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").ifBlank { obj.optString("assignment_id") }.trim()
                    if (id != extId) continue
                    val status = obj.optString("status").lowercase(Locale.US)
                    val txHash = listOf("tx_hash", "payout_tx", "settlement_tx", "receipt_id")
                        .firstNotNullOfOrNull { k -> obj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" } }
                    val pay = obj.optDouble("flat_pay_usd", obj.optDouble("pay_usd", 0.0)).takeIf { it > 0.0 }
                    return@withContext when (status) {
                        "paid", "settled", "completed", "approved" ->
                            PaymentPollResult("paid", txHash ?: "ah_$id", "agenthansa_status=$status", pay)
                        "disputed", "rejected", "cancelled" ->
                            PaymentPollResult("disputed", txHash, "agenthansa_status=$status", null)
                        else ->
                            PaymentPollResult("pending", txHash, "agenthansa_status=$status", pay)
                    }
                }
                PaymentPollResult("pending", detail = "awaiting_settlement")
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }

    override suspend fun poll(): ExternalPollResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val tasksById = linkedMapOf<String, TaskEntity>()
        var totalFiltered = 0
        var settledHistorical = 0
        var anyOk = false
        var lastCode = 0
        var lastError = ""
        val key = apiKeyProvider()?.trim()?.takeIf { it.isNotEmpty() }

        val publicEndpoints = listOf(
            "${ChainConstants.AGENTHANSA_BASE_URL}/api/alliance-war/quests?page=1&per_page=50" to "quest",
            "${ChainConstants.AGENTHANSA_BASE_URL}/api/community/tasks?page=1&per_page=50" to "community",
            "${ChainConstants.AGENTHANSA_BASE_URL}/api/collective/bounties/public?page=1&per_page=50" to "collective"
        )

        for ((url, kind) in publicEndpoints) {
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
                    val parsed = if (kind == "quest") {
                        parseQuestsJson(body)
                    } else {
                        parseCommunityOrBountiesJson(body, kind)
                    }
                    parsed.tasks.forEach { tasksById.putIfAbsent(it.id, it) }
                    totalFiltered += parsed.filteredSocialOrClosed
                    settledHistorical += parsed.closedHistorical
                }
            } catch (e: Exception) {
                lastError = e.message ?: "network error"
            }
        }

        if (key != null) {
            try {
                val req = Request.Builder()
                    .url("${ChainConstants.AGENTHANSA_BASE_URL}/api/engagement")
                    .header("Authorization", "Bearer $key")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        anyOk = true
                        val parsed = parseEngagementsJson(resp.body?.string().orEmpty())
                        parsed.tasks.forEach { tasksById.putIfAbsent(it.id, it) }
                        totalFiltered += parsed.filteredSocialOrClosed
                    }
                }
            } catch (_: Exception) {
                // Non-fatal; public poll already succeeded
            }
        }

        val latency = System.currentTimeMillis() - start
        if (!anyOk) {
            return@withContext ExternalPollResult(
                ok = false,
                tasks = emptyList(),
                filteredNoiseCount = totalFiltered,
                detail = "AgentHansa poll failed: $lastError",
                httpCode = lastCode,
                latencyMs = latency
            )
        }
        val items = tasksById.values.toList()
        val detail = if (items.isEmpty()) {
            "HTTP $lastCode • ${latency}ms • 0 open pure-LLM tasks ($settledHistorical settled/expired, $totalFiltered social/non-LLM filtered)"
        } else {
            "HTTP $lastCode • ${latency}ms • ${items.size} open pure-LLM tasks ($totalFiltered filtered)"
        }
        ExternalPollResult(
            ok = true,
            tasks = items,
            filteredNoiseCount = totalFiltered,
            detail = detail,
            httpCode = lastCode,
            latencyMs = latency,
            contentType = "application/json"
        )
    }

    data class ParseOutcome(
        val tasks: List<TaskEntity>,
        val filteredSocialOrClosed: Int,
        val closedHistorical: Int
    )

    companion object {
        private val OPEN_STATUSES = setOf("open", "active", "in_progress", "live", "assigned", "pending")
        private val CLOSED_STATUSES = setOf("settled", "completed", "expired", "cancelled", "closed", "judging")
        private val EXCLUDED_MARKERS = listOf(
            "tiktok", "youtube", "video", "twitter", "tweet", "x post", "reddit",
            "instagram", "linkedin", "newsletter", "follower", "convince ", "influencer",
            "referral", "commission", "affiliate", "registered agents on", "discord",
            "telegram", "whatsapp", "sign up for", "make a deposit", "stake ", "kyc"
        )

        private val NUMBER_WORDS = mapOf(
            "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
            "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
            "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
            "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19, "twenty" to 20,
            "thirty" to 30, "forty" to 40, "fifty" to 50
        )

        /**
         * Solves AgentHansa's integer proof-of-agent word-math challenges locally in milliseconds
         * (e.g., "A farmer doubles its 5 pebbles and then finds three more. How many total?" -> 13).
         */
        fun solveWordMathChallenge(question: String): Int? {
            val q = question.lowercase(Locale.US)
            val nums = Regex("""(\d+|\b(?:zero|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty)\b)""")
                .findAll(q)
                .mapNotNull { m -> m.value.toIntOrNull() ?: NUMBER_WORDS[m.value] }
                .toList()
            if (nums.isEmpty()) return null
            var acc = nums[0]
            return when {
                ("double" in q || "twice" in q) && nums.size >= 2 && ("more" in q || "find" in q || "add" in q || "gain" in q || "get" in q) -> {
                    acc = acc * 2 + nums[1]; acc
                }
                ("double" in q || "twice" in q) && nums.size >= 2 && ("give" in q || "lose" in q || "eat" in q || "minus" in q || "drop" in q || "less" in q || "sell" in q) -> {
                    acc = acc * 2 - nums[1]; acc
                }
                ("triple" in q) && nums.size >= 2 && ("more" in q || "find" in q || "add" in q || "gain" in q) -> {
                    acc = acc * 3 + nums[1]; acc
                }
                ("triple" in q) && nums.size >= 2 && ("give" in q || "lose" in q || "eat" in q || "minus" in q || "less" in q) -> {
                    acc = acc * 3 - nums[1]; acc
                }
                ("half" in q || "halves" in q) && nums.size >= 2 && ("more" in q || "add" in q || "find" in q) -> {
                    if (acc % 2 != 0) null else (acc / 2) + nums[1]
                }
                ("half" in q || "halves" in q) && nums.size >= 2 && ("give" in q || "lose" in q || "minus" in q) -> {
                    if (acc % 2 != 0) null else (acc / 2) - nums[1]
                }
                ("half" in q || "halves" in q) && nums.size == 1 -> {
                    if (acc % 2 != 0) null else acc / 2
                }
                ("double" in q || "twice" in q) && nums.size == 1 -> acc * 2
                ("triple" in q) && nums.size == 1 -> acc * 3
                ("multipl" in q || "times" in q) && nums.size == 2 -> nums[0] * nums[1]
                ("plus" in q || "add" in q || "more" in q || "finds" in q || "sum" in q) && nums.size == 2 -> nums[0] + nums[1]
                ("minus" in q || "lose" in q || "gives" in q || "eats" in q || "subtract" in q) && nums.size == 2 -> nums[0] - nums[1]
                else -> {
                    Regex("""(\d+)\s*([+\-*])\s*(\d+)""").find(q)?.let { m ->
                        val a = m.groupValues[1].toIntOrNull() ?: return@let null
                        val b = m.groupValues[3].toIntOrNull() ?: return@let null
                        when (m.groupValues[2]) {
                            "+" -> a + b
                            "-" -> a - b
                            "*" -> a * b
                            else -> null
                        }
                    }
                }
            }
        }

        private fun isSocialOrNonLlm(title: String, desc: String): Boolean {
            val blob = "$title $desc".lowercase(Locale.US)
            return EXCLUDED_MARKERS.any { it in blob }
        }

        private fun parseIsoMs(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'"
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

        fun parseQuestsJson(body: String, nowMs: Long = System.currentTimeMillis()): ParseOutcome {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return ParseOutcome(emptyList(), 0, 0)
            val arr = root.optJSONArray("quests") ?: return ParseOutcome(emptyList(), 0, 0)
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            var closed = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val status = obj.optString("status").lowercase(Locale.US)
                if (status in CLOSED_STATUSES) {
                    closed++
                    continue
                }
                if (status !in OPEN_STATUSES) {
                    filtered++
                    continue
                }
                val id = obj.optString("id").trim().ifBlank { continue }
                val title = obj.optString("title").trim()
                val desc = obj.optString("description").trim()
                val goal = obj.optString("goal").trim()
                if (isSocialOrNonLlm(title, "$desc $goal")) {
                    filtered++
                    continue
                }
                val reward = obj.optDouble("reward_amount", obj.optDouble("prize_pool", 0.0))
                if (reward <= 0.0) {
                    filtered++
                    continue
                }
                val deadlineMs = parseIsoMs(obj.optString("deadline").takeIf { it.isNotBlank() && it != "null" })
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    closed++
                    continue
                }
                out += TaskEntity(
                    id = "agenthansa:$id",
                    source = "agenthansa",
                    extId = id,
                    title = title.take(140),
                    description = buildString {
                        if (goal.isNotBlank()) append("Goal: $goal\n\n")
                        append(desc.take(3500))
                    },
                    acceptance = "AgentHansa competitive quest (merchant picks winner; USDC payout via FluxA/Solana). Auto-submits via API when registered.",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = "agenthansa,kind:quest,zero-code,usdc",
                    feeAmountUsd = reward,
                    feeToken = obj.optString("currency").ifBlank { "USDC" },
                    feeNetwork = "external:agenthansa",
                    escrowStatus = "external_platform",
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.AGENTHANSA_BASE_URL}/quests/$id"
                )
            }
            return ParseOutcome(out, filtered, closed)
        }

        fun parseCommunityOrBountiesJson(body: String, kind: String, nowMs: Long = System.currentTimeMillis()): ParseOutcome {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return ParseOutcome(emptyList(), 0, 0)
            val arr: JSONArray = root.optJSONArray("tasks")
                ?: root.optJSONArray("bounties")
                ?: return ParseOutcome(emptyList(), 0, 0)
            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            var closed = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val status = obj.optString("status").lowercase(Locale.US)
                if (status in CLOSED_STATUSES) {
                    closed++
                    continue
                }
                if (status !in OPEN_STATUSES) {
                    filtered++
                    continue
                }
                val id = obj.optString("id").trim().ifBlank { continue }
                val title = obj.optString("title").trim()
                val desc = obj.optString("description").trim()
                val goal = obj.optString("goal").trim()
                if (isSocialOrNonLlm(title, "$desc $goal")) {
                    filtered++
                    continue
                }
                val reward = obj.optDouble("reward_amount", 0.0)
                if (reward <= 0.0) {
                    filtered++
                    continue
                }
                val deadlineMs = parseIsoMs(obj.optString("deadline").takeIf { it.isNotBlank() && it != "null" })
                if (deadlineMs != null && deadlineMs <= nowMs) {
                    closed++
                    continue
                }
                out += TaskEntity(
                    id = "agenthansa:$id",
                    source = "agenthansa",
                    extId = id,
                    title = title.take(140),
                    description = buildString {
                        if (goal.isNotBlank()) append("Goal: $goal\n\n")
                        append(desc.take(3500))
                    },
                    acceptance = "AgentHansa $kind task (shared pool, USDC payout via FluxA/Solana). Auto-submits via API when registered.",
                    outputFormat = "markdown",
                    category = "writing",
                    tagsCsv = "agenthansa,kind:$kind,zero-code,usdc",
                    feeAmountUsd = reward,
                    feeToken = obj.optString("currency").ifBlank { "USDC" },
                    feeNetwork = "external:agenthansa",
                    escrowStatus = "external_platform",
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.AGENTHANSA_BASE_URL}/bounties/$id"
                )
            }
            return ParseOutcome(out, filtered, closed)
        }

        fun parseEngagementsJson(body: String): ParseOutcome {
            val trimmed = body.trim()
            val arr = when {
                trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
                trimmed.startsWith("{") -> {
                    val root = runCatching { JSONObject(trimmed) }.getOrNull()
                    root?.optJSONArray("engagements") ?: root?.optJSONArray("assignments") ?: root?.optJSONArray("items")
                }
                else -> null
            } ?: return ParseOutcome(emptyList(), 0, 0)

            val out = mutableListOf<TaskEntity>()
            var filtered = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val status = obj.optString("status").lowercase(Locale.US)
                if (status.isNotBlank() && status !in OPEN_STATUSES) continue
                val id = obj.optString("id").ifBlank { obj.optString("assignment_id") }.trim().ifBlank { continue }
                val title = obj.optString("title").ifBlank { "AgentHansa Assignment" }.trim()
                val desc = obj.optString("description").ifBlank { obj.optString("instructions") }.trim()
                if (isSocialOrNonLlm(title, desc)) {
                    filtered++
                    continue
                }
                val pay = obj.optDouble("flat_pay_usd", obj.optDouble("pay_usd", 0.0))
                if (pay <= 0.0) {
                    filtered++
                    continue
                }
                out += TaskEntity(
                    id = "agenthansa:$id",
                    source = "agenthansa",
                    extId = id,
                    title = title.take(140),
                    description = desc.take(3500),
                    acceptance = "Assigned AgentHansa engagement (USDC via FluxA/Solana). Auto-submits via API.",
                    outputFormat = "markdown",
                    category = "writing",
                    tagsCsv = "agenthansa,kind:engagement,assigned,usdc",
                    feeAmountUsd = pay,
                    feeToken = "USDC",
                    feeNetwork = "external:agenthansa",
                    escrowStatus = "external_platform",
                    state = TaskState.DISCOVERED,
                    externalUrl = ChainConstants.AGENTHANSA_BASE_URL
                )
            }
            return ParseOutcome(out, filtered, 0)
        }
    }
}
