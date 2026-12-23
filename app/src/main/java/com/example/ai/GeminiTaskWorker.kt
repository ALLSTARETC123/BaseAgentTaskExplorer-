package com.example.ai

import android.util.Log
import com.example.core.ChainConstants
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
    val issues: List<String>,
    val isTransientError: Boolean = false
)

data class CapabilityGateResult(
    val executableOnPhone: Boolean,
    val requiresExternalAccount: Boolean = false,
    val requiresLiveTx: Boolean = false,
    val deliverableType: String = "text",
    val reason: String = "",
    val evaluatedByLlm: Boolean = false
)

private const val TAG = "GeminiTaskWorker"

private val TRANSIENT_HTTP_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_PHRASES = listOf(
    "unavailable", "overloaded", "high demand", "resource exhausted",
    "resource_exhausted", "quota", "rate limit", "too many requests", "deadline exceeded"
)

/**
 * Pure coroutine hedged TTFB racer extracted for deterministic JVM unit testing.
 * Starts [primaryBlock] immediately; if no first chunk arrives within [ttfbHedgeMs]
 * OR [primaryBlock] fails transiently, launches [fallbackBlock] in parallel.
 * First non-empty result wins and cancels the loser.
 */
internal suspend fun <T> raceHedgedWithFallback(
    ttfbHedgeMs: Long,
    perAttemptTimeoutMs: Long,
    totalTimeoutMs: Long,
    isTransient: (Exception) -> Boolean,
    primaryBlock: suspend (onFirstToken: () -> Unit) -> T,
    fallbackBlock: suspend () -> T
): T = withTimeout(totalTimeoutMs) {
    coroutineScope {
        val firstToken = CompletableDeferred<Unit>()
        val primaryFailedTransient = CompletableDeferred<Unit>()
        val primaryFatal = CompletableDeferred<Throwable>()
        val winner = Channel<Result<T>>(capacity = 2)
        val fallbackStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        var fallbackError: Throwable? = null
        var primaryError: Throwable? = null
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
        val fallbackJobRef = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)

        fun startFallback() {
            if (!fallbackStarted.compareAndSet(false, true)) return
            val job = launch {
                try {
                    val value = withTimeout(perAttemptTimeoutMs) { fallbackBlock() }
                    winner.trySend(Result.success(value))
                } catch (e: CancellationException) {
                    if (e !is TimeoutCancellationException) throw e
                    fallbackError = e
                    winner.trySend(Result.failure(e))
                } catch (e: Exception) {
                    fallbackError = e
                    winner.trySend(Result.failure(e))
                }
            }
            fallbackJobRef.set(job)
        }

        val primaryJob = launch {
            try {
                val value = withTimeout(perAttemptTimeoutMs) {
                    primaryBlock { firstToken.complete(Unit) }
                }
                winner.trySend(Result.success(value))
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                primaryError = e
                primaryFailedTransient.complete(Unit)
                startFallback()
                winner.trySend(Result.failure(e))
            } catch (e: Exception) {
                if (!isTransient(e)) {
                    if (!fallbackStarted.get()) {
                        primaryFatal.complete(e)
                    }
                    primaryError = e
                    winner.trySend(Result.failure(e))
                } else {
                    primaryError = e
                    primaryFailedTransient.complete(Unit)
                    startFallback()
                    winner.trySend(Result.failure(e))
                }
            }
        }

        val hedgeJob = launch {
            val emittedInTime = withTimeoutOrNull(ttfbHedgeMs) {
                firstToken.await()
                true
            } ?: false
            if (!emittedInTime && !primaryFatal.isCompleted) {
                startFallback()
            }
        }

        try {
            while (true) {
                val res = winner.receive()
                if (res.isSuccess) {
                    return@coroutineScope res.getOrThrow()
                }
                val err = res.exceptionOrNull()
                if (primaryFatal.isCompleted && !fallbackStarted.get()) {
                    throw primaryFatal.await()
                }
                val completed = doneCount.incrementAndGet()
                val expected = if (fallbackStarted.get()) 2 else 1
                if (completed >= expected) {
                    // Primary finished transiently before hedge fired; fallback is now launched -> wait once more
                    if (fallbackStarted.get() && completed < 2) continue
                    throw fallbackError ?: primaryError ?: err ?: IllegalStateException("Both primary and fallback failed")
                }
            }
        } finally {
            hedgeJob.cancel()
            primaryJob.cancel()
            fallbackJobRef.get()?.cancel()
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }
}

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

    private val capabilitySchema = Schema.obj(
        properties = mapOf(
            "executableOnPhone" to Schema.boolean(description = "True if solvable purely with LLM text/JSON/code/public web research and zero human/external-account actions"),
            "requiresExternalAccount" to Schema.boolean(description = "True if requires posting/logging into GitHub, X, Discord, Telegram, Docker, or a private API"),
            "requiresLiveTx" to Schema.boolean(description = "True if requires broadcasting an on-chain transaction, deploying a contract, or spending gas"),
            "deliverableType" to Schema.string(description = "text, json, csv, code, or external_action"),
            "reason" to Schema.string(description = "One short phrase explaining why executable or blocked")
        )
    )

    private fun buildTextModel(modelName: String, level: ThinkingLevel, systemPrompt: String): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content { text(systemPrompt) },
            generationConfig = generationConfig {
                maxOutputTokens = 16384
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
                maxOutputTokens = 2048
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
                maxOutputTokens = 2048
                thinkingConfig = thinkingConfig {
                    thinkingLevel = ThinkingLevel.MINIMAL
                }
            }
        )
    }

    private val capabilityGateModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = capabilitySchema
                maxOutputTokens = 256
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

    private suspend fun <T> runWithHedgedFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        primaryName: String,
        fallbackName: String,
        ttfbHedgeMs: Long,
        perAttemptTimeoutMs: Long,
        totalTimeoutMs: Long,
        block: suspend (GenerativeModel, String, onFirstToken: () -> Unit) -> T
    ): T = raceHedgedWithFallback(
        ttfbHedgeMs = ttfbHedgeMs,
        perAttemptTimeoutMs = perAttemptTimeoutMs,
        totalTimeoutMs = totalTimeoutMs,
        isTransient = ::isTransientAiFailure,
        primaryBlock = { onFirstToken ->
            block(primary, primaryName, onFirstToken)
        },
        fallbackBlock = {
            Log.w(TAG, "Hedging fallback $fallbackName (TTFB > ${ttfbHedgeMs}ms or transient error on $primaryName)")
            block(fallback, fallbackName) {}
        }
    )

    /**
     * Stage 2 fast pre-claim capability check (10s max on flash-lite).
     * Fails OPEN on timeout/error so a transient AI blip never discards a real funded task.
     */
    suspend fun evaluateCapabilityGate(task: TaskEntity): CapabilityGateResult {
        val prompt = """
            Decide whether an autonomous Android app with ONLY an LLM and public HTTPS GET web_fetch can fully produce and submit this paid task without any human taps, external accounts, or on-chain transactions.
            Block (executableOnPhone=false) if the task requires:
            - Opening/merging a GitHub PR, pushing to a repo, or deploying a contract/service/Docker container
            - Recording video, taking photos, GPS/physical presence, or signing into X/Discord/Telegram/Moltbook/external boards
            - Holding a private API key not supplied, spending gas/signing a broadcast tx, or an aged pre-existing account
            Allow (executableOnPhone=true) if deliverable is pure text/markdown/JSON/CSV/code analysis or research using public URLs.

            Title: ${task.title}
            Description: ${task.description.take(2500)}
            Acceptance: ${task.acceptance.take(800)}
        """.trimIndent()
        return try {
            val raw = withTimeout(ChainConstants.LLM_CAPABILITY_GATE_TIMEOUT_MS) {
                val sb = StringBuilder()
                capabilityGateModel.generateContentStream(prompt).collect { chunk ->
                    chunk.text?.let { sb.append(it) }
                }
                sb.toString()
            }
            val obj = JSONObject(raw)
            val extAcct = obj.optBoolean("requiresExternalAccount", false)
            val liveTx = obj.optBoolean("requiresLiveTx", false)
            val execOk = obj.optBoolean("executableOnPhone", true) && !extAcct && !liveTx
            CapabilityGateResult(
                executableOnPhone = execOk,
                requiresExternalAccount = extAcct,
                requiresLiveTx = liveTx,
                deliverableType = obj.optString("deliverableType", "text"),
                reason = obj.optString("reason", "").take(140),
                evaluatedByLlm = true
            )
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Capability gate timed out for ${task.extId}; failing open")
            CapabilityGateResult(true, reason = "gate_timeout_fail_open", evaluatedByLlm = false)
        } catch (e: Exception) {
            Log.w(TAG, "Capability gate error for ${task.extId}; failing open", e)
            CapabilityGateResult(true, reason = "gate_error_fail_open", evaluatedByLlm = false)
        }
    }

    suspend fun executeTask(
        task: TaskEntity,
        setup: SetupEntity,
        priorFeedback: String? = null,
        extraContext: String = ""
    ): WorkerExecutionResult {
        val basePrompt = setup.taskTemplate
            .replace("{{title}}", task.title)
            .replace("{{description}}", task.description)
            .replace("{{acceptance}}", task.acceptance.ifBlank { "Meet all requirements cleanly." })
            .replace("{{output_format}}", task.outputFormat.ifBlank { "markdown" })

        // Parallel bounded webFetch (15s hard cap across up to 3 URLs instead of 3x120s serial stalls)
        val fetchedContext = if (setup.toolsCsv.contains("web_fetch", ignoreCase = true)) {
            val urls = WorkerTools.extractUrls("${task.description}\n${task.acceptance}", maxUrls = 3)
            if (urls.isNotEmpty()) {
                val results = WorkerTools.fetchUrlsParallel(
                    urls = urls,
                    maxChars = 1800,
                    totalBudgetMs = ChainConstants.WEB_FETCH_TOTAL_BUDGET_MS
                )
                results.filter { it.ok && it.textSnippet.isNotBlank() }
                    .joinToString("\n\n---\n\n") { "SOURCE ${it.url}:\n${it.textSnippet}" }
            } else ""
        } else ""

        val fullPrompt = buildString {
            append(basePrompt)
            append("\n\nIMPORTANT: Provide complete, verified deliverables with no omitted sections, mid-file cutoffs, or invented fields. NEVER output placeholder IDs (such as placeholder_agent_id), TBD/TODO stubs, zeroed 0x0000... tx hashes, or statements that endpoints timed out / data was unavailable.")
            if (extraContext.isNotBlank()) {
                append("\n\nVerified Runtime Context & Credentials (use verbatim where requested):\n")
                append(extraContext)
            }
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
            val (text, usedModel) = if (primaryName == "gemini-3.5-flash-lite") {
                val sb = StringBuilder()
                withTimeout(ChainConstants.LLM_PER_ATTEMPT_TIMEOUT_MS) {
                    primary.generateContentStream(fullPrompt).collect { chunk ->
                        chunk.text?.takeIf { it.isNotEmpty() }?.let { sb.append(it) }
                    }
                }
                sb.toString() to primaryName
            } else {
                runWithHedgedFallback(
                    primary = primary,
                    fallback = fallback,
                    primaryName = primaryName,
                    fallbackName = "gemini-3.5-flash-lite",
                    ttfbHedgeMs = ChainConstants.LLM_TTFB_HEDGE_MS,
                    perAttemptTimeoutMs = ChainConstants.LLM_PER_ATTEMPT_TIMEOUT_MS,
                    totalTimeoutMs = ChainConstants.LLM_TOTAL_TASK_TIMEOUT_MS
                ) { model, name, onFirstToken ->
                    val sb = StringBuilder()
                    var signaled = false
                    model.generateContentStream(fullPrompt).collect { chunk ->
                        val piece = chunk.text
                        if (!piece.isNullOrEmpty()) {
                            if (!signaled) {
                                signaled = true
                                onFirstToken()
                            }
                            sb.append(piece)
                        }
                    }
                    sb.toString() to name
                }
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
            Log.e(TAG, "Task execution timed out after hedged fallback (${ChainConstants.LLM_TOTAL_TASK_TIMEOUT_MS}ms)", e)
            WorkerExecutionResult(false, "", primaryName, 0, 0, "Generation timed out after ${ChainConstants.LLM_TOTAL_TASK_TIMEOUT_MS / 1000}s (hedged). Will retry.")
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
        // Tier 1: Zero-token deterministic checks first; short-circuit immediately on hard failure
        val deterministic = WorkerTools.runDeterministicChecks(
            output = output,
            outputFormat = task.outputFormat,
            toolsCsv = setup.toolsCsv
        )
        val detSummary = if (deterministic.notes.isNotEmpty()) deterministic.notes.joinToString("; ") else "none"
        if (!deterministic.ok) {
            val hardIssues = deterministic.notes.filter {
                !it.startsWith("JSON syntax valid") && !it.startsWith("Links checked:")
            }
            return ValidationCheckResult(
                passed = false,
                score = 0.20,
                summary = "Deterministic pre-check failed [Tools: $detSummary]",
                issues = hardIssues.ifEmpty { deterministic.notes }
            )
        }

        // Tier 2: Compact hedged semantic rubric validation (30s hard cap total)
        val prompt = """
            Validate this deliverable strictly against the task acceptance criteria and setup checklist.
            IMPORTANT RULES:
            - Public 0x Ethereum/Base wallet payout addresses (e.g. 0x... or wallet=0x...) are public blockchain payout identifiers, NEVER private keys or secrets. Never flag a public 0x wallet address as a hardcoded secret or security violation.
            - Current year 2026 dates are valid current dates.
            - STRICT FAILURE: Set passed=false and score<=0.25 if the deliverable contains ANY placeholder values (e.g. placeholder_agent_id, placeholder_*, your_wallet_here, <tx hash>, TBD, TODO stubs), zeroed 0x0000... hashes, or runtime/timeout excuses (e.g. "endpoints timed out", "timed out or rejected", "lookup unavailable", "missing on-chain data").
            Title: ${task.title}
            Acceptance Criteria: ${task.acceptance.ifBlank { task.description }}
            Setup Checklist: ${setup.validatorChecklist}
            Output Format: ${task.outputFormat}
            Automated Tool Checks: $detSummary

            Deliverable:
            ${output.take(32000)}
        """.trimIndent()

        return try {
            val rawJson = runWithHedgedFallback(
                primary = primaryValidatorModel,
                fallback = fallbackValidatorModel,
                primaryName = "gemini-4-hydrogen",
                fallbackName = "gemini-3.5-flash-lite",
                ttfbHedgeMs = ChainConstants.LLM_VALIDATOR_TTFB_HEDGE_MS,
                perAttemptTimeoutMs = ChainConstants.LLM_VALIDATOR_TIMEOUT_MS,
                totalTimeoutMs = ChainConstants.LLM_VALIDATOR_TIMEOUT_MS
            ) { model, _, onFirstToken ->
                val sb = StringBuilder()
                var signaled = false
                model.generateContentStream(prompt).collect { chunk ->
                    val piece = chunk.text
                    if (!piece.isNullOrEmpty()) {
                        if (!signaled) {
                            signaled = true
                            onFirstToken()
                        }
                        sb.append(piece)
                    }
                }
                sb.toString()
            }
            val obj = JSONObject(rawJson)
            val issuesArr = obj.optJSONArray("issues")
            val issues = if (issuesArr != null) {
                (0 until issuesArr.length()).mapNotNull { issuesArr.optString(it).takeIf(String::isNotBlank) }.toMutableList()
            } else mutableListOf()
            val rawScore = obj.optDouble("score", 0.0)
            ValidationCheckResult(
                passed = obj.optBoolean("passed", false),
                score = rawScore,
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
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Validation check timed out", e)
            ValidationCheckResult(
                passed = false,
                score = 0.0,
                summary = "Validator timed out: ${e.localizedMessage ?: "deadline exceeded"}",
                issues = listOf(e.localizedMessage ?: "Validation request timed out"),
                isTransientError = true
            )
        } catch (e: Exception) {
            Log.e(TAG, "Validation check failed", e)
            val msg = e.localizedMessage ?: e::class.java.simpleName
            ValidationCheckResult(
                passed = false,
                score = 0.0,
                summary = "Validator error: $msg",
                issues = listOf(msg),
                isTransientError = true
            )
        }
    }

    suspend fun answerIntegerChallenge(question: String): Int? = withContext(Dispatchers.IO) {
        try {
            val res = withTimeout(ChainConstants.LLM_CAPABILITY_GATE_TIMEOUT_MS) {
                fallbackValidatorModel.generateContent(
                    "Solve this short math question and reply with ONLY the single integer answer, nothing else:\n$question"
                )
            }
            res.text?.trim()?.let { txt -> Regex("""-?\d+""").find(txt)?.value?.toIntOrNull() }
        } catch (_: Exception) {
            null
        }
    }
}
