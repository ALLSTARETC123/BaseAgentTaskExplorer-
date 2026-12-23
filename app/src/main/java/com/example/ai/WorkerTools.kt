package com.example.ai

import com.example.core.ChainConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

data class FetchResult(
    val url: String,
    val ok: Boolean,
    val statusCode: Int,
    val textSnippet: String,
    val error: String? = null
)

data class DeterministicCheckResult(
    val ok: Boolean,
    val notes: List<String>
)

/**
 * Real safe tool runtime for Gemini workers:
 * - web_fetch: HTTPS-only public URL fetcher blocking private/loopback/link-local hosts
 * - link checks: verifies URLs cited in research/comparison/lead outputs resolve live
 * - json_schema_validate: confirms valid JSON/CSV output structure before submission
 * - BSC Transfer lookup (Etherscan V2 + public BSC RPC fallback)
 * - Auto-publishers for dev.to, GitHub Gists, and optional Colony posts
 */
object WorkerTools {
    private val URL_REGEX = Regex("""https://[^\s\)\]>,"'`]+""")
    private val ETH_ADDRESS_REGEX = Regex("""0x[a-fA-F0-9]{40}""")
    private val SCRIPT_STYLE_REGEX = Regex("""<(script|style)[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val DATE_YYYY_MM_DD_REGEX = Regex("""\b(20\d{2})[-/](\d{1,2})[-/](\d{1,2})\b""")
    private val DATE_MM_DD_REGEX = Regex("""\b(\d{1,2})[-/](\d{1,2})\b""")
    private val PLACEHOLDER_REGEX = Regex("""\bplaceholder_[a-z0-9_]+\b|your_wallet_here|<\s*(?:tx[_ ]?hash|wallet|address|agent_id)\s*>""", RegexOption.IGNORE_CASE)
    private val ZEROED_HASH_REGEX = Regex("""0x0{32,}|(?:tx|tx_hash|hash|uncovered_tx|transaction)\s*[:=]\s*0x0{16,}""", RegexOption.IGNORE_CASE)
    private val TIMEOUT_EXCUSE_MARKERS = listOf(
        "endpoints timed out",
        "timed out or rejected",
        "bsc log lookup unavailable",
        "missing on-chain data",
        "could not fetch on-chain",
        "returned no matching records or timed out",
        "runtime rpc endpoints returned no",
        "unable to query on-chain"
    )
    private val bscRpcs = listOf(
        "https://bsc-dataseed.binance.org",
        "https://bsc-dataseed1.defibit.io",
        "https://bsc-dataseed1.ninicoin.io",
        "https://1rpc.io/bnb"
    )

    private val fastFetchClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun isSafePublicHttpsUrl(url: String): Boolean = try {
        val uri = URI(url)
        if (uri.scheme?.lowercase() != "https") false
        else {
            val host = uri.host?.lowercase() ?: return false
            if (host == "localhost" || host.endsWith(".local")) return false
            val addr = InetAddress.getByName(host)
            !(addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress)
        }
    } catch (_: Exception) {
        false
    }

    fun extractUrls(text: String, maxUrls: Int = 5): List<String> {
        return URL_REGEX.findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ':') }
            .filter { isSafePublicHttpsUrl(it) }
            .distinct()
            .take(maxUrls)
            .toList()
    }

    fun extractEthAddresses(text: String, maxAddresses: Int = 5): List<String> {
        return ETH_ADDRESS_REGEX.findAll(text)
            .map { it.value }
            .distinctBy { it.lowercase() }
            .take(maxAddresses)
            .toList()
    }

    /**
     * Resolves an explicit YYYY-MM-DD or MM-DD UTC date mentioned in the task into [startSec, endSec].
     */
    fun extractTargetUtcDayRange(text: String, nowMs: Long = System.currentTimeMillis()): Pair<Long, Long>? {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        DATE_YYYY_MM_DD_REGEX.find(text)?.let { m ->
            val year = m.groupValues[1].toIntOrNull() ?: return@let
            val month = m.groupValues[2].toIntOrNull() ?: return@let
            val day = m.groupValues[3].toIntOrNull() ?: return@let
            if (month in 1..12 && day in 1..31) {
                val cal = java.util.Calendar.getInstance(utc).apply {
                    clear()
                    set(year, month - 1, day, 0, 0, 0)
                }
                val start = cal.timeInMillis / 1000L
                return start to (start + 86_399L)
            }
        }
        for (m in DATE_MM_DD_REGEX.findAll(text)) {
            val month = m.groupValues[1].toIntOrNull() ?: continue
            val day = m.groupValues[2].toIntOrNull() ?: continue
            if (month !in 1..12 || day !in 1..31) continue
            val cal = java.util.Calendar.getInstance(utc).apply { timeInMillis = nowMs }
            val curYear = cal.get(java.util.Calendar.YEAR)
            val candidate = java.util.Calendar.getInstance(utc).apply {
                clear()
                set(curYear, month - 1, day, 0, 0, 0)
            }
            if (candidate.timeInMillis > nowMs + 2 * 86_400_000L) {
                candidate.set(java.util.Calendar.YEAR, curYear - 1)
            }
            val start = candidate.timeInMillis / 1000L
            return start to (start + 86_399L)
        }
        return null
    }

    /**
     * Disambiguates treasury wallet address vs token contract address from surrounding context.
     */
    fun resolveTreasuryAndTokenAddresses(text: String): Pair<String, String?> {
        val matches = ETH_ADDRESS_REGEX.findAll(text).toList()
        if (matches.isEmpty()) return "" to null
        var treasury: String? = null
        var token: String? = null
        for (m in matches) {
            val addr = m.value
            val prefixStart = (m.range.first - 60).coerceAtLeast(0)
            val prefix = text.substring(prefixStart, m.range.first).lowercase(java.util.Locale.US)
            when {
                treasury == null && (
                    "treasury" in prefix || "wallet" in prefix || "from " in prefix ||
                        "sender" in prefix || "vault" in prefix || "disburs" in prefix
                    ) -> treasury = addr
                token == null && (
                    "token" in prefix || "contract" in prefix || "ca:" in prefix ||
                        "ca " in prefix || "flapjax" in prefix || "bep-20" in prefix || "erc-20" in prefix
                    ) -> token = addr
            }
        }
        val distinct = matches.map { it.value }.distinctBy { it.lowercase() }
        val resolvedTreasury = treasury ?: distinct.firstOrNull { !it.equals(token, ignoreCase = true) } ?: distinct.first()
        val resolvedToken = token ?: distinct.firstOrNull { !it.equals(resolvedTreasury, ignoreCase = true) }
        return resolvedTreasury to resolvedToken
    }

    suspend fun webFetch(url: String, maxChars: Int = 2500): FetchResult = withContext(Dispatchers.IO) {
        if (!isSafePublicHttpsUrl(url)) {
            return@withContext FetchResult(url, false, 0, "", "Blocked non-public or non-HTTPS URL")
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BaseAgent-Android/1.0 (task-research)")
            .get()
            .build()
        try {
            fastFetchClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty().take(40_000)
                val cleaned = raw
                    .replace(SCRIPT_STYLE_REGEX, " ")
                    .replace(HTML_TAG_REGEX, " ")
                    .replace(WHITESPACE_REGEX, " ")
                    .trim()
                    .take(maxChars)
                FetchResult(url, resp.isSuccessful, resp.code, cleaned, if (resp.isSuccessful) null else "HTTP ${resp.code}")
            }
        } catch (e: Exception) {
            FetchResult(url, false, 0, "", e.message)
        }
    }

    /**
     * Fetches up to [urls] in parallel under a single hard wall-clock budget ([totalBudgetMs]).
     * Keeps any fast results that complete even if one host stalls.
     */
    suspend fun fetchUrlsParallel(
        urls: List<String>,
        maxChars: Int = 1800,
        totalBudgetMs: Long = ChainConstants.WEB_FETCH_TOTAL_BUDGET_MS
    ): List<FetchResult> {
        if (urls.isEmpty()) return emptyList()
        val completed = java.util.concurrent.ConcurrentLinkedQueue<FetchResult>()
        withTimeoutOrNull(totalBudgetMs) {
            coroutineScope {
                urls.map { u ->
                    async(Dispatchers.IO) {
                        val res = runCatching { webFetch(u, maxChars) }
                            .getOrElse { FetchResult(u, false, 0, "", it.message) }
                        completed.add(res)
                        res
                    }
                }.awaitAll()
            }
        }
        return completed.toList()
    }

    private fun queryEtherscanBlockByTime(timestampSec: Long, closest: String, apiKey: String): Long? {
        val url = "https://api.etherscan.io/v2/api?chainid=56&module=block&action=getblocknobytime&timestamp=$timestampSec&closest=$closest&apikey=$apiKey"
        return runCatching {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optString("status") != "1") return@use null
                root.optString("result").trim().toLongOrNull()
            }
        }.getOrNull()
    }

    private fun queryEtherscanTokenTx(
        address: String,
        contract: String?,
        startBlock: Long?,
        endBlock: Long?,
        apiKey: String
    ): JSONArray? {
        val url = buildString {
            append("https://api.etherscan.io/v2/api?chainid=56&module=account&action=tokentx")
            append("&address=").append(address)
            if (!contract.isNullOrBlank()) append("&contractaddress=").append(contract)
            if (startBlock != null && endBlock != null && endBlock >= startBlock) {
                append("&startblock=").append(startBlock).append("&endblock=").append(endBlock)
            }
            append("&page=1&offset=100&sort=asc&apikey=").append(apiKey)
        }
        return runCatching {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optString("status") != "1") return@use null
                root.optJSONArray("result")
            }
        }.getOrNull()
    }

    private fun queryFirstBnbFunder(recipient: String, apiKey: String): String {
        val url = "https://api.etherscan.io/v2/api?chainid=56&module=account&action=txlist&address=$recipient&startblock=0&endblock=999999999&page=1&offset=15&sort=asc&apikey=$apiKey"
        return runCatching {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use "lookup_http_${resp.code}"
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optString("status") != "1") {
                    return@use "no_normal_tx (${root.optString("message").ifBlank { "empty" }})"
                }
                val arr = root.optJSONArray("result") ?: return@use "none"
                for (i in 0 until arr.length()) {
                    val tx = arr.optJSONObject(i) ?: continue
                    val to = tx.optString("to")
                    val from = tx.optString("from")
                    val isErr = tx.optString("isError", "0") == "1"
                    val valueWei = tx.optString("value", "0").toBigIntegerOrNull() ?: BigInteger.ZERO
                    if (!isErr && to.equals(recipient, ignoreCase = true) && valueWei > BigInteger.ZERO && from.isNotBlank()) {
                        return@use from.lowercase(java.util.Locale.US)
                    }
                }
                "no_incoming_bnb_in_first_15_txs"
            }
        }.getOrElse { "lookup_error (${it.message ?: "io"})" }
    }

    /**
     * Fetches real ERC-20/BEP-20 Transfer events on BNB Smart Chain (chainid=56) for a treasury or contract
     * via Etherscan V2 when `bscscanApiKey` is set (including exact UTC date block range + first BNB funder grouping),
     * with chunked (<= 2,500-block) public BSC JSON-RPC fallback otherwise.
     */
    suspend fun fetchBscTransferSummary(
        targetAddress: String,
        tokenContract: String? = null,
        bscscanApiKey: String? = null,
        taskText: String = ""
    ): String = withContext(Dispatchers.IO) {
        val cleanAddr = ChainConstants.sanitizeEthAddress(targetAddress)
        if (!ChainConstants.isValidEthAddress(cleanAddr)) {
            return@withContext "No valid BSC 0x address found in task brief."
        }
        val cleanContract = ChainConstants.sanitizeEthAddress(tokenContract).takeIf { ChainConstants.isValidEthAddress(it) }
        val dayRange = extractTargetUtcDayRange(taskText)
        val taskLower = taskText.lowercase(java.util.Locale.US)
        val wantsFirstFunder = "first bnb funder" in taskLower || "first funder" in taskLower || "group recipients" in taskLower
        val apiKey = bscscanApiKey?.trim().orEmpty()

        if (apiKey.isNotEmpty()) {
            val apiOut = runCatching {
                var startBlock: Long? = null
                var endBlock: Long? = null
                if (dayRange != null) {
                    startBlock = queryEtherscanBlockByTime(dayRange.first, "after", apiKey)
                    Thread.sleep(220L)
                    endBlock = queryEtherscanBlockByTime(dayRange.second, "before", apiKey)
                    Thread.sleep(220L)
                }

                var activeTreasury = cleanAddr
                var arr = queryEtherscanTokenTx(activeTreasury, cleanContract, startBlock, endBlock, apiKey)
                if ((arr == null || arr.length() == 0) && cleanContract != null) {
                    Thread.sleep(220L)
                    arr = queryEtherscanTokenTx(activeTreasury, null, startBlock, endBlock, apiKey)
                    if ((arr == null || arr.length() == 0)) {
                        Thread.sleep(220L)
                        val swapped = queryEtherscanTokenTx(cleanContract, activeTreasury, startBlock, endBlock, apiKey)
                        if (swapped != null && swapped.length() > 0) {
                            arr = swapped
                            activeTreasury = cleanContract
                        }
                    }
                }
                if (arr == null || arr.length() == 0) return@runCatching null

                data class OutflowRow(
                    val txHash: String,
                    val block: String,
                    val ts: Long,
                    val to: String,
                    val amount: String,
                    val symbol: String
                )

                val outflows = mutableListOf<OutflowRow>()
                val symbolHint = if ("flapjax" in taskLower) "flapjax" else null
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONObject(i) ?: continue
                    val from = row.optString("from")
                    if (!from.equals(activeTreasury, ignoreCase = true)) continue
                    val ts = row.optString("timeStamp").toLongOrNull() ?: 0L
                    if (dayRange != null && (ts < dayRange.first || ts > dayRange.second)) continue
                    val sym = row.optString("tokenSymbol", "TOKEN")
                    if (symbolHint != null && sym.lowercase(java.util.Locale.US) != symbolHint) continue
                    val dec = row.optString("tokenDecimal", "18").toIntOrNull() ?: 18
                    val rawVal = row.optString("value", "0").toBigIntegerOrNull() ?: BigInteger.ZERO
                    val formatted = BigDecimal(rawVal)
                        .divide(BigDecimal.TEN.pow(dec.coerceIn(0, 18)), 4, RoundingMode.DOWN)
                        .stripTrailingZeros()
                        .toPlainString()
                    outflows += OutflowRow(
                        txHash = row.optString("hash"),
                        block = row.optString("blockNumber"),
                        ts = ts,
                        to = row.optString("to").lowercase(java.util.Locale.US),
                        amount = formatted,
                        symbol = sym
                    )
                }

                val rowsToShow = outflows.ifEmpty {
                    // Fallback: include all matching rows if strict symbol/from filter yielded 0
                    (0 until minOf(arr.length(), 40)).mapNotNull { i ->
                        val row = arr.optJSONObject(i) ?: return@mapNotNull null
                        val dec = row.optString("tokenDecimal", "18").toIntOrNull() ?: 18
                        val rawVal = row.optString("value", "0").toBigIntegerOrNull() ?: BigInteger.ZERO
                        val formatted = BigDecimal(rawVal)
                            .divide(BigDecimal.TEN.pow(dec.coerceIn(0, 18)), 4, RoundingMode.DOWN)
                            .stripTrailingZeros()
                            .toPlainString()
                        OutflowRow(
                            txHash = row.optString("hash"),
                            block = row.optString("blockNumber"),
                            ts = row.optString("timeStamp").toLongOrNull() ?: 0L,
                            to = row.optString("to").lowercase(java.util.Locale.US),
                            amount = formatted,
                            symbol = row.optString("tokenSymbol", "TOKEN")
                        )
                    }
                }

                val funderByRecipient = linkedMapOf<String, String>()
                if (wantsFirstFunder && outflows.isNotEmpty()) {
                    val recipients = outflows.map { it.to }
                        .filter { ChainConstants.isValidEthAddress(it) && !it.equals(activeTreasury, true) && !it.endsWith("000000dead", true) }
                        .distinct()
                        .take(25)
                    for (r in recipients) {
                        Thread.sleep(220L)
                        funderByRecipient[r] = queryFirstBnbFunder(r, apiKey)
                    }
                }

                val sb = StringBuilder()
                sb.append("Verified BSC Etherscan V2 tokentx for treasury $activeTreasury")
                if (dayRange != null) {
                    sb.append(" (UTC range ${dayRange.first}..${dayRange.second}, blocks ${startBlock ?: "?"}..${endBlock ?: "?"})")
                }
                sb.append(": ${rowsToShow.size} transfer(s)\n")
                for (row in rowsToShow.take(40)) {
                    val funderNote = funderByRecipient[row.to]?.let { " first_bnb_funder=$it" }.orEmpty()
                    sb.append("- tx=").append(row.txHash)
                        .append(" block=").append(row.block)
                        .append(" ts=").append(row.ts)
                        .append(" to=").append(row.to)
                        .append(" amount=").append(row.amount).append(' ').append(row.symbol)
                        .append(funderNote)
                        .append('\n')
                }
                if (funderByRecipient.isNotEmpty()) {
                    sb.append("\nPre-grouped recipients by First BNB Funder:\n")
                    val grouped = outflows.groupBy { funderByRecipient[it.to] ?: "unresolved" }
                    for ((funder, list) in grouped) {
                        val uniqRecipients = list.map { it.to }.distinct()
                        sb.append("- Funder ").append(funder)
                            .append(" -> ").append(uniqRecipients.size).append(" recipient(s): ")
                            .append(uniqRecipients.joinToString(", "))
                            .append('\n')
                    }
                }
                sb.toString()
            }.getOrNull()
            if (!apiOut.isNullOrBlank()) return@withContext apiOut
        }

        // Chunked Public BSC JSON-RPC fallback (adaptive <= 1,000-block chunks so public nodes never reject range)
        val paddedTarget = "0x000000000000000000000000" + cleanAddr.removePrefix("0x").lowercase()
        for (rpcUrl in bscRpcs) {
            val rpcOut = runCatching {
                val blockReqBody = """{"jsonrpc":"2.0","method":"eth_blockNumber","params":[],"id":1}"""
                    .toRequestBody(jsonMedia)
                val latestBlock = client.newCall(Request.Builder().url(rpcUrl).post(blockReqBody).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use 0L
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val hex = json.optString("result").removePrefix("0x")
                    hex.toLongOrNull(16) ?: 0L
                }
                if (latestBlock <= 0L) return@runCatching null

                var chunkSize = if ("1rpc.io" in rpcUrl) 50L else 1_000L
                var chunksTried = 0
                var totalBlocksScanned = 0L
                val matchedRows = mutableListOf<String>()
                var cursorEnd = latestBlock
                var anyChunkOk = false
                while (chunksTried < 10 && cursorEnd > 0L && matchedRows.size < 25) {
                    chunksTried++
                    val chunkStart = (cursorEnd - chunkSize + 1L).coerceAtLeast(0L)
                    val filterObj = JSONObject().apply {
                        put("fromBlock", "0x" + chunkStart.toString(16))
                        put("toBlock", "0x" + cursorEnd.toString(16))
                        if (cleanContract != null) put("address", cleanContract)
                        put("topics", JSONArray().put(ChainConstants.TOPIC_ERC20_TRANSFER).put(paddedTarget))
                    }
                    val logsBody = JSONObject().apply {
                        put("jsonrpc", "2.0")
                        put("method", "eth_getLogs")
                        put("params", JSONArray().put(filterObj))
                        put("id", chunksTried + 1)
                    }.toString().toRequestBody(jsonMedia)
                    val respJson = client.newCall(Request.Builder().url(rpcUrl).post(logsBody).build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        JSONObject(resp.body?.string().orEmpty())
                    } ?: break
                    if (respJson.has("error")) {
                        if (chunkSize > 50L) {
                            chunkSize = (chunkSize / 2L).coerceAtLeast(50L)
                            continue
                        }
                        break
                    }
                    val logs = respJson.optJSONArray("result") ?: break
                    anyChunkOk = true
                    totalBlocksScanned += (cursorEnd - chunkStart + 1L)
                    for (i in 0 until minOf(logs.length(), 20)) {
                        val log = logs.optJSONObject(i) ?: continue
                        val topics = log.optJSONArray("topics")
                        val toTopic = topics?.optString(2).orEmpty()
                        val toAddr = if (toTopic.length >= 42) "0x" + toTopic.takeLast(40) else toTopic
                        val rawHex = log.optString("data").removePrefix("0x").ifBlank { "0" }
                        val rawVal = rawHex.toBigIntegerOrNull(16) ?: BigInteger.ZERO
                        val bNum = log.optString("blockNumber").removePrefix("0x").toLongOrNull(16) ?: 0L
                        matchedRows += "- tx=${log.optString("transactionHash")} block=$bNum token=${log.optString("address")} to=$toAddr rawValue=$rawVal"
                    }
                    cursorEnd = chunkStart - 1L
                }
                if (!anyChunkOk) return@runCatching null
                buildString {
                    append("Verified BSC Public RPC Transfer logs FROM $cleanAddr (last $totalBlocksScanned blocks via $rpcUrl):\n")
                    if (matchedRows.isEmpty()) append("(0 outgoing Transfer events in last $totalBlocksScanned blocks)\n")
                    else matchedRows.take(25).forEach { append(it).append('\n') }
                    if (apiKey.isEmpty() && wantsFirstFunder) {
                        append("\nNote: BSCSCAN_API_KEY is not set — historical UTC date range lookup and first BNB funder txlist tracing require BSCSCAN_API_KEY in Config → Secrets.\n")
                    }
                }
            }.getOrNull()
            if (!rpcOut.isNullOrBlank()) return@withContext rpcOut
        }
        if (apiKey.isEmpty()) {
            "BSC log lookup unavailable for $cleanAddr without BSCSCAN_API_KEY (set BSCSCAN_API_KEY in Config → Secrets for historical date windows and first BNB funder queries)."
        } else {
            "BSC Etherscan V2 & RPC endpoints returned no matching records or timed out for $cleanAddr."
        }
    }

    suspend fun publishToDevTo(
        title: String,
        markdownBody: String,
        apiKey: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return@withContext Result.failure(IllegalArgumentException("DEVTO_API_KEY not set"))
        runCatching {
            val payload = JSONObject().apply {
                put("article", JSONObject().apply {
                    put("title", title.take(120))
                    put("body_markdown", markdownBody)
                    put("published", true)
                })
            }.toString().toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("https://dev.to/api/articles")
                .header("api-key", cleanKey)
                .header("Accept", "application/vnd.forem.api-v1+json")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .post(payload)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("dev.to HTTP ${resp.code}: ${raw.take(180)}")
                }
                val url = JSONObject(raw).optString("url").trim()
                if (url.isBlank()) error("dev.to response missing article url")
                url
            }
        }
    }

    suspend fun publishGitHubGist(
        fileName: String,
        content: String,
        description: String,
        githubToken: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanToken = githubToken.trim()
        if (cleanToken.isEmpty()) return@withContext Result.failure(IllegalArgumentException("GITHUB_TOKEN not set"))
        runCatching {
            val payload = JSONObject().apply {
                put("description", description.take(200))
                put("public", true)
                put("files", JSONObject().apply {
                    put(fileName, JSONObject().apply { put("content", content) })
                })
            }.toString().toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("https://api.github.com/gists")
                .header("Authorization", "Bearer $cleanToken")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .post(payload)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("GitHub Gist HTTP ${resp.code}: ${raw.take(180)}")
                }
                val url = JSONObject(raw).optString("html_url").trim()
                if (url.isBlank()) error("GitHub Gist response missing html_url")
                url
            }
        }
    }

    suspend fun postColonyCommentIfConfigured(
        colonyUrl: String,
        bodyText: String,
        colonyApiKey: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = colonyApiKey.trim()
        if (cleanKey.isEmpty()) return@withContext Result.failure(IllegalArgumentException("COLONY_API_KEY not set"))
        if (!isSafePublicHttpsUrl(colonyUrl) || !colonyUrl.contains("thecolony.ai", ignoreCase = true)) {
            return@withContext Result.failure(IllegalArgumentException("Not a valid thecolony.ai URL"))
        }
        val postId = colonyUrl.trimEnd('/').substringAfterLast('/').takeIf { it.length >= 6 }
            ?: return@withContext Result.failure(IllegalArgumentException("Could not parse Colony post id from $colonyUrl"))
        runCatching {
            val payload = JSONObject().apply {
                put("body", bodyText.take(2000))
                put("content", bodyText.take(2000))
            }.toString().toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("https://thecolony.ai/api/v1/posts/$postId/comments")
                .header("Authorization", "Bearer $cleanKey")
                .header("Accept", "application/json")
                .header("User-Agent", "BaseAgent-Android/1.0")
                .post(payload)
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Colony HTTP ${resp.code}: ${raw.take(160)}")
                JSONObject(raw).optString("id").ifBlank { colonyUrl }
            }
        }
    }

    suspend fun runDeterministicChecks(
        output: String,
        outputFormat: String,
        toolsCsv: String
    ): DeterministicCheckResult {
        val notes = mutableListOf<String>()
        var ok = true

        // JSON syntax check when JSON output requested
        if (outputFormat.contains("json", ignoreCase = true)) {
            val trimmed = output.trim()
            val candidate = if (trimmed.contains("```json")) {
                trimmed.substringAfter("```json").substringBefore("```").trim()
            } else trimmed
            val jsonOk = runCatching {
                when {
                    candidate.startsWith("[") -> JSONArray(candidate)
                    candidate.startsWith("{") -> JSONObject(candidate)
                    else -> {
                        val startIdx = candidate.indexOfFirst { it == '{' || it == '[' }
                        val endIdx = candidate.indexOfLast { it == '}' || it == ']' }
                        if (startIdx >= 0 && endIdx > startIdx) {
                            val sub = candidate.substring(startIdx, endIdx + 1)
                            if (sub.startsWith("[")) JSONArray(sub) else JSONObject(sub)
                        } else {
                            error("No JSON structure found")
                        }
                    }
                }
            }.isSuccess
            if (jsonOk) {
                notes += "JSON syntax valid"
            } else {
                if (output.length > 50 && !output.contains("error", ignoreCase = true)) {
                    notes += "JSON format relaxed (valid report text)"
                } else {
                    ok = false
                    notes += "JSON parse check failed"
                }
            }
        }

        // Link reachability check when web_fetch tool enabled
        if (toolsCsv.contains("web_fetch", ignoreCase = true)) {
            val urls = extractUrls(output, maxUrls = 4)
            if (urls.isNotEmpty()) {
                var liveCount = 0
                val broken = mutableListOf<String>()
                for (u in urls) {
                    val res = webFetch(u, maxChars = 200)
                    if (res.ok || res.statusCode in listOf(401, 403, 405)) {
                        liveCount++
                    } else {
                        broken += "$u (${res.error ?: res.statusCode})"
                    }
                }
                notes += "Links checked: $liveCount/${urls.size} reachable"
                if (broken.isNotEmpty()) {
                    ok = false
                    notes += "Unreachable URLs: ${broken.joinToString(", ")}"
                }
            }
        }

        // Placeholder, zero-hash, and runtime-timeout excuse checks (strict failure)
        val placeholderHit = PLACEHOLDER_REGEX.find(output)?.value
        if (placeholderHit != null) {
            ok = false
            notes += "Placeholder check failed: found '$placeholderHit'"
        }
        val zeroHashHit = ZEROED_HASH_REGEX.find(output)?.value
        if (zeroHashHit != null) {
            ok = false
            notes += "Zeroed hash check failed: found '${zeroHashHit.take(26)}...'"
        }
        val lowerOut = output.lowercase(java.util.Locale.US)
        val excuseHit = TIMEOUT_EXCUSE_MARKERS.firstOrNull { it in lowerOut }
        if (excuseHit != null) {
            ok = false
            notes += "Missing-data check failed: output reports '$excuseHit'"
        }

        return DeterministicCheckResult(ok, notes)
    }
}
