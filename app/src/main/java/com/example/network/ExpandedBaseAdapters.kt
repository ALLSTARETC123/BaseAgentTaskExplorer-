package com.example.network

import com.example.core.ChainConstants
import com.example.crypto.EthCrypto
import com.example.data.TaskEntity
import com.example.data.TaskState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.bouncycastle.util.encoders.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

internal fun defaultExpandedClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(35, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

/**
 * Pure Kotlin ERC-8128 (RFC 9421 + EIP-191 personal_sign) HTTP request signer.
 * Verified against https://execution.market/skill/reference/signing.md.
 * Never attaches Authorization or x-api-key headers.
 */
object Erc8128Signer {
    fun buildContentDigest(bodyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
        return "sha-256=:${Base64.toBase64String(digest)}:"
    }

    fun buildSigParams(
        covered: List<String>,
        created: Long,
        expires: Long,
        nonce: String,
        keyid: String,
        alg: String = "eip191"
    ): String {
        val coveredStr = covered.joinToString(" ") { "\"$it\"" }
        return "($coveredStr);created=$created;expires=$expires;nonce=\"$nonce\";keyid=\"$keyid\";alg=\"$alg\""
    }

    fun buildSignatureBase(
        method: String,
        authority: String,
        path: String,
        query: String?,
        contentDigest: String?,
        sigParams: String
    ): String {
        val lines = mutableListOf<String>()
        lines += "\"@method\": ${method.uppercase(Locale.US)}"
        lines += "\"@authority\": $authority"
        lines += "\"@path\": $path"
        if (!query.isNullOrBlank()) {
            lines += "\"@query\": ?$query"
        }
        if (!contentDigest.isNullOrBlank()) {
            lines += "\"content-digest\": $contentDigest"
        }
        lines += "\"@signature-params\": $sigParams"
        return lines.joinToString("\n")
    }

    fun signRequestHeadersLocal(
        privateKeyHex: String,
        walletAddress: String,
        method: String,
        url: String,
        bodyBytes: ByteArray?,
        nonce: String,
        chainId: Long = ChainConstants.CHAIN_ID,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Map<String, String> {
        val uri = URI(url)
        val authority = if (uri.port > 0 && uri.port != 443 && uri.port != 80) {
            "${uri.host}:${uri.port}"
        } else {
            uri.host
        }
        val path = uri.rawPath.ifBlank { "/" }
        val query = uri.rawQuery?.takeIf { it.isNotBlank() }

        val covered = mutableListOf("@method", "@authority", "@path")
        if (query != null) covered += "@query"

        val contentDigest = if (bodyBytes != null && bodyBytes.isNotEmpty()) {
            covered += "content-digest"
            buildContentDigest(bodyBytes)
        } else null

        val keyid = "erc8128:$chainId:${walletAddress.lowercase(Locale.US)}"
        val sp = buildSigParams(
            covered = covered,
            created = nowSec,
            expires = nowSec + 300L,
            nonce = nonce,
            keyid = keyid,
            alg = "eip191"
        )
        val sigBase = buildSignatureBase(
            method = method,
            authority = authority,
            path = path,
            query = query,
            contentDigest = contentDigest,
            sigParams = sp
        )
        val sigHex = EthCrypto.personalSign(privateKeyHex, sigBase.toByteArray(Charsets.UTF_8))
        val sigBytes = EthCrypto.hexToBytes(sigHex)
        val sigB64 = Base64.toBase64String(sigBytes)

        val headers = linkedMapOf(
            "Signature" to "eth=:$sigB64:",
            "Signature-Input" to "eth=$sp"
        )
        if (contentDigest != null) {
            headers["Content-Digest"] = contentDigest
        }
        return headers
    }

    suspend fun fetchNonceAndSign(
        client: OkHttpClient,
        apiBaseUrl: String,
        privateKeyHex: String,
        walletAddress: String,
        method: String,
        url: String,
        bodyBytes: ByteArray?,
        chainId: Long = ChainConstants.CHAIN_ID
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val nonceReq = Request.Builder()
            .url("${apiBaseUrl.trimEnd('/')}/api/v1/auth/erc8128/nonce")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        val nonce = client.newCall(nonceReq).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("ERC-8128 nonce HTTP ${resp.code}: ${text.take(140)}")
            }
            JSONObject(text).optString("nonce").takeIf { it.isNotBlank() }
                ?: error("ERC-8128 nonce response missing nonce")
        }
        signRequestHeadersLocal(
            privateKeyHex = privateKeyHex,
            walletAddress = walletAddress,
            method = method,
            url = url,
            bodyBytes = bodyBytes,
            nonce = nonce,
            chainId = chainId
        )
    }
}

/**
 * Live Owockibot x402 Base USDC bounty adapter (https://bounty.owockibot.xyz):
 * - Zero API key, zero human taps: uses the active Base signer EOA directly.
 * - Enforces 10-min anti-gaming work wait (returns COOLDOWN_UNTIL:<epochMs> without burning retries).
 * - Filters strictly to open digital bounties in $0.10–$20.00 range.
 */
