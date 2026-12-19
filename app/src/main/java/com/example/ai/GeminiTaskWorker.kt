package com.example.ai

import android.util.Log
import com.example.data.SetupEntity
import com.example.data.TaskEntity
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

data class WorkerExecutionResult(
    val ok: Boolean,
    val output: String,
    val modelUsed: String,
    val tokensInEst: Int,
    val tokensOutEst: Int,
    val error: String? = null
)

data class ValidationCheckResult(
    val passed: Boolean,
    val score: Double,
    val summary: String,
    val issues: List<String>
)

private const val TAG = "GeminiTaskWorker"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_PHRASES = listOf(
    "unavailable", "overloaded", "high demand", "resource exhausted",
    "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded"
)

class GeminiTaskWorker {
    private val validationSchema = Schema.obj(
        properties = mapOf(
            "passed" to Schema.boolean(description = "Whether deliverable satisfies all acceptance criteria"),
            "score" to Schema.double(description = "Quality score between 0.0 and 1.0"),
            "summary" to Schema.string(description = "Concise one-sentence validation summary"),
            "issues" to Schema.array(
                items = Schema.string(),
                description = "Specific defects to fix if failed; empty list when passed"
            )
        )
    )

    private fun buildTextModel(modelName: String, level: ThinkingLevel, systemPrompt: String): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content { text(systemPrompt) },
            generationConfig = generationConfig {
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryValidatorModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = validationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.LOW
                }
            }
        )
    }

    private val fallbackValidatorModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = validationSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )
    }

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_REGEX.containsMatchIn(message) ||
                TRANSIENT_PHRASES.any { it in message }
        }
        return false
    }

    private suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        primaryName: String,
        fallbackName: String,
        block: suspend (GenerativeModel, String) -> T
    ): T {
        try {
            return withTimeout(PRIMARY_TIMEOUT_MS) { block(primary, primaryName) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model $primaryName timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientAiFailure(e)) throw e
            Log.w(TAG, "Primary model $primaryName hit transient error; falling back", e)
        }
        return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallback, fallbackName) }
    }

    suspend fun executeTask(
        task: TaskEntity,
        setup: SetupEntity,
        priorFeedback: String? = null
    ): WorkerExecutionResult {
        val basePrompt = setup.taskTemplate
            .replace("{{title}}", task.title)
            .replace("{{description}}", task.description)
            .replace("{{acceptance}}", task.acceptance.ifBlank { "Meet all requirements cleanly." })
            .replace("{{output_format}}", task.outputFormat.ifBlank { "markdown" })

        val fetchedContext = if (setup.toolsCsv.contains("web_fetch", ignoreCase = true)) {
            val urls = WorkerTools.extractUrls("${task.description}\n${task.acceptance}", maxUrls = 3)
            if (urls.isNotEmpty()) {
                urls.mapNotNull { u ->
                    val res = WorkerTools.webFetch(u, maxChars = 1800)
                    if (res.ok && res.textSnippet.isNotBlank()) "SOURCE $u:\n${res.textSnippet}" else null
                }.joinToString("\n\n---\n\n")
            } else ""
        } else ""

        val fullPrompt = buildString {
            append(basePrompt)
            if (fetchedContext.isNotBlank()) {
                append("\n\nFetched Reference Content (use and cite accurately):\n")
                append(fetchedContext)
            }
            if (!priorFeedback.isNullOrBlank()) {
                append("\n\nAddress these validation/revision issues carefully:\n")
                append(priorFeedback)
            }
        }

        val primaryName = if (setup.modelName == "gemini-3.5-flash-lite") "gemini-3.5-flash-lite" else "gemini-4-hydrogen"
        val primaryLevel = if (primaryName == "gemini-3.5-flash-lite") ThinkingLevel.MINIMAL else ThinkingLevel.LOW
        val primary = buildTextModel(primaryName, primaryLevel, setup.systemPrompt)
        val fallback = buildTextModel("gemini-3.5-flash-lite", ThinkingLevel.MINIMAL, setup.systemPrompt)

        return try {
            val (text, usedModel) = runWithFallback(
                primary = primary,
                fallback = fallback,
                primaryName = primaryName,
                fallbackName = "gemini-3.5-flash-lite"
            ) { model, name ->
                val sb = StringBuilder()
                model.generateContentStream(fullPrompt).collect { chunk ->
                    chunk.text?.takeIf { it.isNotEmpty() }?.let { sb.append(it) }
                }
                sb.toString() to name
            }
            if (text.isBlank()) {
                WorkerExecutionResult(false, "", usedModel, 0, 0, "Model returned empty output.")
            } else {
                WorkerExecutionResult(
                    ok = true,
                    output = text,
                    modelUsed = usedModel,
                    tokensInEst = fullPrompt.length / 4,
                    tokensOutEst = text.length / 4
                )
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Task execution timed out after fallback", e)
            WorkerExecutionResult(false, "", primaryName, 0, 0, "Generation timed out. Please retry.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Task execution failed", e)
            WorkerExecutionResult(false, "", primaryName, 0, 0, e.localizedMessage ?: "AI execution error")
        }
    }

    suspend fun validateDeliverable(
        task: TaskEntity,
        setup: SetupEntity,
        output: String
    ): ValidationCheckResult {
        val deterministic = WorkerTools.runDeterministicChecks(
            output = output,
            outputFormat = task.outputFormat,
            toolsCsv = setup.toolsCsv
        )
        val detSummary = if (deterministic.notes.isNotEmpty()) deterministic.notes.joinToString("; ") else "none"
        val prompt = """
            Validate this deliverable strictly against the task acceptance criteria and setup checklist.
            Title: ${task.title}
            Acceptance Criteria: ${task.acceptance.ifBlank { task.description }}
            Setup Checklist: ${setup.validatorChecklist}
            Output Format: ${task.outputFormat}
            Automated Tool Checks: $detSummary

            Deliverable:
            ${output.take(8000)}
        """.trimIndent()

        return try {
            val rawJson = runWithFallback(
                primary = primaryValidatorModel,
                fallback = fallbackValidatorModel,
                primaryName = "gemini-4-hydrogen",
                fallbackName = "gemini-3.5-flash-lite"
            ) { model, _ ->
                val sb = StringBuilder()
                model.generateContentStream(prompt).collect { chunk ->
                    sb.append(chunk.text.orEmpty())
                }
                sb.toString()
            }
            val obj = JSONObject(rawJson)
            val issuesArr = obj.optJSONArray("issues")
            val issues = if (issuesArr != null) {
                (0 until issuesArr.length()).mapNotNull { issuesArr.optString(it).takeIf(String::isNotBlank) }.toMutableList()
            } else mutableListOf()
            if (!deterministic.ok) {
                issues.addAll(deterministic.notes.filter { it.contains("failed", true) || it.contains("Unreachable", true) })
            }
            ValidationCheckResult(
                passed = obj.optBoolean("passed", false) && deterministic.ok,
                score = obj.optDouble("score", 0.0),
                summary = buildString {
                    append(obj.optString("summary", "Validation complete"))
                    if (deterministic.notes.isNotEmpty()) {
                        append(" [Tools: $detSummary]")
                    }
                },
                issues = issues
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Validation check failed", e)
            ValidationCheckResult(
                passed = false,
                score = 0.0,
                summary = "Validator error: ${e.localizedMessage ?: "Unknown error"}",
                issues = listOf(e.localizedMessage ?: "Validation request failed")
            )
        }
    }
}
