package com.example.domain

import com.example.core.ChainConstants
import com.example.data.PosterEntity
import com.example.data.SettingsEntity
import com.example.data.SetupEntity
import com.example.data.SourceConfigEntity
import com.example.data.TaskEntity
import com.example.data.TaskState
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random

data class CurationResult(
    val accepted: Boolean,
    val nextState: String,
    val matchedSetupId: String?,
    val pAccepted: Double,
    val survivalProb: Double = 1.0,
    val isDeterministic: Boolean = false,
    val expectedCostUsd: Double,
    val evUsd: Double,
    val score: Double,
    val rejectReason: String?
)

object CurationEngine {

    /**
     * Online Exponential Moving Average update for claim-race hazard lambda_s.
     * Increases hazard when a claim returns HTTP 409 Conflict, relaxes when claimed.
     */
    fun updateRaceLambda(currentLambda: Double, isConflict409: Boolean, pollLagSec: Double = 120.0): Double {
        val observed = if (isConflict409) {
            (0.693 / max(pollLagSec, 30.0)) * 2.2
        } else {
            currentLambda * 0.65
        }
        return ((currentLambda * 0.70) + (observed * 0.30)).coerceIn(0.0002, 0.05)
    }

    /**
     * Deterministic mean or Thompson sample from Beta(alpha, beta).
     * Uses normal approximation to Beta when sampler is provided (lightweight, zero deps).
     */
    internal fun sampleBeta(alpha: Double, beta: Double, rng: Random?): Double {
        val mean = alpha / (alpha + beta)
        if (rng == null) return mean.coerceIn(0.05, 0.98)
        val variance = (alpha * beta) / ((alpha + beta) * (alpha + beta) * (alpha + beta + 1.0))
        val std = sqrt(variance)
        // Box-Muller single normal draw
        val u1 = rng.nextDouble().coerceIn(1e-6, 1.0 - 1e-6)
        val u2 = rng.nextDouble()
        val z = sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
        return (mean + z * std * 0.5).coerceIn(0.05, 0.98)
    }

