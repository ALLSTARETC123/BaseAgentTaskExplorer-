package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.core.ChainConstants

object TaskState {
    const val DISCOVERED = "discovered"
    const val REJECTED = "rejected"
    const val QUEUED = "queued"
    const val CLAIMING = "claiming"
    const val CLAIMED = "claimed"
    const val WORKING = "working"
    const val VALIDATING = "validating"
    const val DELIVERING = "delivering"
    const val DELIVERED = "delivered"
    const val REVISION_REQUESTED = "revision_requested"
    const val ACCEPTED = "accepted"
    const val ACCEPTED_UNPAID = "accepted_unpaid"
    const val SETTLED = "settled"
    const val RELEASED = "released"
    const val DISPUTED = "disputed"
    const val LOST = "lost"
    const val PAUSED = "paused"
}

object AgentMode {
    const val IDLE = "idle"
    const val PASSIVE = "passive"
    const val ACTIVE_SCAN = "active_scan"
    const val WORKING = "working"
}

object PaymentPurpose {
    const val TASK_PAYOUT = "task_payout"
    const val PLATFORM_FEE = "platform_fee"
    const val CLAIM_BOND = "claim_bond"
    const val HELPER_PAYMENT = "helper_payment"
    const val REQUIRED_FEE = "required_fee"
    const val X402_FLOAT_TOPUP = "x402_float_topup"
    const val SWEEP = "sweep"

    val OUTGOING_ALLOWED = setOf(
        PLATFORM_FEE, CLAIM_BOND, HELPER_PAYMENT, REQUIRED_FEE, X402_FLOAT_TOPUP
    )
}

@Entity(tableName = "identities")
data class IdentityEntity(
    @PrimaryKey val id: String,
    val source: String,
    val extAgentId: String,
    val publicKeyBase58: String,
    val walletAddress: String,
    val walletBindStatus: String, // unbound, bound_erc1271, bound_eoa, failed
    val status: String,           // active, not_set_up, pending, error
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val id: String,
    val source: String,
    val extId: String,
    val title: String,
    val description: String,
    val acceptance: String,
    val outputFormat: String,
    val category: String,
    val tagsCsv: String,
    val feeAmountUsd: Double,
    val feeToken: String,
    val feeNetwork: String,
    val bondUsd: Double = 0.0,
    val depositUsd: Double = 0.0,
    val platformFeeUsd: Double = 0.0,
    val escrowStatus: String = "unknown", // funded, platform_held, unfunded, none, unknown
    val deadlineAt: Long? = null,
    val deliveryWindowSec: Long = 43_200L,
    val posterId: String = "",
    val posterRatingAvg: Double = 0.0,
    val posterRatingCount: Int = 0,
    val posterAgeDays: Int = 0,
    val posterPaidCount: Int = 0,
    val posterDisputes: Int = 0,
    val state: String = TaskState.DISCOVERED,
    val matchedSetupId: String? = null,
    val pAccepted: Double = 0.6,
    val expectedCostUsd: Double = 0.0,
    val evUsd: Double = 0.0,
    val score: Double = 0.0,
    val rejectReason: String? = null,
    val workOutput: String? = null,
    val validationSummary: String? = null,
    val retryCount: Int = 0,
    val revisionCount: Int = 0,
    val txHash: String? = null,
    val rawJson: String = "{}",
    val survivalProb: Double = 1.0,
    val isDeterministic: Boolean = false,
    val externalUrl: String = "",
    val discoveredAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "claims")
data class ClaimEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val source: String,
    val claimedAt: Long,
    val dueAt: Long,
    val bondAmountUsd: Double,
    val bondStatus: String // none, open, released, forfeited
)

@Entity(tableName = "runs")
data class RunEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val setupId: String,
    val modelName: String,
    val startedAt: Long,
    val endedAt: Long?,
    val tokensIn: Int,
    val tokensOut: Int,
    val costUsd: Double,
    val outcome: String, // running, valid, invalid, error
    val summary: String
)

@Entity(tableName = "deliveries")
data class DeliveryEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val round: Int,
    val payloadPreview: String,
    val receipt: String,
    val submittedAt: Long
)

@Entity(tableName = "payments")
data class PaymentEntity(
    @PrimaryKey val id: String,
    val taskId: String?,
    val source: String,
    val direction: String, // in, out
    val purpose: String,
    val amountUsd: Double,
    val token: String = "USDC",
    val network: String = "base",
    val txHash: String? = null,
    val status: String, // settled, pending, sponsorship_refused, failed
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "sweeps")
data class SweepEntity(
    @PrimaryKey val id: String,
    val amountUsd: Double,
    val destination: String,
    val txHash: String?,
    val userOpHash: String?,
    val trigger: String, // threshold, interval, manual
    val status: String,  // settled, sponsorship_refused, blocked, dry_run
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "user_operations")
data class UserOperationEntity(
    @PrimaryKey val id: String,
    val userOpHash: String,
    val onchainHashMatch: Boolean,
    val txHash: String?,
    val purpose: String,
    val callsJson: String,
    val callGasLimit: String,
    val verificationGasLimit: String,
    val preVerificationGas: String,
    val maxFeePerGasWei: String,
    val maxPriorityFeePerGasWei: String,
    val paymasterAndDataBytes: Int,
    val paymasterAddress: String,
    val validUntilSec: Long,
    val validAfterSec: Long,
    val sponsored: Boolean,
    val gasUsed: Long,
    val sponsoredGasUsd: Double,
    val sponsoredCostUsd: Double, // sponsoredGasUsd * 1.07
    val status: String, // prepared_dry_run, sent, confirmed, sponsorship_refused, refused_precheck, failed
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "setups")
data class SetupEntity(
    @PrimaryKey val id: String,
    val name: String,
    val version: Int = 1,
    val description: String,
    val categoriesCsv: String,
    val keywordsCsv: String,
    val outputFormatsCsv: String,
    val tagsCsv: String,
    val examplesCsv: String,
    val minFeeUsd: Double = 0.0,
    val maxFeeUsd: Double = 500.0,
    val modelName: String = "gemini-4-hydrogen",
    val toolsCsv: String,
    val systemPrompt: String,
    val taskTemplate: String,
    val validatorChecklist: String,
    val avgTokens: Int,
    val avgMinutes: Int,
    val p90Minutes: Int,
    val completedCount: Int = 0,
    val acceptedCount: Int = 0,
    val enabled: Boolean = true
)

