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
    private val DECLINED_PATTERNS = listOf(
        "kyc" to "requires_human_identity",
        "government id" to "requires_human_identity",
        "passport" to "requires_human_identity",
        "selfie" to "requires_human_identity",
        "sms verification" to "requires_phone_verification",
        "phone verification" to "requires_phone_verification",
        "otp code" to "requires_phone_verification",
        "create account" to "requires_account_creation",
        "sign up for an account" to "requires_account_creation",
        "captcha" to "requires_captcha_solving",
        "post from your" to "requires_social_impersonation",
        "leave a review" to "engagement_farming",
        "fake review" to "engagement_farming",
        "upvote" to "engagement_farming",
        "follow my" to "engagement_farming",
        "physical delivery" to "physical_world_work",
        "in-person" to "physical_world_work",
        "medical advice" to "regulated_advice",
        "legal advice" to "regulated_advice",
        "tax advice" to "regulated_advice",
        "financial advice" to "regulated_advice",
        "guaranteed return" to "suspicious_fixed_return",
        "referral link" to "referral_spam",
        "transfer awaiting" to "suspicious_transfer_pattern"
    )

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
        val textBlob = "${task.title} ${task.description} ${task.acceptance} ${task.category} ${task.tagsCsv}".lowercase()

        // 1. Network & token hard gate (Base mainnet USDC only)
        if (!ChainConstants.isBaseMainnet(task.feeNetwork)) {
            return reject("off_network (${task.feeNetwork.ifBlank { "missing" }})")
        }
        if (task.feeAmountUsd > 0.0 && !ChainConstants.isBaseUsdc(task.feeToken)) {
            return reject("unsupported_token (${task.feeToken.ifBlank { "missing" }})")
        }

        // 2. Always-declined safety & policy rules
        for ((pattern, reason) in DECLINED_PATTERNS) {
            if (pattern in textBlob) {
                return reject(reason)
            }
        }

        // 3. Deadline freshness
        val deadline = task.deadlineAt
        if (deadline != null && deadline <= nowMs) {
            return reject("expired")
        }

        // 4. Poster safety checks
        if (task.posterId.isNotBlank() && task.posterId in ownIdentityIds) {
            return reject("own_identity")
        }
        if (poster?.blocklisted == true) {
            return reject("poster_blocklisted")
        }
        if (task.posterDisputes >= 3 && task.posterPaidCount < task.posterDisputes) {
            return reject("poster_dispute_history")
        }

        // 5. Stage 1 deterministic pre-qualification (acceptance criteria & escrow)
        if (task.acceptance.isBlank() && task.description.length < 25) {
            return reject("missing_acceptance_criteria")
        }
        if (task.feeAmountUsd > 0.0 && task.escrowStatus == "unfunded") {
            return reject("escrow_unfunded")
        }
        if (source != null && !source.enabled) {
            return reject("source_disabled")
        }

        // 6. Zero-capital & early $2.00 bootstrap unlock (Invariant I1)
        val upfrontTotal = task.bondUsd + task.depositUsd + task.platformFeeUsd
        val inBootstrap = earnedReserveUsd < settings.bootstrapTargetUsd
        if (inBootstrap && upfrontTotal > 0.0) {
            return reject("needs_capital (bootstrap < $${String.format(java.util.Locale.US, "%.2f", settings.bootstrapTargetUsd)}: $0 upfront required)")
        }
        if (!inBootstrap && upfrontTotal > 0.0) {
            val maxOpenDeposits = earnedReserveUsd * ChainConstants.DEFAULT_MAX_OPEN_BOND_RATIO
            if (openBondsUsd + task.bondUsd + task.depositUsd > maxOpenDeposits) {
                return reject("deposit_cap_exceeded (max 50% of earned reserve)")
            }
            if (upfrontTotal > earnedReserveUsd) {
                return reject("insufficient_earned_reserve")
            }
        }

        // 7. Platform claim budget check
        if (source != null && source.claimBudget <= 0) {
            return reject("claim_budget_exhausted")
        }

        // 8. Setup matching + deterministic-first classification (Mechanic A)
        val matched = matchSetup(task, setups)
            ?: return reject("no_matching_setup")
        val isDeterministic = matched.id in ChainConstants.DETERMINISTIC_SETUP_IDS

        // 9. Deadline >= 1.5x expected setup duration
        val expectedWindowSec = (matched.avgMinutes * 60L * 1.5).toLong()
        if (deadline != null && (deadline - nowMs) / 1000L < expectedWindowSec) {
            return reject("deadline_too_short")
        }
        if (task.deliveryWindowSec in 1 until expectedWindowSec) {
            return reject("window_too_short")
        }

        // 10. Claim-race survival probability S_race(s) = exp(-lambda_s * (poll_lag + claim_latency))
        val lambdaS = source?.raceLambdaPerSec ?: ChainConstants.DEFAULT_RACE_DECAY_LAMBDA_PER_SEC
        val pollLagSec = settings.scannerIntervalSec.toDouble()
        val claimLatencySec = 10.0
        val survivalProb = if (task.source == "local_manual") {
            1.0
        } else {
            exp(-lambdaS * (pollLagSec + claimLatencySec)).coerceIn(0.05, 1.0)
        }
        if (task.source != "local_manual" && survivalProb < settings.minClaimSurvivalProb) {
            return reject(
                "low_claim_survival (${(survivalProb * 100).toInt()}% < ${(settings.minClaimSurvivalProb * 100).toInt()}%)",
                matched.id,
                0.0,
                survivalProb,
                isDeterministic,
                0.0,
                0.0,
                -1.0
            )
        }

        // 11. Contextual Thompson Sampling (Beta posterior replacing static 0.6 prior)
        val posterWins = (task.posterPaidCount.coerceAtMost(10)).toDouble() * 0.25
        val posterLosses = (task.posterDisputes.coerceAtMost(10)).toDouble() * 0.60
        val alpha = settings.thompsonAlphaPrior + matched.acceptedCount.toDouble() + posterWins
        val beta = settings.thompsonBetaPrior + (matched.completedCount - matched.acceptedCount).coerceAtLeast(0).toDouble() + posterLosses
        val pAccepted = sampleBeta(alpha, beta, thompsonRng).coerceIn(0.15, 0.96)

        // 12. Expected cost (0 LLM tokens for deterministic setups or free-tier bootstrap!)
        val llmCostUsd = if (isDeterministic || (settings.llmFreeTierOnly && earnedReserveUsd < settings.bootstrapTargetUsd)) {
            0.0
        } else {
            (matched.avgTokens / 1_000_000.0) * 0.50
        }
        val sponsoredGasCost = if (settings.gasCreditUsd > 0.0) 0.0 else avgSponsoredCostUsd
        val bondRiskUsd = task.bondUsd * (1.0 - pAccepted)
        val expectedCost = llmCostUsd + task.platformFeeUsd + bondRiskUsd + sponsoredGasCost

        // 13. Race-adjusted EV & hourly score
        val evUsd = (pAccepted * task.feeAmountUsd) - expectedCost
        val expectedHours = max(matched.avgMinutes / 60.0, 0.05)
        val score = (survivalProb * evUsd) / expectedHours

        if (task.feeAmountUsd > 0.0) {
            if (evUsd <= 0.0) {
                return reject("negative_ev (${formatUsd(evUsd)})", matched.id, pAccepted, survivalProb, isDeterministic, expectedCost, evUsd, score)
            }
            val minMarginUsd = task.feeAmountUsd * (settings.minMarginPct / 100.0)
            if (expectedCost > 0.0 && evUsd < minMarginUsd) {
                return reject("below_min_margin (${settings.minMarginPct.toInt()}%)", matched.id, pAccepted, survivalProb, isDeterministic, expectedCost, evUsd, score)
            }
            if (settings.mode == "passive" && task.feeAmountUsd < settings.highThresholdUsd) {
                return reject("below_passive_threshold", matched.id, pAccepted, survivalProb, isDeterministic, expectedCost, evUsd, score)
            }
        }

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
            if (task.feeAmountUsd < setup.minFeeUsd || task.feeAmountUsd > setup.maxFeeUsd) continue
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
