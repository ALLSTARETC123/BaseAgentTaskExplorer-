package com.example.ai

import com.example.data.SetupEntity
import com.example.data.TaskEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mechanic A — Zero-LLM Deterministic Task Worker:
 * Handles format_convert, data_cleanup, qa_review, and structured data_extraction
 * locally with 0 LLM tokens and $0.00 API cost whenever the input is self-contained
 * or fetchable via safe HTTPS public URLs.
 *
 * Returns null if the task genuinely requires open-ended LLM reasoning so the
 * caller can gracefully fall through to the quota-bucketed Gemini worker.
 */
class DeterministicTaskWorker {
    companion object {
        const val MODEL_LABEL = "deterministic_0llm"
    }

    suspend fun tryExecute(task: TaskEntity, setup: SetupEntity): WorkerExecutionResult? {
        val text = "${task.title}\n${task.description}\n${task.acceptance}"
        return when (setup.id) {
            "data_cleanup" -> executeDataCleanup(task)
            "format_convert" -> executeFormatConvert(task)
            "qa_review" -> executeQaReview(task, text)
            "data_extraction" -> executeDataExtraction(task, text)
            else -> null
        }
    }

    internal fun executeDataCleanup(task: TaskEntity): WorkerExecutionResult? {
        val csvLines = extractDataBlock(task.description)
        if (csvLines.size < 2) return null
        val header = csvLines.first().trim()
        val rawRows = csvLines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }
        val normalized = rawRows.map { row ->
            row.split(',').joinToString(",") { cell -> cell.trim().replace(Regex("\\s+"), " ") }
        }
        val deduped = normalized.distinct()
        val dupCount = normalized.size - deduped.size
        val changeSummary = if (dupCount > 0) {
            "Removed $dupCount exact/whitespace-normalized duplicate row(s)."
        } else {
            "All rows were unique after trimming and whitespace normalization."
        }
        val out = buildString {
            appendLine("## Data Cleanup Deliverable (0-LLM Deterministic)")
            appendLine()
            appendLine("### Reconciliation Summary")
            appendLine("- Input rows: ${rawRows.size}")
            appendLine("- Duplicates removed: $dupCount")
            appendLine("- Output rows: ${deduped.size}")
            appendLine("- Note: $changeSummary")
            appendLine()
            appendLine("### Cleaned CSV")
            appendLine("```csv")
            appendLine(header)
            deduped.forEach { appendLine(it) }
            appendLine("```")
        }
        return WorkerExecutionResult(ok = true, output = out.trim(), modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
    }

