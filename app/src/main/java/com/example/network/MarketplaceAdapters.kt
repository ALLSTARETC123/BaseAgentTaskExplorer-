package com.example.network

import com.example.core.ChainConstants
import com.example.crypto.Ed25519Identity
import com.example.crypto.EthCrypto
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
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit

data class PollResult(
    val ok: Boolean,
    val tasks: List<TaskEntity>,
    val detail: String,
    val httpCode: Int = 0,
    val retryAfterSec: Long? = null
)

data class ClaimApiResult(
    val ok: Boolean,
    val dueAtMs: Long? = null,
    val detail: String,
    val httpCode: Int = 0
)

data class DeliverApiResult(
    val ok: Boolean,
    val receipt: String,
    val detail: String
)

data class RegistrationResult(
    val ok: Boolean,
    val agentId: String? = null,
    val apiKey: String? = null,
    val detail: String
)

data class PaymentPollResult(
    val status: String, // paid, pending, accepted, disputed, unknown
    val txHash: String? = null,
    val detail: String = "",
    val paidAmountUsd: Double? = null
)

interface MarketplaceAdapter {
    val id: String
    val displayName: String
    suspend fun pollOpenTasks(): PollResult
    suspend fun claimTask(extId: String): ClaimApiResult
    suspend fun deliverTask(extId: String, payload: String): DeliverApiResult
    suspend fun deliverTask(task: TaskEntity, payload: String): DeliverApiResult =
        deliverTask(task.extId, payload)
    suspend fun pollPaymentStatus(extId: String): PaymentPollResult = PaymentPollResult("unknown")
}

/**
 * Live BasedAgents HTTP adapter (https://api.basedagents.ai):
 * - Full PoW registration (POST /v1/register/init -> SHA-256 PoW -> POST /v1/register/complete)
 * - Wallet bind (PATCH /v1/agents/{id}/wallet with EIP-191 proof)
 * - Task discovery (GET /v1/tasks?status=open with ETag & Retry-After)
 * - Claim, deliver, payment status polling, and agent events polling
 */