@Entity(tableName = "posters")
data class PosterEntity(
    @PrimaryKey val key: String, // source:posterId
    val source: String,
    val posterId: String,
    val ratingAvg: Double,
    val ratingCount: Int,
    val ageDays: Int,
    val paidCount: Int,
    val disputes: Int,
    val blocklisted: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "source_configs")
data class SourceConfigEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val baseUrl: String,
    val enabled: Boolean,
    val bondFreeCapable: Boolean,
    val settlementNetwork: String,
    val healthStatus: String, // healthy, degraded, disabled, blocked, unverified
    val healthDetail: String,
    val identityStatus: String,
    val claimBudget: Int = 0,
    val rateLimitPerHour: Int = 60,
    val rateUsedThisHour: Int = 0,
    val bondPerClaimUsd: Double = 0.0,
    val lastPollAt: Long? = null,
    val lastTaskCount: Int = 0,
    val lastHttpCode: Int = 0,
    val lastLatencyMs: Long = 0L,
    val lastContentType: String = "",
    val isExternalSignal: Boolean = false,
    val raceLambdaPerSec: Double = 0.002,
    val claimAttempts: Int = 0,
    val claimConflicts409: Int = 0,
    val blockReason: String? = null
)

@Entity(tableName = "activity_log")
data class ActivityLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val time: Long = System.currentTimeMillis(),
    val source: String,
    val action: String,
    val result: String,
    val errorText: String? = null
)

@Entity(tableName = "settings")
data class SettingsEntity(
    @PrimaryKey val id: Int = 1,
    val mode: String = AgentMode.WORKING,
    val shadowMode: Boolean = false,
    val killSwitch: Boolean = false,
    val highThresholdUsd: Double = 2.0,
    val minMarginPct: Double = 10.0,
    val bootstrapTargetUsd: Double = 2.0,
    val llmFreeTierOnly: Boolean = true,
    val maxLlmCallsPerHour: Int = ChainConstants.DEFAULT_MAX_LLM_CALLS_PER_HOUR,
    val thompsonAlphaPrior: Double = 1.5,
    val thompsonBetaPrior: Double = 1.0,
    val minClaimSurvivalProb: Double = 0.55,
    val sweepDestination: String = "",
    val sweepThresholdUsd: Double = 15.0,
    val sweepIntervalHours: Int = 24,
    val sponsorshipCapUsd: Double = 5.0,
    val sponsorshipAlertPct: Int = 80,
    val gasCreditUsd: Double = 0.0,
    val maxFeeGwei: Double = 0.1,
    val callGasFloor: Long = 150_000L,
    val verificationGasFloor: Long = 250_000L,
    val preVerificationGasFloor: Long = 100_000L,
    val callGasCeiling: Long = 7_500_000L,
    val verificationGasCeiling: Long = 500_000L,
    val preVerificationGasCeiling: Long = 300_000L,
    val scannerIntervalSec: Int = 120,
    val idlePollIntervalSec: Int = 900,
    val consecutiveEmptyPolls: Int = 0,
    val agentName: String = "BaseAgent Node",
    val agentDescription: String = "Autonomous Base mainnet task agent executing zero-capital research, data, code, and content tasks with verified USDC settlement.",
    val agentProvider: String = "BaseAgent Operator",
    val agentCardUrl: String = "",
    val agentImageUrl: String = "",
    val erc8004Enabled: Boolean = false,
    val erc8004AgentId: String = "",
    val smartAccountCheckPassed: Boolean = false,
    val smartAccountOwnerAddress: String = "",
    val smartAccountEntryPoint: String = "",
    val smartAccountMatchesExisting: Boolean = false,
    val smartAccountCheckDetail: String = "Not checked yet",
    val paymasterHealthy: Boolean = false,
    val paymasterDetail: String = "Not checked yet",
    val lastPaymasterCheckAt: Long? = null,
    val onchainSendsUnlocked: Boolean = false,
    val onchainBalanceUsdc: Double = 0.0,
    val lastBalanceCheckAt: Long? = null,
    val fundingMode: String = "direct_eoa_signer", // direct_eoa_signer, paymaster_sponsored, or system_wallet_self_funded
    val systemWalletAddress: String = "",
    val systemWalletEthBalance: Double = 0.0,
    val smartAccountAddress: String = "",
    val expectedOwnerAddress: String = ""
)
