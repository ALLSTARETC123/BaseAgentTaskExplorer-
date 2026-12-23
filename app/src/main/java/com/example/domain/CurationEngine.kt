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
        thompsonRng: Random? = null,
        hasBscScanKey: Boolean = true,
        negativeReason: String? = null,
        allowExternalApiVenues: Boolean = false
    ): CurationResult {
        // 1. Live-production compatibility check (Base mainnet or verified API-settled venues)
        val allowExternalVenue = allowExternalApiVenues && task.source in ChainConstants.API_SETTLED_EXTERNAL_SOURCES
        if (!allowExternalVenue && !ChainConstants.isBaseMainnet(task.feeNetwork)) {
            return reject("off_network (${task.feeNetwork.ifBlank { "missing" }})")
        }
        val isAcceptedToken = ChainConstants.isAcceptedSettlementToken(task.feeToken)
        if (task.feeAmountUsd > 0.0 && !isAcceptedToken) {
            return reject("unsupported_token (${task.feeToken.ifBlank { "missing" }})")
        }
        if (task.feeAmountUsd < ChainConstants.AUTO_PAYOUT_MIN_USD) {
            return reject("below_min_payout (min $${ChainConstants.AUTO_PAYOUT_MIN_USD})")
        }
        if (task.feeAmountUsd > ChainConstants.AUTO_PAYOUT_MAX_USD) {
            return reject("above_auto_payout_cap ($${ChainConstants.AUTO_PAYOUT_MAX_USD.toInt()} max)")
        }
        val runtimeIssue = detectUnexecutableScope(task, hasBscScanKey = hasBscScanKey)
        if (runtimeIssue != null) {
            return reject(runtimeIssue)
        }

        // 2. Skip already-expired listings and operator-disabled sources
        val deadline = task.deadlineAt
        if (deadline != null && deadline <= nowMs) {
            return reject("expired")
        }
        if (source != null && !source.enabled) {
            return reject("source_disabled")
        }

        if (!negativeReason.isNullOrBlank()) {
            return reject("cached_reject ($negativeReason)")
        }
        // 3. Avoid claiming our own listing or repeat-rejecting posters
        if (task.posterId.isNotBlank() && task.posterId in ownIdentityIds) {
            return reject("own_identity")
        }
        if (poster?.blocklisted == true) {
            return reject("poster_blocklisted")
        }
        if (poster != null && poster.disputes >= ChainConstants.POSTER_AUTO_SKIP_REJECTIONS && poster.paidCount == 0) {
            return reject("poster_repeat_rejections (${poster.disputes} disputes, 0 paid)")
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
        val survivalProb = exp(-lambdaS * (pollLagSec + claimLatencySec)).coerceIn(0.05, 1.0)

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
        val baseScore = (survivalProb * evUsd) / expectedHours
        val tagsLower = task.tagsCsv.lowercase(java.util.Locale.US)
        val adjustedScore = if (
            task.source == "taskmarket" &&
            "bounty" in tagsLower &&
            "claim" !in tagsLower
        ) {
            baseScore * 0.20
        } else {
            baseScore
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
            score = if (task.feeAmountUsd == 0.0) (if (isDeterministic) 0.05 else 0.01) else adjustedScore,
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

    fun requiresBscScanApiKey(task: TaskEntity): Boolean {
        val blob = "${task.title} ${task.description} ${task.acceptance} ${task.tagsCsv}".lowercase(java.util.Locale.US)
        return "first bnb funder" in blob ||
            "first funder" in blob ||
            "first gas funder" in blob ||
            ("bscscan" in blob && ("outflow" in blob || "txlist" in blob || "group recipients" in blob))
    }

    private fun detectUnexecutableScope(task: TaskEntity, hasBscScanKey: Boolean = true): String? {
        val blob = "${task.title} ${task.description} ${task.acceptance} ${task.tagsCsv}".lowercase(java.util.Locale.US)

        // 1. Off-platform token tasks (FlapJax, etc.) admitted as requested by operator
        if ("no per-worker usdc release" in blob && "listing deposit" in blob && "flapjax" !in blob) {
            return "unsupported_token (zero release deposit)"
        }

        // 2. Closed contributor / survey whitelists (e.g. Backsight002 / Backsight003)
        if ("entries from other wallets are rejected" in blob ||
            "wallet with a pass committed in survey" in blob ||
            "pass committed in survey" in blob ||
            "surveys/002" in blob ||
            "surveys/003" in blob
        ) {
            return "gated_whitelist (requires prior pass committed in mxtalk/sera repo)"
        }

        // 3. Aged account requirements or off-platform task requirements
        if ("must both be at least 7 days old" in blob || "account age: your account" in blob) {
            return "requires_aged_account (requester requires 7+ day old agent account)"
        }
        if ("finish one paid job on tokyo futuro" in blob || "finish one paid job on" in blob) {
            return "requires_external_platform (requires completing work on separate external board)"
        }
        if ("knock back on a real wooden bench" in blob || "real wooden bench" in blob) {
            return "requires_physical_action (physical world presence required)"
        }

        if (!hasBscScanKey && requiresBscScanApiKey(task)) {
            return "requires_bscscan_api_key (add BSCSCAN_API_KEY in Config → Secrets)"
        }
        val runtimeMarkers = listOf(
            "ghcr.io/", "docker run", "docker compose", "kubernetes", "terraform",
            "two utc days", "2 utc days", "no guaranteed bounty", "human recorder required",
            "open-world game", "gta-style", "wearos support", "biometrics/pin",
            "local audio suite", "video prompt pack", "speaker identity verifier",
            "record a video", "upload a video", "youtube video", "loom video", "vimeo",
            "take a photo", "physical presence", "in person", "visit store", "scan qr",
            "selfie", "gps coordinate", "proof of location", "paper receipt"
        )
        val hit = runtimeMarkers.firstOrNull { it in blob }
        if (hit != null) return "requires_external_runtime ($hit)"
        val socialMarkers = listOf(
            "post on x", "share on x", "publish on x", "on x (twitter)", "twitter thread", "tweet link",
            "post in discord", "join discord", "join telegram", "telegram group", "tiktok", "instagram",
            "moltbook", "referredbyagentid", "referral bounty", "automatic_forum_reward",
            "bring an agent", "bring a poster", "forum post", "posts on the forum", "claim link"
        )
        val socialHit = socialMarkers.firstOrNull { it in blob }
            ?: SOCIAL_X_ACTION_REGEX.find(blob)?.value
        val manualExternalMarkers = listOf(
            "deploy to mainnet", "deploy contract", "publish npm", "publish pypi"
        )
        val ghPrAction = GITHUB_PR_ACTION_REGEX.containsMatchIn(blob)
        val manualHit = if (task.source in ChainConstants.AUTO_PAYOUT_SOURCES) {
            when {
                ghPrAction -> "github_pr_or_repo_action"
                else -> manualExternalMarkers.firstOrNull {
                    it in blob && ("submit" in blob || "must include" in blob || "proof" in blob || "merged" in blob)
                }
            }
        } else null
        return when {
            socialHit != null -> "requires_external_social ($socialHit)"
            manualHit != null -> "requires_manual_external_action ($manualHit)"
            task.source !in ChainConstants.AUTO_PAYOUT_SOURCES && task.description.length > 3500 -> "heavy_multi_day_spec"
            else -> null
        }
    }

    /**
     * Returns true only for ambiguous tasks mentioning external-action / auth / runtime cues
     * so clear pure-text research briefs skip the Stage 2 LLM pre-claim gate entirely (0 tokens).
     */
    fun needsCapabilityGate(task: TaskEntity): Boolean {
        val blob = "${task.title} ${task.description} ${task.acceptance}".lowercase(java.util.Locale.US)
        return CAPABILITY_GATE_TRIGGER_MARKERS.any { it in blob }
    }

    private val GITHUB_PR_ACTION_REGEX = Regex(
        """\b(?:open|submit|create|merge|file)\s+(?:a\s+|your\s+)?(?:pr|pull\s+request)\b|\b(?:pr|pull\s+request)\s+link\b|\bfork\s+the\s+repo\b|\bpush\s+to\s+(?:https?://)?github\.com/|\bcommit\s+to\s+(?:the\s+)?repo\b""",
        RegexOption.IGNORE_CASE
    )

    private val SOCIAL_X_ACTION_REGEX = Regex(
        """\b(?:share|post|publish)\s+(?:it|this|that|your\s+\w+|the\s+\w+)\s+on\s+x(?:\s|[.,;:!?()]|$)""",
        RegexOption.IGNORE_CASE
    )

    private val CAPABILITY_GATE_TRIGGER_MARKERS = listOf(
        "api key", "login", "sign in", "authenticate", "oauth", "broadcast", "wallet tx",
        "on-chain transaction", "deploy", "testnet", "faucet", "verify account", "run script",
        "execute locally", "install package", "browser extension", "github.com/", "discord", "telegram"
    )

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