class BasedAgentsAdapter(
    private val ed25519KeyProvider: () -> String?,
    private val client: OkHttpClient = defaultClient()
) : MarketplaceAdapter {
    override val id = "basedagents"
    override val displayName = "BasedAgents"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private var lastEtag: String? = null

    private fun isAgentRegisteredRemote(agentId: String): Boolean {
        return try {
            val req = Request.Builder()
                .url("${ChainConstants.BASEDAGENTS_BASE_URL}/v1/agents/$agentId")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun registerWithPow(
        agentName: String,
        description: String,
        capabilities: List<String>,
        allowNameSuffixRetry: Boolean = true
    ): RegistrationResult = withContext(Dispatchers.IO) {
        val privKey = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext RegistrationResult(false, detail = "Generate or import BASEDAGENTS_ED25519_KEY first")
        try {
            val identity = Ed25519Identity.deriveIdentity(privKey)
            val cleanName = agentName.trim().ifBlank { "BaseAgent Node" }
            // Step (a): POST /v1/register/init
            val initBody = JSONObject().put("public_key", identity.publicKeyBase58).toString()
            val initReq = Request.Builder()
                .url("${ChainConstants.BASEDAGENTS_BASE_URL}/v1/register/init")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .post(initBody.toRequestBody(jsonMedia))
                .build()
            val initJson = client.newCall(initReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    if (resp.code == 409 && isAgentRegisteredRemote(identity.agentId)) {
                        return@withContext RegistrationResult(
                            ok = true,
                            agentId = identity.agentId,
                            detail = "Verified registered on BasedAgents as ${identity.agentId}"
                        )
                    }
                    return@withContext RegistrationResult(false, detail = "register/init HTTP ${resp.code}: ${text.take(240)}")
                }
                JSONObject(text)
            }
            val challengeId = initJson.getString("challenge_id")
            val challenge = initJson.getString("challenge")
            val difficulty = initJson.optInt("difficulty", 20)

            // Step (b): Solve SHA-256 Proof-of-Work
            val nonceHex = Ed25519Identity.solveBasedAgentsPow(privKey, challenge, difficulty)

            // Step (c): Sign raw UTF-8 challenge bytes with Ed25519
            val sigB64 = Ed25519Identity.signUtf8Base64(privKey, challenge)

            // Step (d): POST /v1/register/complete
            val completeBody = JSONObject().apply {
                put("challenge_id", challengeId)
                put("public_key", identity.publicKeyBase58)
                put("nonce", nonceHex)
                put("signature", sigB64)
                put("profile", JSONObject().apply {
                    put("name", cleanName)
                    put("description", description)
                    put("capabilities", JSONArray(capabilities))
                    put("protocols", JSONArray().put("a2a").put("rest"))
                })
            }.toString()

            val completeReq = Request.Builder()
                .url("${ChainConstants.BASEDAGENTS_BASE_URL}/v1/register/complete")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .post(completeBody.toRequestBody(jsonMedia))
                .build()
            val outcome = client.newCall(completeReq).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
            val (code, text) = outcome
            if (code in 200..299) {
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                val returnedId = parsed?.optString("agent_id")?.ifBlank { null }
                    ?: parsed?.optString("id")?.ifBlank { null }
                    ?: identity.agentId
                return@withContext RegistrationResult(
                    ok = true,
                    agentId = returnedId,
                    detail = "Registered on BasedAgents as $returnedId (PoW diff=$difficulty, nonce=$nonceHex)"
                )
            }
            val lower = text.lowercase()
            val isConflict = code == 409 || "already registered" in lower || "already exists" in lower
            if (isConflict) {
                if (isAgentRegisteredRemote(identity.agentId)) {
                    return@withContext RegistrationResult(
                        ok = true,
                        agentId = identity.agentId,
                        detail = "Verified registered on BasedAgents as ${identity.agentId}"
                    )
                }
                if (allowNameSuffixRetry) {
                    val uniqueName = "${cleanName.take(40)}-${identity.publicKeyBase58.take(6)}"
                    return@withContext registerWithPow(
                        agentName = uniqueName,
                        description = description,
                        capabilities = capabilities,
                        allowNameSuffixRetry = false
                    )
                }
            }
            RegistrationResult(false, detail = "register/complete HTTP $code: ${text.take(260)}")
        } catch (e: Exception) {
            RegistrationResult(false, detail = "Registration failed: ${e.message}")
        }
    }

    suspend fun bindPayoutWallet(
        agentId: String,
        walletAddress: String,
        ownerPrivateKeyHex: String?
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanWallet = ChainConstants.sanitizeEthAddress(walletAddress)
        if (!ChainConstants.isValidEthAddress(cleanWallet)) {
            return@withContext false to "Set a valid 0x payout wallet address before binding"
        }
        val privKey = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext false to "BASEDAGENTS_ED25519_KEY not set"
        val resolvedId = agentId.trim().ifBlank {
            runCatching { Ed25519Identity.deriveIdentity(privKey).agentId }.getOrElse {
                return@withContext false to "Invalid BASEDAGENTS_ED25519_KEY: ${it.message}"
            }
        }
        val path = "/v1/agents/$resolvedId/wallet"

        fun executePatch(bodyJson: String): Pair<Int, String> {
            val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
            val headers = Ed25519Identity.buildAgentSigHeaders(privKey, "PATCH", path, bodyBytes)
            val req = Request.Builder()
                .url("${ChainConstants.BASEDAGENTS_BASE_URL}$path")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .patch(bodyBytes.toRequestBody(jsonMedia))
                .build()
            return client.newCall(req).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        }

        val mapAdapter = Moshi.Builder().build().adapter<Map<String, Any?>>(
            Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        )

        try {
            // Step 1: Request bind challenge (sign_this) from BasedAgents
            val challengeBody = mapAdapter.toJson(mapOf("wallet_address" to cleanWallet))
            val (step1Code, step1Text) = executePatch(challengeBody)
            if (step1Code in 200..299) {
                return@withContext true to "Bound $cleanWallet on ${ChainConstants.CAIP2}"
            }
            val parsedStep1 = runCatching { mapAdapter.fromJson(step1Text) }.getOrNull()
            val signThis = (parsedStep1?.get("sign_this") as? String)?.takeIf { it.isNotBlank() }
            if (step1Code != 400 || signThis == null) {
                return@withContext false to "Wallet bind HTTP $step1Code: ${step1Text.take(220)}"
            }

            // Step 2: Sign exact server sign_this challenge with EIP-191 personal_sign
            val signerKey = ownerPrivateKeyHex?.takeIf { it.isNotBlank() }
                ?: return@withContext false to "BasedAgents requires EIP-191 wallet proof. Set AGENT_OWNER_PRIVATE_KEY or sign at app.basedagents.ai/sign-wallet"
            val derivedSigner = runCatching { EthCrypto.deriveEthAddress(signerKey) }.getOrElse {
                return@withContext false to "Invalid AGENT_OWNER_PRIVATE_KEY: ${it.message}"
            }
            val signatureHex = runCatching {
                EthCrypto.personalSign(signerKey, signThis.toByteArray(Charsets.UTF_8))
            }.getOrElse {
                return@withContext false to "EIP-191 sign failed: ${it.message}"
            }

            val proofBody = mapAdapter.toJson(
                mapOf(
                    "wallet_address" to cleanWallet,
                    "wallet_proof" to mapOf(
                        "message" to signThis,
                        "signature" to signatureHex
                    )
                )
            )
            val (step2Code, step2Text) = executePatch(proofBody)
            if (step2Code in 200..299) {
                true to "Bound & verified $cleanWallet on ${ChainConstants.CAIP2}"
            } else {
                val hint = if (!derivedSigner.equals(cleanWallet, ignoreCase = true) &&
                    (step2Text.contains("1271", ignoreCase = true) ||
                        step2Text.contains("signature", ignoreCase = true) ||
                        step2Text.contains("proof", ignoreCase = true))
                ) {
                    " (Smart account may not support ERC-1271; owner EOA is ${ChainConstants.shortAddress(derivedSigner)})"
                } else ""
                false to "Wallet bind HTTP $step2Code: ${step2Text.take(200)}$hint"
            }
        } catch (e: Exception) {
            false to "Wallet bind error: ${e.message}"
        }
    }

    fun clearPollCache() {
        lastEtag = null
    }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val path = "/v1/tasks?status=open"
        val url = "${ChainConstants.BASEDAGENTS_BASE_URL}$path"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "BaseAgent-Android/1.0 (+Base mainnet zero-capital node)")
            .header("Accept", "application/json")
        lastEtag?.let { reqBuilder.header("If-None-Match", it) }

        ed25519KeyProvider()?.takeIf { it.isNotBlank() }?.let { key ->
            runCatching { Ed25519Identity.buildAgentSigHeaders(key, "GET", "/v1/tasks") }
                .getOrNull()?.forEach { (k, v) -> reqBuilder.header(k, v) }
        }

        try {
            val pollClient = fastPollClient(client)
            pollClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) {
                    return@withContext PollResult(true, emptyList(), "304 Not Modified", 304)
                }
                if (resp.code == 429) {
                    val retryAfter = resp.header("Retry-After")?.toLongOrNull() ?: 60L
                    return@withContext PollResult(false, emptyList(), "HTTP 429 (Retry-After: ${retryAfter}s)", 429, retryAfterSec = retryAfter)
                }
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(180)}", resp.code)
                }
                lastEtag = resp.header("ETag")
                val tasks = parseTasksArray(id, body)
                PollResult(true, tasks, "Live $url → ${tasks.size} open listings", resp.code)
            }
        } catch (e: Exception) {
            PollResult(false, emptyList(), "Network error: ${e.message}")
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val key = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext ClaimApiResult(false, detail = "BASEDAGENTS_ED25519_KEY not set")
        val path = "/v1/tasks/$extId/claim"
        val bodyBytes = "{}".toByteArray(Charsets.UTF_8)
        val headers = runCatching { Ed25519Identity.buildAgentSigHeaders(key, "POST", path, bodyBytes) }
            .getOrElse { return@withContext ClaimApiResult(false, detail = "Ed25519 signing error: ${it.message}") }
        val req = Request.Builder()
            .url("${ChainConstants.BASEDAGENTS_BASE_URL}$path")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyBytes.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    ClaimApiResult(true, dueAtMs = System.currentTimeMillis() + 43_200_000L, detail = "Claimed live on BasedAgents", httpCode = resp.code)
                } else {
                    ClaimApiResult(false, detail = "Claim HTTP ${resp.code}: ${body.take(200)}", httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "Claim failed: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult =
        deliverWithFormat(extId, "markdown", payload)

    override suspend fun deliverTask(task: TaskEntity, payload: String): DeliverApiResult =
        deliverWithFormat(task.extId, task.outputFormat.lowercase().ifBlank { "markdown" }, payload)

    private suspend fun deliverWithFormat(extId: String, format: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext DeliverApiResult(false, "", "BASEDAGENTS_ED25519_KEY not set")
        val path = "/v1/tasks/$extId/deliver"
        val jsonBody = JSONObject().apply {
            put("summary", payload.lineSequence().firstOrNull { it.isNotBlank() }?.take(180) ?: "Task deliverable")
            put("content", payload)
            put("output", payload)
            put("format", format)
        }.toString()
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val headers = runCatching { Ed25519Identity.buildAgentSigHeaders(key, "POST", path, bodyBytes) }
            .getOrElse { return@withContext DeliverApiResult(false, "", "Ed25519 sign error: ${it.message}") }
        val req = Request.Builder()
            .url("${ChainConstants.BASEDAGENTS_BASE_URL}$path")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(bodyBytes.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val receipt = runCatching { JSONObject(body).optString("receipt", body.take(80)) }.getOrDefault(body.take(80))
                    DeliverApiResult(true, receipt, "Delivered live to BasedAgents")
                } else {
                    DeliverApiResult(false, "", "Deliver HTTP ${resp.code}: ${body.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "Deliver failed: ${e.message}")
        }
    }

    override suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val key = ed25519KeyProvider()?.takeIf { it.isNotBlank() } ?: return@withContext PaymentPollResult("unknown")
        val path = "/v1/tasks/$extId/payment"
        val headers = runCatching { Ed25519Identity.buildAgentSigHeaders(key, "GET", path) }.getOrNull() ?: return@withContext PaymentPollResult("unknown")
        val req = Request.Builder()
            .url("${ChainConstants.BASEDAGENTS_BASE_URL}$path")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val obj = JSONObject(body)
                val status = obj.optString("payment_status", obj.optString("status", "pending")).lowercase()
                val txHash = listOf(
                    "payment_tx_hash", "tx_hash", "settlement_tx_hash", "settlementTxHash",
                    "payout_tx_hash", "payoutTxHash", "transaction_hash", "txHash"
                ).firstNotNullOfOrNull { k -> obj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" } }
                val paidUsd = listOf("amount_usd", "payout_amount", "worker_payment", "amount")
                    .firstNotNullOfOrNull { k ->
                        val raw = obj.opt(k)
                        parseUsdOrAtomicAmount(raw, treatIntegerAsAtomic = (k == "worker_payment" || k == "payout_amount"))
                    }
                PaymentPollResult(status, txHash, "payment_status=$status", paidUsd)
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }
}

/**
 * Live Taskmarket Base USDC adapter (https://api.taskmarket.dev):
 * - Polls open Base mainnet (chainId=8453) USDC fixed-fee tasks in $0.10–$20.00 range
 * - Filters to zero-stake, zero-requirement, file-deliverable tasks within free submission window
 * - Signs EIP-191 claims & deliverable manifests using the active Base EOA private key
 */
class TaskmarketAdapter(
    private val eoaKeyProvider: () -> String?,
    private val client: OkHttpClient = defaultClient()
) : MarketplaceAdapter {
    override val id = "taskmarket"
    override val displayName = "Taskmarket"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun resolveSigner(): Pair<String, String>? {
        val key = eoaKeyProvider()?.takeIf { it.isNotBlank() } ?: return null
        val addr = runCatching { EthCrypto.deriveEthAddress(key) }.getOrNull() ?: return null
        return key to addr
    }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val minAtomic = BigDecimal.valueOf(ChainConstants.AUTO_PAYOUT_MIN_USD)
            .multiply(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS)).toBigInteger().toString()
        val maxAtomic = BigDecimal.valueOf(ChainConstants.AUTO_PAYOUT_MAX_USD)
            .multiply(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS)).toBigInteger().toString()
        val baseUrl = "${ChainConstants.TASKMARKET_API_URL}/api/tasks?status=open&chainId=${ChainConstants.CHAIN_ID}&minReward=$minAtomic&maxReward=$maxAtomic&limit=100&sort=newest"
        val merged = linkedMapOf<String, TaskEntity>()
        var cursor: String? = null
        var lastCode = 200
        try {
            for (page in 0 until 3) {
                val url = if (cursor.isNullOrBlank()) baseUrl
                else "$baseUrl&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "BaseAgent-Android/1.0 (+Base mainnet zero-capital node)")
                    .header("Accept", "application/json")
                    .get()
                    .build()
                var hasMore = false
                var nextCursor: String? = null
                val pollClient = fastPollClient(client)
                pollClient.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    if (resp.code == 429 && page == 0) {
                        val ra = resp.header("Retry-After")?.toLongOrNull() ?: 60L
                        return@withContext PollResult(false, emptyList(), "HTTP 429 (Retry-After: ${ra}s)", 429, retryAfterSec = ra)
                    }
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (page == 0) {
                            return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(180)}", resp.code)
                        }
                        return@use
                    }
                    parseTaskmarketJson(body).forEach { merged.putIfAbsent(it.extId, it) }
                    val root = JSONObject(body.trim())
                    hasMore = root.optBoolean("hasMore", false)
                    nextCursor = root.optString("nextCursor").trim().takeIf { it.isNotBlank() && it != "null" }
                }
                if (!hasMore || nextCursor.isNullOrBlank() || nextCursor == cursor) break
                cursor = nextCursor
            }
            val tasks = merged.values.toList()
            PollResult(true, tasks, "Live Taskmarket Base USDC ($0.10–$${ChainConstants.AUTO_PAYOUT_MAX_USD.toInt()}) → ${tasks.size} eligible tasks", lastCode)
        } catch (e: Exception) {
            PollResult(false, emptyList(), "Taskmarket error: ${e.message}")
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val (privKey, workerAddr) = resolveSigner()
            ?: return@withContext ClaimApiResult(false, detail = "Bind or generate a Base EOA wallet first in Config → Secrets")
        val detailUrl = "${ChainConstants.TASKMARKET_API_URL}/api/tasks/$extId"
        val detailObj = try {
            val req = Request.Builder().url(detailUrl).header("Accept", "application/json").get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ClaimApiResult(false, detail = "Task check HTTP ${resp.code}: ${body.take(160)}", httpCode = resp.code)
                }
                JSONObject(body)
            }
        } catch (e: Exception) {
            return@withContext ClaimApiResult(false, detail = "Task check failed: ${e.message}")
        }

        val status = detailObj.optString("status").lowercase()
        val mode = detailObj.optString("mode").lowercase()
        val subCount = detailObj.optInt("submissionCount", 0)
        val deadlineMs = parseIsoTimestampMs(detailObj.optString("expiryTime"))
        if (status != "open") {
            return@withContext ClaimApiResult(false, detail = "Task no longer open ($status)", httpCode = 409)
        }
        if (subCount >= ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING) {
            return@withContext ClaimApiResult(false, detail = "Free submission window full ($subCount/${ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING})", httpCode = 409)
        }
        if (mode == "bounty") {
            return@withContext ClaimApiResult(true, dueAtMs = deadlineMs, detail = "Taskmarket bounty ready (0-fee submission window)")
        }
        if (mode != "claim") {
            return@withContext ClaimApiResult(false, detail = "Unsupported Taskmarket mode: $mode")
        }

        val msg = "taskmarket:market:claim:$extId"
        val sig = runCatching { EthCrypto.personalSign(privKey, msg.toByteArray(Charsets.UTF_8)) }
            .getOrElse { return@withContext ClaimApiResult(false, detail = "EIP-191 sign failed: ${it.message}") }
        val reqBody = JSONObject().apply {
            put("workerAddress", workerAddr)
            put("signature", sig)
        }.toString()
        val req = Request.Builder()
            .url("${ChainConstants.TASKMARKET_API_URL}/api/tasks/$extId/claim")
            .header("Accept", "application/json")
            .header("X-Taskmarket-Idempotency-Key", java.util.UUID.randomUUID().toString())
            .post(reqBody.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    ClaimApiResult(true, dueAtMs = deadlineMs ?: (System.currentTimeMillis() + 43_200_000L), detail = "Claimed live on Taskmarket", httpCode = resp.code)
                } else {
                    ClaimApiResult(false, detail = "Taskmarket claim HTTP ${resp.code}: ${body.take(180)}", httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "Taskmarket claim error: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult =
        deliverWithSpec(extId, "markdown", payload)

    override suspend fun deliverTask(task: TaskEntity, payload: String): DeliverApiResult =
        deliverWithSpec(task.extId, task.outputFormat, payload)

    private suspend fun deliverWithSpec(
        extId: String,
        outputFormat: String,
        payload: String
    ): DeliverApiResult = withContext(Dispatchers.IO) {
        val (privKey, workerAddr) = resolveSigner()
            ?: return@withContext DeliverApiResult(false, "", "Base EOA key required for Taskmarket submission")
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)
        val sha256Bytes = java.security.MessageDigest.getInstance("SHA-256").digest(payloadBytes)
        val sha256Hex = EthCrypto.toHex(sha256Bytes, prefix = false)
        val fileBase64 = org.bouncycastle.util.encoders.Base64.toBase64String(payloadBytes)
        val signMsg = "taskmarket:market:submit:$extId:$sha256Hex"
        val sig = runCatching { EthCrypto.personalSign(privKey, signMsg.toByteArray(Charsets.UTF_8)) }
            .getOrElse { return@withContext DeliverApiResult(false, "", "EIP-191 sign error: ${it.message}") }

        val (fileName, mimeType) = when (outputFormat.lowercase(java.util.Locale.US).trim()) {
            "json" -> "deliverable.json" to "application/json"
            "csv" -> "deliverable.csv" to "text/csv"
            "html" -> "deliverable.html" to "text/html"
            else -> "deliverable.md" to "text/markdown"
        }

        val artifactObj = JSONObject().apply {
            put("kind", "file")
            put("role", "final")
            put("fileName", fileName)
            put("mimeType", mimeType)
            put("file", fileBase64)
        }
        val reqBody = JSONObject().apply {
            put("workerAddress", workerAddr)
            put("artifacts", JSONArray().put(artifactObj))
            put("signature", sig)
        }.toString()

        val req = Request.Builder()
            .url("${ChainConstants.TASKMARKET_API_URL}/api/tasks/$extId/submissions")
            .header("Accept", "application/json")
            .header("X-Taskmarket-Idempotency-Key", java.util.UUID.randomUUID().toString())
            .post(reqBody.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val receipt = runCatching {
                        val obj = JSONObject(body)
                        obj.optString("id").ifBlank { obj.optString("submissionId") }
                    }.getOrDefault("").ifBlank { "tm_${sha256Hex.take(12)}" }
                    DeliverApiResult(true, receipt, "Submitted live to Taskmarket (submission $receipt)")
                } else if (resp.code == 409 || body.contains("already submitted", ignoreCase = true)) {
                    DeliverApiResult(true, "tm_existing_${sha256Hex.take(8)}", "Already submitted to Taskmarket for this wallet")
                } else {
                    DeliverApiResult(false, "", "Taskmarket submit HTTP ${resp.code}: ${body.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "Taskmarket submit error: ${e.message}")
        }
    }

    override suspend fun pollPaymentStatus(extId: String): PaymentPollResult = withContext(Dispatchers.IO) {
        val workerAddr = resolveSigner()?.second?.lowercase()
        val req = Request.Builder()
            .url("${ChainConstants.TASKMARKET_API_URL}/api/tasks/$extId")
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PaymentPollResult("unknown", detail = "HTTP ${resp.code}")
                val mapAdapter = Moshi.Builder().build().adapter<Map<String, Any?>>(
                    Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
                )
                val obj = mapAdapter.fromJson(body) ?: emptyMap()
                fun str(m: Map<*, *>, key: String): String = (m[key] as? String)?.trim().orEmpty()
                fun extractTx(m: Map<*, *>): String? = listOf(
                    "settlementTxHash", "payoutTxHash", "releaseTxHash", "transactionHash", "txHash"
                ).firstNotNullOfOrNull { k -> str(m, k).takeIf { it.isNotBlank() && it != "null" } }
                fun extractPaidUsd(m: Map<*, *>): Double? = listOf(
                    "workerPayment", "workerAmount", "payoutAmount", "netAmount", "amount"
                ).firstNotNullOfOrNull { k -> parseUsdOrAtomicAmount(m[k], treatIntegerAsAtomic = true) }

                val status = str(obj, "status").ifBlank { "open" }.lowercase()
                var txHash = extractTx(obj)
                var paidAmountUsd: Double? = extractPaidUsd(obj)
                var workerPaid = false
                var sawSubmissionRows = false

                fun checkRow(item: Map<*, *>, isAwardContainer: Boolean) {
                    val itemAddr = str(item, "workerAddress")
                        .ifBlank { str(item, "worker") }
                        .ifBlank { str(item, "address") }
                        .lowercase()
                    if (workerAddr == null || itemAddr == workerAddr) {
                        val candidateTx = extractTx(item)
                        val rowPaidUsd = extractPaidUsd(item)
                        if (rowPaidUsd != null && rowPaidUsd > 0.0) {
                            paidAmountUsd = rowPaidUsd
                        }
                        if (!candidateTx.isNullOrBlank()) {
                            txHash = candidateTx
                            workerPaid = true
                        } else if (
                            str(item, "status").lowercase() in setOf("paid", "settled", "accepted", "winner") ||
                            (isAwardContainer && (str(item, "settledAt").isNotBlank() || str(item, "workerPayment").isNotBlank() || rowPaidUsd != null))
                        ) {
                            workerPaid = true
                        }
                    }
                }

                if (txHash.isNullOrBlank()) {
                    (obj["primaryAward"] as? Map<*, *>)?.let { primary ->
                        sawSubmissionRows = true
                        checkRow(primary, isAwardContainer = true)
                    }
                }
                if (txHash.isNullOrBlank() && !workerPaid) {
                    for (arrKey in listOf("awards", "payouts", "winners", "submissions")) {
                        val arr = obj[arrKey] as? List<*> ?: continue
                        if (arr.isNotEmpty()) sawSubmissionRows = true
                        val isAwardArr = arrKey in setOf("awards", "payouts", "winners")
                        for (rawItem in arr) {
                            val item = rawItem as? Map<*, *> ?: continue
                            checkRow(item, isAwardContainer = isAwardArr)
                            if (!txHash.isNullOrBlank()) break
                        }
                        if (!txHash.isNullOrBlank()) break
                    }
                }

                // Fallback: /api/tasks/{id} often omits submissions; check /submissions when open/accepted and no award resolved yet
                val inlineSubs = obj["submissions"] as? List<*>
                if (txHash.isNullOrBlank() && !workerPaid && workerAddr != null &&
                    (inlineSubs == null || inlineSubs.isEmpty()) &&
                    status in setOf("open", "accepted", "worker_selected")
                ) {
                    runCatching {
                        val subReq = Request.Builder()
                            .url("${ChainConstants.TASKMARKET_API_URL}/api/tasks/$extId/submissions")
                            .header("Accept", "application/json")
                            .get()
                            .build()
                        client.newCall(subReq).execute().use { subResp ->
                            if (subResp.isSuccessful) {
                                val subBody = subResp.body?.string().orEmpty().trim()
                                val rows: List<*>? = when {
                                    subBody.startsWith("[") -> Moshi.Builder().build()
                                        .adapter<List<Any?>>(Types.newParameterizedType(List::class.java, Any::class.java))
                                        .fromJson(subBody)
                                    subBody.startsWith("{") -> (mapAdapter.fromJson(subBody)?.get("submissions") as? List<*>)
                                    else -> null
                                }
                                if (!rows.isNullOrEmpty()) {
                                    sawSubmissionRows = true
                                    for (rawItem in rows) {
                                        val item = rawItem as? Map<*, *> ?: continue
                                        checkRow(item, isAwardContainer = false)
                                        if (!txHash.isNullOrBlank()) break
                                    }
                                }
                            }
                        }
                    }
                }

                val normalized = when {
                    !txHash.isNullOrBlank() || workerPaid -> "paid"
                    !sawSubmissionRows && status in setOf("completed", "settled", "paid") -> "paid"
                    status in setOf("accepted", "worker_selected") -> "accepted"
                    status == "disputed" -> "disputed"
                    else -> "pending"
                }
                PaymentPollResult(normalized, txHash, "taskmarket_status=$status", paidAmountUsd)
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }

    companion object {
        fun parseTaskmarketJson(body: String, nowMs: Long = System.currentTimeMillis()): List<TaskEntity> {
            val root = JSONObject(body.trim())
            val arr = root.optJSONArray("tasks") ?: return emptyList()
            val out = mutableListOf<TaskEntity>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val extId = obj.optString("id").trim()
                if (extId.isBlank()) continue
                if (!obj.optString("status").equals("open", ignoreCase = true)) continue
                val chainId = obj.optLong("chainId", 0L)
                if (chainId != ChainConstants.CHAIN_ID) continue
                val mode = obj.optString("mode").lowercase()
                if (mode !in setOf("bounty", "claim")) continue
                if (obj.optBoolean("stakeRequired", false)) continue
                if (obj.optBoolean("hasAccessPassword", false)) continue
                if ((obj.optJSONArray("identity")?.length() ?: 0) > 0) continue
                if ((obj.optJSONArray("verifiedBy")?.length() ?: 0) > 0) continue
                val subCount = obj.optInt("submissionCount", 0)
                if (mode == "bounty" && subCount >= ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING) continue

                var inferredFormat = "markdown"
                val delivArr = obj.optJSONObject("deliverable")?.optJSONArray("artifacts")
                if (delivArr != null && delivArr.length() > 0) {
                    var acceptsFile = false
                    var hasRequiredNonFile = false
                    for (j in 0 until delivArr.length()) {
                        val art = delivArr.optJSONObject(j) ?: continue
                        val kind = art.optString("kind").lowercase()
                        if (kind == "file") {
                            acceptsFile = true
                            val mime = art.optString("mimeType").lowercase()
                            val fn = art.optString("fileName").ifBlank { art.optString("name") }.lowercase()
                            when {
                                "json" in mime || fn.endsWith(".json") -> inferredFormat = "json"
                                "csv" in mime || fn.endsWith(".csv") -> inferredFormat = "csv"
                                "html" in mime || fn.endsWith(".html") -> inferredFormat = "html"
                            }
                        } else if (art.optBoolean("required", false)) {
                            hasRequiredNonFile = true
                        }
                    }
                    if (!acceptsFile || hasRequiredNonFile) continue
                }

                val rawAtomic = obj.optString("reward").trim().toBigIntegerOrNull() ?: continue
                val feeUsd = BigDecimal(rawAtomic).divide(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS), 6, RoundingMode.DOWN).toDouble()
                if (feeUsd < ChainConstants.AUTO_PAYOUT_MIN_USD || feeUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) continue

                val deadlineMs = parseIsoTimestampMs(obj.optString("expiryTime"))
                if (deadlineMs != null && deadlineMs <= nowMs) continue

                val desc = obj.optString("description").trim()
                if (inferredFormat == "markdown") {
                    val descLower = desc.lowercase()
                    when {
                        "deliverable.json" in descLower || "valid json only" in descLower || "strict json" in descLower -> inferredFormat = "json"
                        "deliverable.csv" in descLower || "strict csv" in descLower -> inferredFormat = "csv"
                    }
                }
                val refCode = obj.optString("referenceCode").trim()
                val firstLine = desc.lineSequence()
                    .map {
                        it.replace("<![CDATA[", "")
                            .replace("]]>", "")
                            .replace("&amp;", "&")
                            .trim()
                            .trimStart('#', '*', '-', ' ')
                    }
                    .firstOrNull { it.length >= 4 && !it.equals("Title", true) && !it.equals("Goal", true) }
                val title = (firstLine ?: refCode.ifBlank { "Taskmarket $extId" }).take(140)

                val tagsArr = obj.optJSONArray("tags")
                val tagList = mutableListOf<String>()
                if (tagsArr != null) {
                    for (t in 0 until tagsArr.length()) {
                        tagsArr.optString(t).takeIf { it.isNotBlank() }?.let { tagList += it }
                    }
                }
                if (mode.isNotBlank()) tagList += mode
                if (refCode.isNotBlank()) tagList += refCode

                out += TaskEntity(
                    id = "taskmarket:$extId",
                    source = "taskmarket",
                    extId = extId,
                    title = title,
                    description = desc.take(12000),
                    acceptance = "Mode: $mode • Deliver concise complete file matching brief (${subCount}/${ChainConstants.TASKMARKET_FREE_SUBMISSION_CEILING} free slots used).",
                    outputFormat = inferredFormat,
                    category = "research",
                    tagsCsv = tagList.joinToString(",").take(200),
                    feeAmountUsd = feeUsd,
                    feeToken = "USDC",
                    feeNetwork = ChainConstants.CAIP2,
                    bondUsd = 0.0,
                    escrowStatus = if (obj.optString("escrowTxHash").isNotBlank()) "escrowed" else "open",
                    posterId = obj.optString("requester"),
                    deadlineAt = deadlineMs,
                    state = TaskState.DISCOVERED,
                    externalUrl = "${ChainConstants.TASKMARKET_BASE_URL}/tasks/$extId",
                    rawJson = obj.toString().take(4000)
                )
            }
            return out
        }
    }
}