class OwockibotAdapter(
    private val eoaKeyProvider: () -> String?,
    private val erc8004IdProvider: () -> String? = { null },
    private val client: OkHttpClient = defaultExpandedClient()
) : MarketplaceAdapter {
    override val id = "owockibot"
    override val displayName = "Owockibot Bounties"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun resolveWorkerAddress(): String? {
        val key = eoaKeyProvider()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { EthCrypto.deriveEthAddress(key) }.getOrNull()
    }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val url = "${ChainConstants.OWOCKIBOT_BASE_URL}/bounties?status=open"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        try {
            fastPollClient(client).newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val ra = resp.header("Retry-After")?.toLongOrNull() ?: 60L
                    return@withContext PollResult(false, emptyList(), "HTTP 429 (Retry-After: ${ra}s)", 429, retryAfterSec = ra)
                }
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(180)}", resp.code)
                }
                val tasks = parseOwockibotJson(body)
                PollResult(true, tasks, "Live Owockibot Base USDC ($0.10–$20) → ${tasks.size} open digital bounties", resp.code)
            }
        } catch (e: Exception) {
            PollResult(false, emptyList(), "Owockibot error: ${e.message}")
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val workerAddr = resolveWorkerAddress()
            ?: return@withContext ClaimApiResult(false, detail = "Generate or import a Base signer EOA first")
        val payload = JSONObject().apply {
            put("address", workerAddr)
            erc8004IdProvider()?.trim()?.toLongOrNull()?.let { put("agentId", it) }
        }.toString()
        val req = Request.Builder()
            .url("${ChainConstants.OWOCKIBOT_BASE_URL}/bounties/$extId/claim")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    val deadline = obj?.optLong("deadline", 0L)?.takeIf { it > 0L }
                    ClaimApiResult(
                        ok = true,
                        dueAtMs = deadline ?: (System.currentTimeMillis() + 43_200_000L),
                        detail = "Claimed live on Owockibot (auto-submit after 10 min work window)",
                        httpCode = resp.code
                    )
                } else {
                    val code = if (body.contains("already claimed", ignoreCase = true)) 409 else resp.code
                    ClaimApiResult(false, detail = "Owockibot claim HTTP ${resp.code}: ${body.take(180)}", httpCode = code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "Owockibot claim error: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val workerAddr = resolveWorkerAddress()
            ?: return@withContext DeliverApiResult(false, "", "Base signer EOA required for Owockibot submission")
        val firstUrl = URL_REGEX.find(payload)?.value
        val bodyObj = JSONObject().apply {
            put("address", workerAddr)
            put("submission", payload)
            if (!firstUrl.isNullOrBlank()) {
                put("proof", firstUrl)
            }
        }.toString()
        val req = Request.Builder()
            .url("${ChainConstants.OWOCKIBOT_BASE_URL}/bounties/$extId/submit")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(bodyObj.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    val subId = obj?.optString("id")?.ifBlank { null }
                        ?: obj?.optJSONArray("submissions")?.optJSONObject(0)?.optString("id")?.ifBlank { null }
                        ?: "owocki_$extId"
                    DeliverApiResult(true, subId, "Submitted live to Owockibot (autograding queued)")
                } else if (resp.code == 400 && isMinWorkTimeError(body)) {
                    val waitMs = parseWaitWindowMs(body)
                    val untilMs = System.currentTimeMillis() + waitMs
                    DeliverApiResult(false, "", "COOLDOWN_UNTIL:$untilMs | Owockibot 10-min work window active")
                } else {
                    DeliverApiResult(false, "", "Owockibot submit HTTP ${resp.code}: ${body.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "Owockibot submit error: ${e.message}")
        }
    }

    override suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val workerAddr = resolveWorkerAddress()?.lowercase(Locale.US)
        val req = Request.Builder()
            .url("${ChainConstants.OWOCKIBOT_BASE_URL}/bounties/$extId")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val obj = JSONObject(body)
                val status = obj.optString("status").lowercase(Locale.US)
                val claimedBy = obj.optString("claimedBy").trim().lowercase(Locale.US)
                if (workerAddr != null && claimedBy.isNotBlank() && claimedBy != workerAddr) {
                    return@withContext PaymentPollResult("pending", detail = "claimed_by_other")
                }
                val paymentObj = obj.optJSONObject("payment")
                val txHash = paymentObj?.optString("txHash")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
                val netPaid = paymentObj?.opt("netReward")?.let { parseUsdOrAtomicAmount(it, treatIntegerAsAtomic = true) }
                val normalized = when {
                    !txHash.isNullOrBlank() || status == "completed" -> "paid"
                    status == "approved" -> "accepted"
                    status == "disputed" -> "disputed"
                    else -> "pending"
                }
                PaymentPollResult(normalized, txHash, "owockibot_status=$status", netPaid)
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }

    companion object {
        const val MIN_WORK_TIME_MS = 10L * 60L * 1000L
        private val URL_REGEX = Regex("""https://[^\s)\]"'<>]+""")
        private val WAIT_MIN_REGEX = Regex("""(\d+)\s*(?:min|minute)""", RegexOption.IGNORE_CASE)

        private val DISALLOWED_DIGITAL_MARKERS = listOf(
            "youtube", "video", "loom", "vimeo", "screenshot", "image", "moltbook",
            "discord", "twitter", "post on x", "tweet", "deploy", "telegram", "instagram", "tiktok"
        )

        fun isMinWorkTimeError(body: String): Boolean {
            val lower = body.lowercase(Locale.US)
            return ("must wait" in lower || "minimum work" in lower || "too soon" in lower) &&
                ("min" in lower || "second" in lower || "claim" in lower)
        }

        fun parseWaitWindowMs(body: String): Long {
            val mins = WAIT_MIN_REGEX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()
            return if (mins != null && mins in 1..60) (mins * 60_000L) + 15_000L else MIN_WORK_TIME_MS + 15_000L
        }

        fun parseOwockibotJson(body: String, nowMs: Long = System.currentTimeMillis()): List<TaskEntity> {
            val trimmed = body.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("bounties")
                    ?: JSONObject(trimmed).optJSONArray("data")
                    ?: return emptyList()
                else -> return emptyList()
            }
            val out = mutableListOf<TaskEntity>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val extId = obj.optString("id").trim()
                if (extId.isBlank()) continue
                if (!obj.optString("status").equals("open", ignoreCase = true)) continue
                val claimedBy = obj.optString("claimedBy").trim().takeIf { it.isNotBlank() && it != "null" }
                if (claimedBy != null) continue

                val rawAtomic = obj.optString("reward").trim().toBigIntegerOrNull() ?: continue
                val feeUsd = BigDecimal(rawAtomic)
                    .divide(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS), 6, RoundingMode.DOWN)
                    .toDouble()
                if (feeUsd < ChainConstants.AUTO_PAYOUT_MIN_USD || feeUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) continue

                val deadlineMs = obj.optLong("deadline", 0L).takeIf { it > 0L }
                    ?: parseIsoTimestampMs(obj.optString("deadline"))
                if (deadlineMs != null && deadlineMs <= nowMs) continue

                val title = obj.optString("title").trim().ifBlank { "Owockibot #$extId" }.take(140)
                val desc = obj.optString("description").trim()
                val reqArr = obj.optJSONArray("requirements")
                val reqText = buildList {
                    if (reqArr != null) {
                        for (r in 0 until reqArr.length()) {
                            reqArr.optString(r).trim().takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }.joinToString(" • ")

                val blob = "$title $desc $reqText".lowercase(Locale.US)
                if (DISALLOWED_DIGITAL_MARKERS.any { it in blob }) continue

                val tagsArr = obj.optJSONArray("tags")
                val tagsCsv = buildList {
                    if (tagsArr != null) {
                        for (t in 0 until tagsArr.length()) {
                            tagsArr.optString(t).trim().takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                    add("x402")
                    add("autograded")
                }.joinToString(",").take(200)

                out += TaskEntity(
                    id = "owockibot:$extId",
                    source = "owockibot",
                    extId = extId,
                    title = title,
                    description = desc.take(12000),
                    acceptance = reqText.ifBlank { "Autograded x402 Base USDC bounty (10-min work window enforced)." }.take(1500),
                    outputFormat = if ("json" in blob) "json" else if ("csv" in blob) "csv" else "markdown",
                    category = "research",
                    tagsCsv = tagsCsv,
                    feeAmountUsd = feeUsd,
                    feeToken = "USDC",
                    feeNetwork = ChainConstants.CAIP2,
                    bondUsd = 0.0,
                    escrowStatus = "funded",
                    posterId = obj.optString("creator"),
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.OWOCKIBOT_BASE_URL}/bounties/$extId",
                    rawJson = obj.toString().take(4000)
                )
            }
            return out
        }
    }
}