    fun evaluate(
        task: TaskEntity,
        setups: List<SetupEntity>,
        settings: SettingsEntity,
        source: SourceConfigEntity?,
        poster: PosterEntity?,
        ownIdentityIds: Set<String>,
        earnedReserveUsd: Double,
        openBondsUsd: Double,
        avgSponsoredCostUsd: Double,
        nowMs: Long = System.currentTimeMillis(),
        thompsonRng: Random? = null
    ): CurationResult {
        // 1. Live-production compatibility check (Base mainnet USDC auto-claim path)
        if (!ChainConstants.isBaseMainnet(task.feeNetwork)) {
            return reject("off_network (${task.feeNetwork.ifBlank { "missing" }})")
        }
        if (task.feeAmountUsd > 0.0 && !ChainConstants.isBaseUsdc(task.feeToken)) {
            return reject("unsupported_token (${task.feeToken.ifBlank { "missing" }})")
        }

        // 2. Skip already-expired listings and operator-disabled sources
        val deadline = task.deadlineAt
        if (deadline != null && deadline <= nowMs) {
            return reject("expired")
        }
        if (source != null && !source.enabled) {
            return reject("source_disabled")
        }

        // 3. Avoid claiming our own listing
        if (task.posterId.isNotBlank() && task.posterId in ownIdentityIds) {
            return reject("own_identity")
        }
        if (poster?.blocklisted == true) {
            return reject("poster_blocklisted")
        }

        // 4. Setup matching (fall back to research_summary / code_task / first enabled setup — never reject for missing keyword match)
        val enabledSetups = setups.filter { it.enabled }
        val matched = matchSetup(task, setups)
            ?: enabledSetups.firstOrNull { it.id == "research_summary" }
            ?: enabledSetups.firstOrNull { it.id == "code_task" }
            ?: enabledSetups.firstOrNull()
            ?: return reject("no_enabled_setups")
        val isDeterministic = matched.id in ChainConstants.DETERMINISTIC_SETUP_IDS

        // 5. Claim-race survival probability for ranking only (never blocks)
        val lambdaS = source?.raceLambdaPerSec ?: ChainConstants.DEFAULT_RACE_DECAY_LAMBDA_PER_SEC
        val pollLagSec = settings.scannerIntervalSec.toDouble()
        val claimLatencySec = 10.0
        val survivalProb = if (task.source == "local_manual") {
            1.0
        } else {
            exp(-lambdaS * (pollLagSec + claimLatencySec)).coerceIn(0.05, 1.0)
        }

        // 6. Contextual Thompson Sampling for ranking only (never blocks)
        val posterWins = (task.posterPaidCount.coerceAtMost(10)).toDouble() * 0.25
        val posterLosses = (task.posterDisputes.coerceAtMost(10)).toDouble() * 0.60
        val alpha = settings.thompsonAlphaPrior + matched.acceptedCount.toDouble() + posterWins
        val beta = settings.thompsonBetaPrior + (matched.completedCount - matched.acceptedCount).coerceAtLeast(0).toDouble() + posterLosses
        val pAccepted = sampleBeta(alpha, beta, thompsonRng).coerceIn(0.15, 0.96)

        // 7. Informational cost/EV ranking metrics (no capital, bond-cap, margin, or gas-repayment blockers)
        val llmCostUsd = if (isDeterministic || settings.llmFreeTierOnly) {
            0.0
        } else {
            (matched.avgTokens / 1_000_000.0) * 0.50
        }
        val expectedCost = llmCostUsd + task.platformFeeUsd
        val evUsd = (pAccepted * task.feeAmountUsd) - expectedCost
        val expectedHours = max(matched.avgMinutes / 60.0, 0.05)
        val score = (survivalProb * evUsd) / expectedHours

        return CurationResult(
            accepted = true,
            nextState = TaskState.QUEUED,
            matchedSetupId = matched.id,
            pAccepted = pAccepted,
            survivalProb = survivalProb,
            isDeterministic = isDeterministic,
            expectedCostUsd = expectedCost,
            evUsd = evUsd,
            score = if (task.feeAmountUsd == 0.0) (if (isDeterministic) 0.05 else 0.01) else score,
            rejectReason = null
        )
    }

    private fun matchSetup(task: TaskEntity, setups: List<SetupEntity>): SetupEntity? {
        val enabled = setups.filter { it.enabled }
        val textBlob = "${task.title} ${task.description} ${task.category} ${task.tagsCsv}".lowercase()
        val taskFormat = task.outputFormat.lowercase()

        var best: SetupEntity? = null
        var bestScore = 0
        for (setup in enabled) {
            var s = 0
            val cats = setup.categoriesCsv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val kws = setup.keywordsCsv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val fmts = setup.outputFormatsCsv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (cats.any { it in task.category.lowercase() || it in task.tagsCsv.lowercase() }) s += 4
            s += kws.count { it in textBlob } * 2
            if (taskFormat.isNotBlank() && fmts.any { it in taskFormat }) s += 2
            if (s > bestScore) {
                bestScore = s
                best = setup
            }
        }
        return if (bestScore >= 2) best else null
    }

    private fun reject(
        reason: String,
        matchedSetupId: String? = null,
        pAccepted: Double = 0.0,
        survivalProb: Double = 1.0,
        isDeterministic: Boolean = false,
        expectedCostUsd: Double = 0.0,
        evUsd: Double = 0.0,
        score: Double = -1.0
    ): CurationResult = CurationResult(
        accepted = false,
        nextState = TaskState.REJECTED,
        matchedSetupId = matchedSetupId,
        pAccepted = pAccepted,
        survivalProb = survivalProb,
        isDeterministic = isDeterministic,
        expectedCostUsd = expectedCostUsd,
        evUsd = evUsd,
        score = score,
        rejectReason = reason
    )

    private fun formatUsd(v: Double): String = String.format(java.util.Locale.US, "$%.3f", v)
}