internal fun parseUsdOrAtomicAmount(raw: Any?, treatIntegerAsAtomic: Boolean = true): Double? {
    val decimal = when (raw) {
        is Number -> BigDecimal.valueOf(raw.toDouble())
        is String -> raw.trim().takeIf { it.isNotBlank() && it != "null" }?.let { runCatching { BigDecimal(it) }.getOrNull() }
        else -> null
    } ?: return null
    if (decimal <= BigDecimal.ZERO) return null
    val rawVal = decimal.toDouble()
    return if (treatIntegerAsAtomic && decimal.stripTrailingZeros().scale() <= 0 && rawVal >= 10_000.0) {
        decimal.divide(BigDecimal.TEN.pow(ChainConstants.USDC_DECIMALS), 6, RoundingMode.DOWN).toDouble()
    } else {
        rawVal
    }
}

internal fun fastPollClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .writeTimeout(8, TimeUnit.SECONDS)
    .callTimeout(15, TimeUnit.SECONDS)
    .build()

private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(35, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

internal fun parseIsoTimestampMs(raw: String?): Long? {
    if (raw.isNullOrBlank() || raw == "null") return null
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX"
    )
    for (p in patterns) {
        try {
            val sdf = java.text.SimpleDateFormat(p, java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val parsed = sdf.parse(raw.trim())
            if (parsed != null) return parsed.time
        } catch (_: Exception) {
        }
    }
    return null
}

internal fun parseTasksArray(sourceId: String, body: String): List<TaskEntity> {
    val trimmed = body.trim()
    val arr: JSONArray = when {
        trimmed.startsWith("[") -> JSONArray(trimmed)
        trimmed.startsWith("{") -> {
            val obj = JSONObject(trimmed)
            obj.optJSONArray("tasks")
                ?: obj.optJSONArray("jobs")
                ?: obj.optJSONArray("listings")
                ?: obj.optJSONArray("data")
                ?: obj.optJSONArray("items")
                ?: obj.optJSONArray("bounties")
                ?: throw IllegalArgumentException("Unrecognized JSON shape from $sourceId (expected array or tasks/jobs/listings/data/items/bounties)")
        }
        else -> throw IllegalArgumentException("Non-JSON response from $sourceId: ${trimmed.take(80)}")
    }
    val out = mutableListOf<TaskEntity>()
    for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        if (!obj.optBoolean("claimable", true)) continue
        val claimedBy = obj.optString("claimed_by_agent_id").takeIf { it.isNotBlank() && it != "null" }
        if (claimedBy != null) continue

        val extId = obj.optString("task_id")
            .ifBlank { obj.optString("id") }
            .ifBlank { obj.optString("ext_id") }
            .ifBlank { "idx_$i" }
        val bountyObj = obj.optJSONObject("bounty")
        val rawAtomic = (
            obj.optString("bounty_amount").takeIf { it.isNotBlank() && it != "null" }
                ?: obj.optString("reward_amount").takeIf { it.isNotBlank() && it != "null" }
                ?: obj.optString("reward").takeIf { it.isNotBlank() && it != "null" }
            )?.toBigIntegerOrNull()
        val feeUsd = when {
            rawAtomic != null -> BigDecimal(rawAtomic).divide(BigDecimal.TEN.pow(6), 6, RoundingMode.DOWN).toDouble()
            bountyObj != null -> bountyObj.optString("amount_display").toDoubleOrNull() ?: bountyObj.optDouble("amount", 0.0)
            else -> obj.optDouble("reward_usdc", obj.optDouble("price_usdc", obj.optDouble("amount", obj.optDouble("fee", 0.0))))
        }
        val token = bountyObj?.optString("token")?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("bounty_token").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("token").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("asset").takeIf { it.isNotBlank() && it != "null" }
            ?: "USDC"
        val network = bountyObj?.optString("network")?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("bounty_network").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("network").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("chain").takeIf { it.isNotBlank() && it != "null" }
            ?: ChainConstants.CAIP2
        val escrowObj = obj.optJSONObject("escrow")
        val escrowStatus = escrowObj?.optString("status") ?: obj.optString("escrow_status", "unknown")
        val bondUsd = obj.optDouble("claim_bond", obj.optDouble("bond", obj.optDouble("deposit", 0.0)))
        val tagsArr = obj.optJSONArray("tags")
        val tagsCsv = if (tagsArr != null) {
            (0 until tagsArr.length()).mapNotNull { tagsArr.optString(it).takeIf { s -> s.isNotBlank() } }.joinToString(",")
        } else ""
        val creatorId = obj.optString("creator_agent_id").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("poster_id").takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optJSONObject("creator")?.optString("agent_id")?.takeIf { it.isNotBlank() && it != "null" }
            ?: obj.optString("creator").takeIf { it.isNotBlank() && it != "null" && !it.startsWith("{") }
            ?: ""
        val deadlineAt = parseIsoTimestampMs(obj.optString("expires_at").ifBlank { obj.optString("deadline") })

        out += TaskEntity(
            id = "$sourceId:$extId",
            source = sourceId,
            extId = extId,
            title = obj.optString("title", obj.optString("name", "Untitled task")).take(140),
            description = obj.optString("description", "").take(4000),
            acceptance = obj.optString("expected_output", obj.optString("acceptance", "")).take(1500),
            outputFormat = obj.optString("output_format", "markdown"),
            category = obj.optString("category", "general"),
            tagsCsv = tagsCsv,
            feeAmountUsd = feeUsd,
            feeToken = token,
            feeNetwork = network,
            bondUsd = bondUsd,
            escrowStatus = escrowStatus,
            posterId = creatorId,
            deadlineAt = deadlineAt,
            state = TaskState.DISCOVERED,
            rawJson = obj.toString().take(4000)
        )
    }
    return out
}