    internal fun executeFormatConvert(task: TaskEntity): WorkerExecutionResult? {
        val desc = task.description.trim()
        val targetFmt = task.outputFormat.lowercase()
        val lines = extractDataBlock(desc)

        // CSV -> JSON conversion (pure Kotlin serializer, zero Android org.json stubs)
        if (targetFmt.contains("json") && lines.size >= 2 && lines.first().contains(",")) {
            val headers = lines.first().split(',').map { it.trim().trim('"') }
            val rowsJson = lines.drop(1).filter { it.isNotBlank() }.map { row ->
                val cols = row.split(',').map { it.trim().trim('"') }
                val fields = headers.mapIndexed { i, h ->
                    val key = escapeJson(h.ifBlank { "col_$i" })
                    val value = escapeJson(cols.getOrElse(i) { "" })
                    "    \"$key\": \"$value\""
                }
                "  {\n${fields.joinToString(",\n")}\n  }"
            }
            val output = "[\n${rowsJson.joinToString(",\n")}\n]"
            return WorkerExecutionResult(ok = true, output = output, modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
        }

        // JSON array -> CSV conversion
        val jsonCandidate = extractJsonCandidate(desc)
        if (targetFmt.contains("csv") && jsonCandidate != null && jsonCandidate.startsWith("[")) {
            val arr = runCatching { JSONArray(jsonCandidate) }.getOrNull() ?: return null
            if (arr.length() == 0) return null
            val firstObj = arr.optJSONObject(0) ?: return null
            val keys = mutableListOf<String>()
            firstObj.keys().forEach { keys.add(it) }
            val csv = buildString {
                appendLine(keys.joinToString(","))
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    appendLine(keys.joinToString(",") { k ->
                        val v = obj.optString(k, "").replace("\"", "\"\"")
                        if (v.contains(',') || v.contains('"') || v.contains('\n')) "\"$v\"" else v
                    })
                }
            }
            return WorkerExecutionResult(ok = true, output = csv.trim(), modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
        }

        // JSON pretty/validation normalization
        if (targetFmt.contains("json") && jsonCandidate != null) {
            val pretty = runCatching {
                if (jsonCandidate.startsWith("[")) JSONArray(jsonCandidate).toString(2)
                else JSONObject(jsonCandidate).toString(2)
            }.getOrNull() ?: return null
            return WorkerExecutionResult(ok = true, output = pretty, modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
        }

        return null
    }

    private suspend fun executeQaReview(task: TaskEntity, text: String): WorkerExecutionResult? {
        val urls = WorkerTools.extractUrls(text, maxUrls = 6)
        if (urls.isEmpty()) return null
        val findings = mutableListOf<String>()
        var reachable = 0
        for (url in urls) {
            val res = WorkerTools.webFetch(url, maxChars = 1500)
            when {
                res.ok -> {
                    reachable++
                    if (res.textSnippet.length < 40) {
                        findings += "- **LOW** | `$url` | Very sparse/empty text content (${res.textSnippet.length} chars) | Repro: GET returned HTTP ${res.statusCode} with minimal body."
                    }
                    if (Regex("\\b(lorem ipsum|todo|tbd|undefined)\\b", RegexOption.IGNORE_CASE).containsMatchIn(res.textSnippet)) {
                        findings += "- **MEDIUM** | `$url` | Placeholder token detected (Lorem Ipsum/TBD/TODO) | Repro: Inspect visible text returned from GET $url."
                    }
                }
                else -> {
                    findings += "- **HIGH** | `$url` | Link unreachable or error (${res.error ?: "HTTP ${res.statusCode}"}) | Repro: HTTPS GET returned ${res.statusCode}."
                }
            }
        }
        val out = buildString {
            appendLine("## Read-Only QA Review (0-LLM Deterministic)")
            appendLine("- Scope: ${task.title}")
            appendLine("- URLs checked: $reachable/${urls.size} reachable (HTTPS, read-only)")
            appendLine()
            appendLine("### Findings")
            if (findings.isEmpty()) {
                appendLine("- **INFO** | All ${urls.size} checked URL(s) returned HTTP 2xx with non-empty text and no placeholder markers.")
            } else {
                findings.forEach { appendLine(it) }
            }
        }
        return WorkerExecutionResult(ok = true, output = out.trim(), modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
    }

    internal fun executeDataExtraction(task: TaskEntity, text: String): WorkerExecutionResult? {
        // Handle structured key: value lines or URLs deterministically when present
        val kvPairs = LinkedHashMap<String, String>()
        val kvRegex = Regex("""^([A-Za-z][A-Za-z0-9 _\-]{1,30}):\s+(.+)$""")
        for (line in task.description.lines()) {
            val match = kvRegex.matchEntire(line.trim()) ?: continue
            val k = match.groupValues[1].trim().lowercase().replace(Regex("\\s+"), "_")
            val v = match.groupValues[2].trim()
            if (k !in listOf("http", "https", "note", "description") && v.isNotBlank()) {
                kvPairs[k] = v
            }
        }
        val urls = WorkerTools.extractUrls(text, maxUrls = 10)
        if (kvPairs.size < 2 && urls.isEmpty()) return null

        val root = JSONObject()
        root.put("title", task.title)
        val fieldsObj = JSONObject()
        kvPairs.forEach { (k, v) -> fieldsObj.put(k, v) }
        root.put("extracted_fields", fieldsObj)
        root.put("urls", JSONArray(urls))
        root.put("mode", MODEL_LABEL)
        return WorkerExecutionResult(ok = true, output = root.toString(2), modelUsed = MODEL_LABEL, tokensInEst = 0, tokensOutEst = 0)
    }

    private fun extractDataBlock(description: String): List<String> {
        val fenced = Regex("""```(?:csv|text|txt)?\s*\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
            .find(description)?.groupValues?.getOrNull(1)
        val source = fenced ?: description
        return source.lines().map { it.trim() }.filter { it.isNotEmpty() && it.contains(',') }
    }

    private fun extractJsonCandidate(description: String): String? {
        val fenced = Regex("""```(?:json)?\s*\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
            .find(description)?.groupValues?.getOrNull(1)?.trim()
        if (!fenced.isNullOrBlank() && (fenced.startsWith("[") || fenced.startsWith("{"))) return fenced
        val startObj = description.indexOf('{')
        val startArr = description.indexOf('[')
        val start = listOf(startObj, startArr).filter { it >= 0 }.minOrNull() ?: return null
        val end = if (description[start] == '[') description.lastIndexOf(']') else description.lastIndexOf('}')
        return if (end > start) description.substring(start, end + 1).trim() else null
    }

    private fun escapeJson(value: String): String = buildString(value.length + 4) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}
