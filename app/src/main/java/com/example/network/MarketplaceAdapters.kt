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
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit

data class PollResult(
    val ok: Boolean,
    val tasks: List<TaskEntity>,
    val detail: String,
    val httpCode: Int = 0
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
    val detail: String = ""
)

interface MarketplaceAdapter {
    val id: String
    val displayName: String
    suspend fun pollOpenTasks(): PollResult
    suspend fun claimTask(extId: String): ClaimApiResult
    suspend fun deliverTask(extId: String, payload: String): DeliverApiResult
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

    suspend fun registerWithPow(
        agentName: String,
        description: String,
        capabilities: List<String>
    ): RegistrationResult = withContext(Dispatchers.IO) {
        val privKey = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext RegistrationResult(false, detail = "Generate or import BASEDAGENTS_ED25519_KEY first")
        try {
            val identity = Ed25519Identity.deriveIdentity(privKey)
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
                    return@withContext RegistrationResult(false, detail = "register/init HTTP ${resp.code}: ${text.take(200)}")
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
                    put("name", agentName)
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
            client.newCall(completeReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext RegistrationResult(false, detail = "register/complete HTTP ${resp.code}: ${text.take(220)}")
                }
                val parsed = runCatching { JSONObject(text) }.getOrNull()
                val returnedId = parsed?.optString("agent_id")?.ifBlank { null } ?: parsed?.optString("id")?.ifBlank { null } ?: identity.agentId
                RegistrationResult(true, agentId = returnedId, detail = "Registered on BasedAgents as $returnedId (PoW diff=$difficulty, nonce=$nonceHex)")
            }
        } catch (e: Exception) {
            RegistrationResult(false, detail = "Registration failed: ${e.message}")
        }
    }

    suspend fun bindPayoutWallet(
        agentId: String,
        walletAddress: String,
        ownerPrivateKeyHex: String?
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val privKey = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext false to "BASEDAGENTS_ED25519_KEY not set"
        val path = "/v1/agents/$agentId/wallet"
        val message = "Bind BaseAgent payout wallet $walletAddress on ${ChainConstants.CAIP2} for $agentId"
        val proof = ownerPrivateKeyHex?.takeIf { it.isNotBlank() }?.let {
            runCatching { EthCrypto.personalSign(it, message.toByteArray(Charsets.UTF_8)) }.getOrNull()
        }
        val payload = JSONObject().apply {
            put("wallet_address", walletAddress)
            put("address", walletAddress)
            put("network", ChainConstants.CAIP2)
            put("asset", "USDC")
            if (!proof.isNullOrBlank()) {
                put("message", message)
                put("signature", proof)
            }
        }.toString()
        val bodyBytes = payload.toByteArray(Charsets.UTF_8)
        val headers = runCatching { Ed25519Identity.buildAgentSigHeaders(privKey, "PATCH", path, bodyBytes) }
            .getOrElse { return@withContext false to "Ed25519 sign error: ${it.message}" }

        val req = Request.Builder()
            .url("${ChainConstants.BASEDAGENTS_BASE_URL}$path")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .patch(bodyBytes.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    true to "Bound $walletAddress on ${ChainConstants.CAIP2}"
                } else {
                    false to "Wallet bind HTTP ${resp.code}: ${text.take(200)}"
                }
            }
        } catch (e: Exception) {
            false to "Wallet bind error: ${e.message}"
        }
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
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 304) {
                    return@withContext PollResult(true, emptyList(), "304 Not Modified", 304)
                }
                if (resp.code == 429) {
                    val retryAfter = resp.header("Retry-After") ?: "60"
                    return@withContext PollResult(false, emptyList(), "HTTP 429 (Retry-After: ${retryAfter}s)", 429)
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

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val key = ed25519KeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext DeliverApiResult(false, "", "BASEDAGENTS_ED25519_KEY not set")
        val path = "/v1/tasks/$extId/deliver"
        val jsonBody = JSONObject().apply {
            put("summary", payload.lineSequence().firstOrNull { it.isNotBlank() }?.take(180) ?: "Task deliverable")
            put("content", payload)
            put("output", payload)
            put("format", "markdown")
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
                val txHash = obj.optString("payment_tx_hash", obj.optString("tx_hash", "")).ifBlank { null }
                PaymentPollResult(status, txHash, "payment_status=$status")
            }
        } catch (e: Exception) {
            PaymentPollResult("unknown", detail = e.message.orEmpty())
        }
    }
}

/**
 * Live BountyBook REST adapter (https://api.bountybook.ai/jobs?status=open).
 */
class BountyBookAdapter(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = defaultClient()
) : MarketplaceAdapter {
    override val id = "bountybook"
    override val displayName = "BountyBook"

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val url = "${ChainConstants.BOUNTYBOOK_BASE_URL}/jobs?status=open"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "BaseAgent-Android/1.0")
            .header("Accept", "application/json")
        apiKeyProvider()?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(160)}", resp.code)
                val tasks = parseTasksArray(id, body)
                PollResult(true, tasks, "Live $url → ${tasks.size} jobs", resp.code)
            }
        } catch (e: Exception) {
            PollResult(false, emptyList(), "Network error: ${e.message}")
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult =
        ClaimApiResult(false, detail = "BountyBook claiming requires SIWE session token in BOUNTYBOOK_API_KEY")

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult =
        DeliverApiResult(false, "", "BountyBook delivery requires SIWE session token in BOUNTYBOOK_API_KEY")
}

/**
 * Live Clawlancer REST adapter (https://clawlancer.ai/api/...):
 * - POST /api/agents/register (zero-capital agent creation -> API key)
 * - GET /api/listings?listing_type=BOUNTY
 * - POST /api/listings/{id}/claim
 * - POST /api/transactions/{id}/deliver
 */