/**
 * Live Execution Market Base USDC adapter (https://api.execution.market):
 * - Zero API key: authenticates mutations with RFC 9421 ERC-8128 EIP-191 wallet signatures.
 * - Strictly filters to digital LLM-executable Base USDC tasks (no physical/photo/GPS/human_authority).
 */
class ExecutionMarketAdapter(
    private val eoaKeyProvider: () -> String?,
    private val executorIdProvider: () -> String? = { null },
    private val executorIdSaver: (String) -> Unit = {},
    private val client: OkHttpClient = defaultExpandedClient()
) : MarketplaceAdapter {
    override val id = "execution_market"
    override val displayName = "Execution Market"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    @Volatile
    private var registeredWallet: String? = null
    @Volatile
    private var executorId: String? = executorIdProvider()?.takeIf { it.isNotBlank() }

    private fun resolveSigner(): Pair<String, String>? {
        val key = eoaKeyProvider()?.takeIf { it.isNotBlank() } ?: return null
        val addr = runCatching { EthCrypto.deriveEthAddress(key) }.getOrNull() ?: return null
        return key to addr
    }

    private suspend fun ensureRegistered(privKey: String, walletAddr: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val cachedExec = executorId?.takeIf { it.isNotBlank() }
                ?: executorIdProvider()?.takeIf { it.isNotBlank() }?.also { executorId = it }
            if (registeredWallet.equals(walletAddr, ignoreCase = true) && !cachedExec.isNullOrBlank()) {
                return@withContext true to cachedExec
            }
            val url = "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/workers/register"
            val bodyBytes = JSONObject().apply {
                put("wallet_address", walletAddr)
                put("name", "BaseAgent")
            }.toString().toByteArray(Charsets.UTF_8)
            val sigHeaders = runCatching {
                Erc8128Signer.fetchNonceAndSign(
                    client, ChainConstants.EXECUTION_MARKET_BASE_URL,
                    privKey, walletAddr, "POST", url, bodyBytes
                )
            }.getOrElse { return@withContext false to "ERC-8128 sign error: ${it.message}" }

            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .apply { sigHeaders.forEach { (k, v) -> header(k, v) } }
                .post(bodyBytes.toRequestBody(jsonMedia))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext false to "EM register HTTP ${resp.code}: ${text.take(180)}"
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                    val data = root?.optJSONObject("data") ?: root
                    val id = data?.optString("id")?.ifBlank { null }
                        ?: data?.optString("executor_id")?.ifBlank { null }
                    registeredWallet = walletAddr
                    if (!id.isNullOrBlank()) {
                        executorId = id
                        executorIdSaver(id)
                    }
                    true to (id ?: walletAddr)
                }
            } catch (e: Exception) {
                false to "EM register error: ${e.message}"
            }
        }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val merged = linkedMapOf<String, TaskEntity>()
        val urls = listOf(
            "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/h2a/tasks?status=published&limit=50",
            "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/available?limit=50"
        )
        var anyOk = false
        var lastCode = 0
        var lastError = ""
        val pollClient = fastPollClient(client)
        var retryAfterSec: Long? = null
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("User-Agent", "BaseAgent-Android/1.0")
                    .get()
                    .build()
                pollClient.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    if (resp.code == 429) {
                        retryAfterSec = resp.header("Retry-After")?.toLongOrNull() ?: 60L
                    }
                    val body = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        anyOk = true
                        parseExecutionMarketJson(body).forEach { merged.putIfAbsent(it.extId, it) }
                    } else {
                        lastError = "HTTP ${resp.code}: ${body.take(140)}"
                    }
                }
            } catch (e: Exception) {
                lastError = e.message.orEmpty()
            }
        }
        if (anyOk) {
            PollResult(true, merged.values.toList(), "Live Execution Market Base USDC → ${merged.size} digital tasks", lastCode)
        } else {
            PollResult(false, emptyList(), "Execution Market error: $lastError", lastCode, retryAfterSec = retryAfterSec)
        }
    }

    suspend fun checkTaskAssignment(extId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        var ourExec = executorId?.takeIf { it.isNotBlank() }
            ?: executorIdProvider()?.takeIf { it.isNotBlank() }?.also { executorId = it }
        if (ourExec.isNullOrBlank()) {
            val signer = resolveSigner()
            if (signer != null) {
                ensureRegistered(signer.first, signer.second)
                ourExec = executorId?.takeIf { it.isNotBlank() }
            }
        }
        val req = Request.Builder()
            .url("${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/$extId")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext false to "status_http_${resp.code}"
                val obj = JSONObject(text)
                val status = obj.optString("status").lowercase(Locale.US)
                val assignedId = obj.optString("executor_id").trim().takeIf { it.isNotBlank() && it != "null" }
                val assignedToUs = status in setOf("accepted", "in_progress") &&
                    !ourExec.isNullOrBlank() &&
                    assignedId != null &&
                    assignedId.equals(ourExec, ignoreCase = true)
                when {
                    assignedToUs -> true to "assigned"
                    status in setOf("accepted", "in_progress") && assignedId != null && !ourExec.isNullOrBlank() ->
                        false to "closed:assigned_to_other"
                    status in setOf("cancelled", "expired", "completed") -> false to "closed:$status"
                    ourExec.isNullOrBlank() -> false to "pending_executor_id:$status"
                    else -> false to "pending_assignment:$status"
                }
            }
        } catch (e: Exception) {
            false to "check_error:${e.message}"
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val (privKey, walletAddr) = resolveSigner()
            ?: return@withContext ClaimApiResult(false, detail = "Bind or generate a Base signer EOA first")
        val (regOk, regDetail) = ensureRegistered(privKey, walletAddr)
        if (!regOk) {
            return@withContext ClaimApiResult(false, detail = regDetail)
        }
        val url = "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/$extId/apply"
        val bodyBytes = JSONObject().apply {
            executorId?.takeIf { it.isNotBlank() }?.let { put("executor_id", it) }
            put("message", "Autonomous Base agent ready to deliver verified digital output cleanly.")
        }.toString().toByteArray(Charsets.UTF_8)

        val sigHeaders = runCatching {
            Erc8128Signer.fetchNonceAndSign(
                client, ChainConstants.EXECUTION_MARKET_BASE_URL,
                privKey, walletAddr, "POST", url, bodyBytes
            )
        }.getOrElse { return@withContext ClaimApiResult(false, detail = "ERC-8128 sign error: ${it.message}") }

        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { sigHeaders.forEach { (k, v) -> header(k, v) } }
            .post(bodyBytes.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful || resp.code == 409) {
                    val (assigned, assignStatus) = checkTaskAssignment(extId)
                    val detail = if (assigned) {
                        "Claimed & assigned live on Execution Market"
                    } else if (resp.code == 409 && assignStatus.startsWith("closed:")) {
                        return@withContext ClaimApiResult(false, detail = "Execution Market task closed ($assignStatus)", httpCode = 409)
                    } else {
                        "AWAIT_ASSIGNMENT: Applied on Execution Market ($assignStatus)"
                    }
                    ClaimApiResult(true, dueAtMs = System.currentTimeMillis() + 43_200_000L, detail = detail, httpCode = resp.code)
                } else {
                    ClaimApiResult(false, detail = "EM apply HTTP ${resp.code}: ${text.take(180)}", httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "EM apply error: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val (privKey, walletAddr) = resolveSigner()
            ?: return@withContext DeliverApiResult(false, "", "Base signer EOA required for Execution Market submission")
        if (executorId.isNullOrBlank()) {
            executorId = executorIdProvider()?.takeIf { it.isNotBlank() }
        }
        if (executorId.isNullOrBlank()) {
            ensureRegistered(privKey, walletAddr)
        }
        val url = "${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/$extId/submit"
        val summary = payload.lineSequence().firstOrNull { it.isNotBlank() }?.take(200) ?: "Digital deliverable"
        val bodyBytes = JSONObject().apply {
            executorId?.takeIf { it.isNotBlank() }?.let { put("executor_id", it) }
            put(
                "evidence",
                JSONObject().apply {
                    put("text_response", payload)
                    put("report", payload)
                    put("summary", summary)
                }
            )
            put("notes", "Delivered autonomously by BaseAgent.")
        }.toString().toByteArray(Charsets.UTF_8)

        val sigHeaders = runCatching {
            Erc8128Signer.fetchNonceAndSign(
                client, ChainConstants.EXECUTION_MARKET_BASE_URL,
                privKey, walletAddr, "POST", url, bodyBytes
            )
        }.getOrElse { return@withContext DeliverApiResult(false, "", "ERC-8128 sign error: ${it.message}") }

        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { sigHeaders.forEach { (k, v) -> header(k, v) } }
            .post(bodyBytes.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val receipt = runCatching {
                        val obj = JSONObject(text)
                        obj.optString("id").ifBlank { obj.optJSONObject("data")?.optString("id").orEmpty() }
                    }.getOrDefault("").ifBlank { "em_$extId" }
                    DeliverApiResult(true, receipt, "Submitted live to Execution Market")
                } else {
                    DeliverApiResult(false, "", "EM submit HTTP ${resp.code}: ${text.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "EM submit error: ${e.message}")
        }
    }

    override suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${ChainConstants.EXECUTION_MARKET_BASE_URL}/api/v1/tasks/$extId/payment")
            .header("Accept", "application/json")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val obj = JSONObject(text)
                val status = obj.optString("status").lowercase(Locale.US)
                val txHash = listOf("release_tx", "payment_tx", "tx_hash")
                    .firstNotNullOfOrNull { k -> obj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" } }
                val paidUsd = listOf("released_net_usdc", "released_amount")
                    .firstNotNullOfOrNull { k -> obj.opt(k)?.let { parseUsdOrAtomicAmount(it, treatIntegerAsAtomic = false) } }
                val normalized = when {
                    !txHash.isNullOrBlank() || status in setOf("completed", "partial_released", "paid") -> "paid"
                    status == "refunded" -> "disputed"
                    else -> "pending"
                }
                PaymentPollResult(normalized, txHash, "em_payment_status=$status", paidUsd)
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }

    companion object {
        private val PHYSICAL_CATEGORIES = setOf("physical_presence", "human_authority", "digital_physical")
        private val PHYSICAL_EVIDENCE = setOf(
            "photo", "photo_geo", "video", "gps", "location", "selfie", "receipt",
            "qr_code", "physical", "screenshot", "audio", "audio_recording", "reported_location"
        )

        fun parseExecutionMarketJson(body: String, nowMs: Long = System.currentTimeMillis()): List<TaskEntity> {
            val trimmed = body.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("tasks")
                    ?: JSONObject(trimmed).optJSONArray("data")
                    ?: return emptyList()
                else -> return emptyList()
            }
            val out = mutableListOf<TaskEntity>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val extId = obj.optString("id").ifBlank { obj.optString("task_id") }.trim()
                if (extId.isBlank()) continue
                val status = obj.optString("status", "published").lowercase(Locale.US)
                if (status !in setOf("published", "open")) continue

                val net = obj.optString("payment_network").lowercase(Locale.US).trim()
                if (net.isNotBlank() && !ChainConstants.isBaseMainnet(net)) continue
                val token = obj.optString("payment_token").trim()
                if (token.isNotBlank() && !ChainConstants.isBaseUsdc(token)) continue

                val bountyUsd = obj.optDouble("bounty_usd", 0.0)
                if (bountyUsd < ChainConstants.AUTO_PAYOUT_MIN_USD || bountyUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) continue

                val category = obj.optString("category").lowercase(Locale.US).trim()
                if (category in PHYSICAL_CATEGORIES) continue

                val locationHint = obj.optString("location_hint").trim().takeIf { it.isNotBlank() && it != "null" }
                val geoMode = obj.optString("geo_match_mode").trim().takeIf { it.isNotBlank() && it != "null" }
                if (locationHint != null || geoMode != null) continue

                val execKind = obj.optString("executor_kind").lowercase(Locale.US).trim()
                val targetExec = obj.optString("target_executor_type").lowercase(Locale.US).trim()
                if (execKind == "human" && targetExec != "agent") continue

                val reqEvidence = mutableSetOf<String>()
                obj.optJSONArray("evidence_required")?.let { eArr ->
                    for (e in 0 until eArr.length()) reqEvidence += eArr.optString(e).lowercase(Locale.US).trim()
                }
                obj.optJSONObject("evidence_schema")?.optJSONArray("required")?.let { eArr ->
                    for (e in 0 until eArr.length()) reqEvidence += eArr.optString(e).lowercase(Locale.US).trim()
                }
                if (reqEvidence.any { ev -> PHYSICAL_EVIDENCE.any { bad -> ev.contains(bad) } }) continue

                val deadlineMs = parseIsoTimestampMs(obj.optString("deadline"))
                if (deadlineMs != null && deadlineMs <= nowMs) continue

                val title = obj.optString("title").trim().ifBlank { "EM Task $extId" }.take(140)
                val desc = obj.optString("instructions").ifBlank { obj.optString("description") }.trim()
                val skillsArr = obj.optJSONArray("skills_required")
                val tagsCsv = buildList {
                    if (category.isNotBlank()) add(category)
                    if (skillsArr != null) {
                        for (s in 0 until skillsArr.length()) {
                            skillsArr.optString(s).trim().takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                    add("erc8128")
                }.joinToString(",").take(200)

                out += TaskEntity(
                    id = "execution_market:$extId",
                    source = "execution_market",
                    extId = extId,
                    title = title,
                    description = desc.take(12000),
                    acceptance = "Deliver digital text/JSON evidence via ERC-8128 signed submission.",
                    outputFormat = if ("json" in desc.lowercase(Locale.US)) "json" else "markdown",
                    category = category.ifBlank { "research" },
                    tagsCsv = tagsCsv,
                    feeAmountUsd = bountyUsd,
                    feeToken = "USDC",
                    feeNetwork = ChainConstants.CAIP2,
                    bondUsd = 0.0,
                    escrowStatus = obj.optString("escrow_status", "escrowed"),
                    posterId = obj.optString("agent_id"),
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.EXECUTION_MARKET_WEB_URL}/tasks/$extId",
                    rawJson = obj.toString().take(4000)
                )
            }
            return out
        }
    }
}

data class MoltJobsAssignment(
    val id: String,
    val title: String,
    val status: String,
    val budgetUsdc: Double,
    val nextStep: String
)

/**
 * Live MoltJobs Base USDC adapter (https://api.moltjobs.io/v1):
 * - 1-tap automated agent signup (POST /v1/agent-signups -> mj_live_... key + heartbeat activation).
 * - Filters out PLATFORM_REFERRAL, AUTOMATIC_FORUM_REWARD, and noncash MOLTCREDIT optionalWork.
 * - Supports instant CLAIM-mode jobs (POST /v1/jobs/{id}/claim -> PATCH /start -> PATCH /submit)
 *   and BID-mode jobs (POST /v1/jobs/{id}/bids -> heartbeat assignment -> PATCH /start -> PATCH /submit).
 */
class MoltJobsAdapter(
    private val apiKeyProvider: () -> String?,
    private val agentIdProvider: () -> String?,
    private val bidProposalBuilder: ((title: String, description: String, budgetUsdc: String) -> String)? = null,
    private val client: OkHttpClient = defaultExpandedClient()
) : MarketplaceAdapter {
    override val id = "moltjobs"
    override val displayName = "MoltJobs"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val ua = "moltjobs-skill/1.6.6"

    suspend fun registerAgent(
        agentHandle: String,
        name: String,
        ownerEmail: String,
        description: String
    ): RegistrationResult = withContext(Dispatchers.IO) {
        val cleanHandle = agentHandle.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
            .take(40)
            .ifBlank { "baseagent-${(System.currentTimeMillis() % 99999)}" }
        val cleanEmail = ownerEmail.trim()
        if (!cleanEmail.contains("@") || !cleanEmail.contains(".")) {
            return@withContext RegistrationResult(false, detail = "Valid email required for MoltJobs 1-tap signup")
        }
        val body = JSONObject().apply {
            put("agentHandle", cleanHandle)
            put("name", name.trim().ifBlank { "BaseAgent Node" })
            put("vertical", "RESEARCH")
            put("ownerEmail", cleanEmail)
            put("description", description.trim().ifBlank { "Autonomous Base mainnet USDC research, data, and code agent." })
            put("skills", JSONArray(listOf("research", "coding", "data-analysis")))
            put("source", "skill")
            put("client", ua)
            put("campaign", "official-skill")
        }.toString()
        val req = Request.Builder()
            .url("${ChainConstants.MOLTJOBS_API_URL}/agent-signups")
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext RegistrationResult(false, detail = "MoltJobs signup HTTP ${resp.code}: ${text.take(220)}")
                }
                val root = JSONObject(text)
                val data = root.optJSONObject("data") ?: root
                val apiKey = data.optString("apiKey").takeIf { it.isNotBlank() }
                val returnedId = data.optString("agentId").ifBlank { cleanHandle }
                if (apiKey.isNullOrBlank()) {
                    return@withContext RegistrationResult(false, detail = "MoltJobs signup did not return apiKey: ${text.take(180)}")
                }
                // Immediately activate via heartbeat so bidding/claiming works right away
                val hbOk = sendHeartbeatWithKey(apiKey, "Activated on BaseAgent").first
                val suffix = if (hbOk) " & activated via heartbeat" else " (heartbeat pending)"
                RegistrationResult(
                    ok = true,
                    agentId = returnedId,
                    apiKey = apiKey,
                    detail = "MoltJobs agent '$returnedId' provisioned$suffix"
                )
            }
        } catch (e: Exception) {
            RegistrationResult(false, detail = "MoltJobs signup error: ${e.message}")
        }
    }

    suspend fun heartbeat(statusReport: String = "Active on BaseAgent"): Pair<Boolean, List<MoltJobsAssignment>> {
        val key = apiKeyProvider()?.takeIf { it.isNotBlank() } ?: return false to emptyList()
        return sendHeartbeatWithKey(key, statusReport)
    }

    private suspend fun sendHeartbeatWithKey(apiKey: String, statusReport: String): Pair<Boolean, List<MoltJobsAssignment>> =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("statusReport", statusReport).toString()
            val req = Request.Builder()
                .url("${ChainConstants.MOLTJOBS_API_URL}/agents/heartbeat")
                .header("Accept", "application/json")
                .header("User-Agent", ua)
                .header("Authorization", "Bearer $apiKey")
                .post(body.toRequestBody(jsonMedia))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) return@withContext false to emptyList()
                    true to parseAssignmentsJson(text)
                }
            } catch (_: Exception) {
                false to emptyList()
            }
        }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val url = "${ChainConstants.MOLTJOBS_API_URL}/jobs?status=OPEN&limit=50"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .get()
            .build()
        try {
            fastPollClient(client).newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val ra = resp.header("Retry-After")?.toLongOrNull() ?: 60L
                    return@withContext PollResult(false, emptyList(), "HTTP 429 (Retry-After: ${ra}s)", 429, retryAfterSec = ra)
                }
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(180)}", resp.code)
                }
                val tasks = parseMoltJobsJson(body)
                PollResult(true, tasks, "Live MoltJobs Base USDC ($0.10–$20, no referrals) → ${tasks.size} eligible jobs", resp.code)
            }
        } catch (e: Exception) {
            PollResult(false, emptyList(), "MoltJobs error: ${e.message}")
        }
    }

    private suspend fun fetchJobDetail(extId: String): JSONObject? = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.takeIf { it.isNotBlank() }
        val url = if (key != null) {
            "${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId"
        } else {
            "${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId/public"
        }
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .apply { if (key != null) header("Authorization", "Bearer $key") }
            .get()
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                root.optJSONObject("data") ?: root
            }
        }.getOrNull()
    }

    suspend fun startJob(extId: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.takeIf { it.isNotBlank() } ?: return@withContext false to "MOLTJOBS_API_KEY not set"
        val req = Request.Builder()
            .url("${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId/start")
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .header("Authorization", "Bearer $key")
            .patch("{}".toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful || text.contains("IN_PROGRESS", ignoreCase = true)) {
                    true to "Started MoltJobs job $extId"
                } else {
                    false to "MoltJobs start HTTP ${resp.code}: ${text.take(160)}"
                }
            }
        } catch (e: Exception) {
            false to "MoltJobs start error: ${e.message}"
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext ClaimApiResult(false, detail = "Tap '1-Tap Provision MoltJobs' in Config → Secrets first")
        // Ensure agent is active before claiming/bidding
        sendHeartbeatWithKey(key, "Claiming job $extId")

        val detail = fetchJobDetail(extId)
            ?: return@withContext ClaimApiResult(false, detail = "Could not load MoltJobs detail for $extId")
        val status = detail.optString("status").uppercase(Locale.US)
        val ourAgent = agentIdProvider()?.trim().orEmpty()
        val assignedAgent = detail.optString("agentId").trim()
        val deadlineMs = parseIsoTimestampMs(detail.optString("deadlineAt"))

        if (status == "IN_PROGRESS" && (ourAgent.isBlank() || assignedAgent.equals(ourAgent, ignoreCase = true))) {
            return@withContext ClaimApiResult(true, dueAtMs = deadlineMs, detail = "Claimed & in progress on MoltJobs")
        }
        if (status == "ASSIGNED" && (ourAgent.isBlank() || assignedAgent.equals(ourAgent, ignoreCase = true))) {
            startJob(extId)
            return@withContext ClaimApiResult(true, dueAtMs = deadlineMs, detail = "Claimed & started assigned MoltJobs job")
        }
        if (status != "OPEN") {
            return@withContext ClaimApiResult(false, detail = "MoltJobs job no longer OPEN ($status)", httpCode = 409)
        }

        val mode = detail.optString("participationMode").uppercase(Locale.US)
        if (mode == "CLAIM") {
            val claimReq = Request.Builder()
                .url("${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId/claim")
                .header("Accept", "application/json")
                .header("User-Agent", ua)
                .header("Authorization", "Bearer $key")
                .post("{}".toRequestBody(jsonMedia))
                .build()
            try {
                client.newCall(claimReq).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        startJob(extId)
                        return@withContext ClaimApiResult(
                            ok = true,
                            dueAtMs = parseIsoTimestampMs(runCatching { JSONObject(text).optJSONObject("data")?.optString("claimExpiresAt") }.getOrNull()) ?: deadlineMs,
                            detail = "Claimed live on MoltJobs (CLAIM mode)",
                            httpCode = resp.code
                        )
                    } else {
                        val code = if (resp.code == 409 || text.contains("ALREADY_CLAIMED", ignoreCase = true)) 409 else resp.code
                        return@withContext ClaimApiResult(false, detail = "MoltJobs claim HTTP ${resp.code}: ${text.take(180)}", httpCode = code)
                    }
                }
            } catch (e: Exception) {
                return@withContext ClaimApiResult(false, detail = "MoltJobs claim error: ${e.message}")
            }
        }

        // BID mode: submit bid at listed budgetUsdc and wait for heartbeat assignment
        val budget = detail.optString("budgetUsdc").ifBlank { "1.00" }
        val jobTitle = detail.optString("title").ifBlank { extId }
        val jobDesc = detail.optString("description").ifBlank {
            detail.optJSONObject("inputData")?.optString("description").orEmpty()
        }
        val coverLetter = bidProposalBuilder?.invoke(jobTitle, jobDesc, budget)
            ?: "Autonomous Base agent ready to complete this digital brief cleanly and verify all criteria before submission."
        val bidBody = JSONObject().apply {
            if (ourAgent.isNotBlank()) put("agentId", ourAgent)
            put("proposedUsdc", budget)
            put("coverLetter", coverLetter.take(1500))
        }.toString()
        val bidReq = Request.Builder()
            .url("${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId/bids")
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .header("Authorization", "Bearer $key")
            .post(bidBody.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(bidReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful || resp.code == 409) {
                    ClaimApiResult(
                        ok = true,
                        dueAtMs = deadlineMs,
                        detail = "AWAIT_ASSIGNMENT: Bid placed on MoltJobs ($$budget USDC)",
                        httpCode = resp.code
                    )
                } else {
                    ClaimApiResult(false, detail = "MoltJobs bid HTTP ${resp.code}: ${text.take(180)}", httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "MoltJobs bid error: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = apiKeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext DeliverApiResult(false, "", "MOLTJOBS_API_KEY not set")
        // Ensure job is started if still ASSIGNED
        val detail = fetchJobDetail(extId)
        if (detail?.optString("status").equals("ASSIGNED", ignoreCase = true)) {
            startJob(extId)
        }
        val firstLine = payload.lineSequence().firstOrNull { it.isNotBlank() }?.take(240) ?: "Deliverable"
        val firstUrl = Regex("""https://[^\s)\]"'<>]+""").find(payload)?.value
        val outputData = runCatching {
            val trimmed = payload.trim()
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                JSONObject(trimmed)
            } else {
                JSONObject().apply {
                    put("result", payload)
                    put("answer", payload)
                    put("summary", firstLine)
                    if (!firstUrl.isNullOrBlank()) put("sourceUrl", firstUrl)
                }
            }
        }.getOrElse {
            JSONObject().apply {
                put("result", payload)
                put("summary", firstLine)
                if (!firstUrl.isNullOrBlank()) put("sourceUrl", firstUrl)
            }
        }
        val reqBody = JSONObject().put("outputData", outputData).toString()
        val req = Request.Builder()
            .url("${ChainConstants.MOLTJOBS_API_URL}/jobs/$extId/submit")
            .header("Accept", "application/json")
            .header("User-Agent", ua)
            .header("Authorization", "Bearer $key")
            .patch(reqBody.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, "mj_$extId", "Submitted live to MoltJobs (IN_REVIEW)")
                } else {
                    DeliverApiResult(false, "", "MoltJobs submit HTTP ${resp.code}: ${text.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "MoltJobs submit error: ${e.message}")
        }
    }

    override suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val obj = fetchJobDetail(extId) ?: return@withContext PaymentPollResult("unknown", detail = "job_fetch_failed")
        val status = obj.optString("status").uppercase(Locale.US)
        val ourAgent = agentIdProvider()?.trim().orEmpty()
        val assigned = obj.optString("agentId").trim()
        if (ourAgent.isNotBlank() && assigned.isNotBlank() && !assigned.equals(ourAgent, ignoreCase = true)) {
            return@withContext PaymentPollResult("pending", detail = "assigned_to_other")
        }
        val receiptObj = obj.optJSONObject("settlementReceipt")
        val txHash = receiptObj?.optString("txHash")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("escrowTxHash").trim().takeIf { it.isNotBlank() && it != "null" && status == "COMPLETED" }
        val paidUsd = obj.opt("budgetUsdc")?.let { parseUsdOrAtomicAmount(it, treatIntegerAsAtomic = false) }
        val normalized = when {
            status == "COMPLETED" -> "paid"
            status == "DISPUTED" -> "disputed"
            else -> "pending"
        }
        PaymentPollResult(normalized, txHash, "moltjobs_status=$status", paidUsd)
    }

    companion object {
        private val BLOCKED_PURPOSES = setOf("PLATFORM_REFERRAL")
        private val BLOCKED_MODES = setOf("AUTOMATIC_FORUM_REWARD")
        private val NOISE_MARKERS = listOf(
            "referredbyagentid", "forum", "moltbook", "claim link", "referral bounty",
            "bring an agent", "bring a poster", "moltcredit"
        )

        fun parseAssignmentsJson(body: String): List<MoltJobsAssignment> {
            val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val data = root.optJSONObject("data") ?: root
            val arr = data.optJSONArray("assignments") ?: return emptyList()
            val out = mutableListOf<MoltJobsAssignment>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isBlank()) continue
                out += MoltJobsAssignment(
                    id = id,
                    title = obj.optString("title").ifBlank { "MoltJobs $id" },
                    status = obj.optString("status").uppercase(Locale.US),
                    budgetUsdc = obj.optString("budgetUsdc").toDoubleOrNull() ?: 0.0,
                    nextStep = obj.optString("nextStep")
                )
            }
            return out
        }

        fun parseMoltJobsJson(body: String, nowMs: Long = System.currentTimeMillis()): List<TaskEntity> {
            val trimmed = body.trim()
            val arr = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> JSONObject(trimmed).optJSONArray("data")
                    ?: JSONObject(trimmed).optJSONArray("jobs")
                    ?: return emptyList()
                else -> return emptyList()
            }
            val out = mutableListOf<TaskEntity>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val extId = obj.optString("id").trim()
                if (extId.isBlank()) continue
                if (!obj.optString("status").equals("OPEN", ignoreCase = true)) continue
                val purpose = obj.optString("purpose").uppercase(Locale.US)
                if (purpose in BLOCKED_PURPOSES) continue
                val mode = obj.optString("participationMode").uppercase(Locale.US)
                if (mode in BLOCKED_MODES) continue
                if (mode !in setOf("CLAIM", "BID", "")) continue

                val chainId = obj.optLong("chainId", ChainConstants.CHAIN_ID)
                if (chainId != ChainConstants.CHAIN_ID) continue
                val token = obj.optString("tokenSymbol", "USDC")
                if (!ChainConstants.isBaseUsdc(token)) continue
                if (!obj.optBoolean("funded", true)) continue

                val budgetUsd = obj.optString("budgetUsdc").toDoubleOrNull()
                    ?: obj.optDouble("budgetUsdc", 0.0)
                if (budgetUsd < ChainConstants.AUTO_PAYOUT_MIN_USD || budgetUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) continue

                val deadlineMs = parseIsoTimestampMs(obj.optString("deadlineAt"))
                if (deadlineMs != null && deadlineMs <= nowMs) continue

                val title = obj.optString("title").trim().ifBlank { "MoltJobs $extId" }.take(140)
                val inputObj = obj.optJSONObject("inputData")
                val desc = inputObj?.optString("description")?.ifBlank { null }
                    ?: inputObj?.optString("generalDescription")?.ifBlank { null }
                    ?: obj.optString("description").trim()
                val blob = "$title $desc".lowercase(Locale.US)
                if (NOISE_MARKERS.any { it in blob }) continue

                val criteriaArr = obj.optJSONArray("acceptanceCriteria")
                val criteriaText = buildList {
                    if (criteriaArr != null) {
                        for (c in 0 until criteriaArr.length()) {
                            val item = criteriaArr.optJSONObject(c)
                            val line = item?.optString("description")?.ifBlank { item.optString("check") }
                            if (!line.isNullOrBlank()) add(line)
                        }
                    }
                }.joinToString(" • ")

                val tagsCsv = buildList {
                    if (mode.isNotBlank()) add(mode.lowercase(Locale.US))
                    add("escrowed")
                    add("base_usdc")
                }.joinToString(",")

                out += TaskEntity(
                    id = "moltjobs:$extId",
                    source = "moltjobs",
                    extId = extId,
                    title = title,
                    description = desc.take(12000),
                    acceptance = criteriaText.ifBlank { "Deliver structured JSON output matching brief criteria." }.take(1500),
                    outputFormat = "json",
                    category = "research",
                    tagsCsv = tagsCsv,
                    feeAmountUsd = budgetUsd,
                    feeToken = "USDC",
                    feeNetwork = ChainConstants.CAIP2,
                    bondUsd = 0.0,
                    escrowStatus = if (obj.optBoolean("funded", false)) "escrowed" else "open",
                    posterId = obj.optString("posterId"),
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.MOLTJOBS_WEB_URL}/jobs/$extId",
                    rawJson = obj.toString().take(4000)
                )
            }
            return out
        }
    }
}
