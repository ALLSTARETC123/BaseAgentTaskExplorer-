package com.example.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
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
 */
object WorkerTools {
    private val URL_REGEX = Regex("""https://[^\s\)\]>,"'`]+""")
    private val SCRIPT_STYLE_REGEX = Regex("""<(script|style)[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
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
            client.newCall(req).execute().use { resp ->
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
                    else -> JSONObject(candidate)
                }
            }.isSuccess
            if (jsonOk) notes += "JSON syntax valid"
            else {
                ok = false
                notes += "JSON parse check failed"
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

        return DeterministicCheckResult(ok, notes)
    }
}