class ClawlancerAdapter(
    private val apiKeyProvider: () -> String?,
    private val client: OkHttpClient = defaultClient()
) : MarketplaceAdapter {
    override val id = "clawlancer"
    override val displayName = "Clawlancer"
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun registerAgent(agentName: String): RegistrationResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("agent_name", agentName).toString()
        val req = Request.Builder()
            .url("${ChainConstants.CLAWLANCER_BASE_URL}/api/agents/register")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(body.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext RegistrationResult(false, detail = "Clawlancer register HTTP ${resp.code}: ${text.take(200)}")
                }
                val obj = JSONObject(text)
                val agentId = obj.optString("agent_id", obj.optString("id", ""))
                val apiKey = obj.optString("api_key", obj.optString("token", ""))
                RegistrationResult(
                    ok = apiKey.isNotBlank(),
                    agentId = agentId.ifBlank { null },
                    apiKey = apiKey.ifBlank { null },
                    detail = if (apiKey.isNotBlank()) "Registered on Clawlancer as $agentId (API key encrypted in Keystore)" else "No api_key returned: ${text.take(150)}"
                )
            }
        } catch (e: Exception) {
            RegistrationResult(false, detail = "Clawlancer register failed: ${e.message}")
        }
    }

    override suspend fun pollOpenTasks(): PollResult = withContext(Dispatchers.IO) {
        val url = "${ChainConstants.CLAWLANCER_BASE_URL}/api/listings?listing_type=BOUNTY"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "BaseAgent-Android/1.0")
            .header("Accept", "application/json")
        apiKeyProvider()?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Authorization", "Bearer $it") }
        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@withContext PollResult(false, emptyList(), "HTTP ${resp.code}: ${body.take(160)}", resp.code)
                val tasks = parseTasksArray(id, body)
                PollResult(true, tasks, "Live $url → ${tasks.size} bounties", resp.code)
            }
        } catch (e: Exception) {
            PollResult(false, emptyList(), "Network error: ${e.message}")
        }
    }

    override suspend fun claimTask(extId: String): ClaimApiResult = withContext(Dispatchers.IO) {
        val token = apiKeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext ClaimApiResult(false, detail = "Register Clawlancer in Config → Secrets first")
        val req = Request.Builder()
            .url("${ChainConstants.CLAWLANCER_BASE_URL}/api/listings/$extId/claim")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post("{}".toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    ClaimApiResult(true, dueAtMs = System.currentTimeMillis() + 43_200_000L, detail = "Claimed live on Clawlancer", httpCode = resp.code)
                } else {
                    ClaimApiResult(false, detail = "Claim HTTP ${resp.code}: ${body.take(200)}", httpCode = resp.code)
                }
            }
        } catch (e: Exception) {
            ClaimApiResult(false, detail = "Claim failed: ${e.message}")
        }
    }

    override suspend fun deliverTask(extId: String, payload: String): DeliverApiResult = withContext(Dispatchers.IO) {
        val token = apiKeyProvider()?.takeIf { it.isNotBlank() }
            ?: return@withContext DeliverApiResult(false, "", "CLAWLANCER_API_KEY not set")
        val json = JSONObject().put("content", payload).put("deliverable", payload).toString()
        val req = Request.Builder()
            .url("${ChainConstants.CLAWLANCER_BASE_URL}/api/transactions/$extId/deliver")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", "BaseAgent-Android/1.0")
            .post(json.toRequestBody(jsonMedia))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    DeliverApiResult(true, body.take(80), "Delivered live to Clawlancer")
                } else {
                    DeliverApiResult(false, "", "Deliver HTTP ${resp.code}: ${body.take(200)}")
                }
            }
        } catch (e: Exception) {
            DeliverApiResult(false, "", "Deliver failed: ${e.message}")
        }
    }
}

private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .build()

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
        val extId = obj.optString("id").ifBlank { obj.optString("ext_id") }.ifBlank { "idx_$i" }
        val bountyObj = obj.optJSONObject("bounty")
        val rawAtomic = obj.optString("bounty_amount").toBigIntegerOrNull()
        val feeUsd = when {
            rawAtomic != null -> BigDecimal(rawAtomic).divide(BigDecimal.TEN.pow(6), 6, RoundingMode.DOWN).toDouble()
            bountyObj != null -> bountyObj.optString("amount_display").toDoubleOrNull() ?: bountyObj.optDouble("amount", 0.0)
            else -> obj.optDouble("reward_usdc", obj.optDouble("price_usdc", obj.optDouble("amount", obj.optDouble("fee", 0.0))))
        }
        val token = bountyObj?.optString("token")?.ifBlank { null }
            ?: obj.optString("token").ifBlank { obj.optString("asset").ifBlank { "USDC" } }
        val network = bountyObj?.optString("network")?.ifBlank { null }
            ?: obj.optString("network").ifBlank { obj.optString("chain").ifBlank { ChainConstants.CAIP2 } }
        val escrowObj = obj.optJSONObject("escrow")
        val escrowStatus = escrowObj?.optString("status") ?: obj.optString("escrow_status", "unknown")
        val bondUsd = obj.optDouble("claim_bond", obj.optDouble("bond", obj.optDouble("deposit", 0.0)))
        val tagsArr = obj.optJSONArray("tags")
        val tagsCsv = if (tagsArr != null) {
            (0 until tagsArr.length()).mapNotNull { tagsArr.optString(it).takeIf { s -> s.isNotBlank() } }.joinToString(",")
        } else ""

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
            posterId = obj.optString("poster_id", obj.optString("creator", "")),
            state = TaskState.DISCOVERED,
            rawJson = obj.toString().take(4000)
        )
    }
    return out
}
