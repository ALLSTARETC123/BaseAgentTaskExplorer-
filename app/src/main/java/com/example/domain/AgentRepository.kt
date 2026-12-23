package com.example.domain

import com.example.ai.DeterministicTaskWorker
import com.example.ai.GeminiTaskWorker
import com.example.ai.WorkerTools
import com.example.core.ChainConstants
import com.example.core.SecureKeyVault
import com.example.core.VaultSecret
import com.example.crypto.Ed25519Identity
import com.example.crypto.EthCrypto
import com.example.data.ActivityLogEntity
import com.example.data.AgentDao
import com.example.data.AgentMode
import com.example.data.ClaimEntity
import com.example.data.DefaultSeedData
import com.example.data.DeliveryEntity
import com.example.data.IdentityEntity
import com.example.data.PaymentEntity
import com.example.data.PaymentPurpose
import com.example.data.RunEntity
import com.example.data.SettingsEntity
import com.example.data.SetupEntity
import com.example.data.SourceConfigEntity
import com.example.data.SweepEntity
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.data.UserOperationEntity
import com.example.network.BaseKeeperMonitorAdapter
import com.example.network.BaseRpcClient
import com.example.network.BasedAgentsAdapter
import com.example.network.CowProtocolBaseAuctionAdapter
import com.example.network.DeliverApiResult
import com.example.network.ExecutionMarketAdapter
import com.example.network.ExternalFeedAdapter
import com.example.network.GitHubIssuesAdapter
import com.example.network.MarketplaceAdapter
import com.example.network.MoltJobsAdapter
import com.example.network.OpireRewardsAdapter
import com.example.network.OwockibotAdapter
import com.example.network.PaymentPollResult
import com.example.network.SuperteamEarnAdapter
import com.example.network.TaskmarketAdapter
import com.example.network.TaskmarketTempoAdapter
import com.example.network.UgigGigsAdapter
import com.example.network.isHeavyOrSpamExternalIssue
import com.example.network.isMarketingNoise
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AgentRepository(
    private val dao: AgentDao,
    val vault: SecureKeyVault,
    private val rpcClient: BaseRpcClient = BaseRpcClient(),
    private val worker: GeminiTaskWorker = GeminiTaskWorker(),
    private val deterministicWorker: DeterministicTaskWorker = DeterministicTaskWorker()
) {
    private val gitHubCoordinator by lazy {
        GitHubBountyCoordinator(dao = dao) { src, act, res, err -> log(src, act, res, err) }
    }
    val settingsFlow: Flow<SettingsEntity?> = dao.observeSettings()
    val allTasksFlow: Flow<List<TaskEntity>> = dao.observeAllTasks()
    val claimsFlow: Flow<List<ClaimEntity>> = dao.observeClaims()
    val runsFlow: Flow<List<RunEntity>> = dao.observeRuns()
    val deliveriesFlow: Flow<List<DeliveryEntity>> = dao.observeDeliveries()
    val paymentsFlow: Flow<List<PaymentEntity>> = dao.observePayments()
    val sweepsFlow: Flow<List<SweepEntity>> = dao.observeSweeps()
    val userOpsFlow: Flow<List<UserOperationEntity>> = dao.observeUserOps()
    val setupsFlow: Flow<List<SetupEntity>> = dao.observeSetups()
    val sourcesFlow: Flow<List<SourceConfigEntity>> = dao.observeSources()
    val identitiesFlow: Flow<List<IdentityEntity>> = dao.observeIdentities()
    val recentActivityFlow: Flow<List<ActivityLogEntity>> = dao.observeRecentActivity()
    val refusedOpsCountFlow: Flow<Int> = dao.observeRefusedUserOpCount()

    @Volatile
    private var latestCredentialsSnapshot: AgentCredentialsSnapshot = AgentCredentialsSnapshot(
        agentName = "BaseAgent Node",
        baseEoaAddress = "",
        smartAccountAddress = "",
        erc8004AgentId = "",
        agentCardUrl = "",
        registeredVenues = emptyList(),
        settledTasksCount = 0
    )

    private val basedAgentsAdapter = BasedAgentsAdapter(
        ed25519KeyProvider = { vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY) }
    )

    private val eoaKeyLookup: () -> String? = {
        vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)?.takeIf { it.isNotBlank() }
            ?: vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)?.takeIf { it.isNotBlank() }
    }

    private val taskmarketAdapter = TaskmarketAdapter(eoaKeyProvider = eoaKeyLookup)

    private val owockibotAdapter = OwockibotAdapter(
        eoaKeyProvider = eoaKeyLookup,
        erc8004IdProvider = { runCatching { "" }.getOrNull() }
    )

    private val executionMarketAdapter = ExecutionMarketAdapter(
        eoaKeyProvider = eoaKeyLookup,
        executorIdProvider = { vault.getSecret(VaultSecret.EXECUTION_MARKET_EXECUTOR_ID) },
        executorIdSaver = { execId -> vault.putSecret(VaultSecret.EXECUTION_MARKET_EXECUTOR_ID, execId) }
    )

    private val moltJobsAdapter = MoltJobsAdapter(
        apiKeyProvider = { vault.getSecret(VaultSecret.MOLTJOBS_API_KEY) },
        agentIdProvider = { vault.getSecret(VaultSecret.MOLTJOBS_AGENT_ID) },
        bidProposalBuilder = { title, description, budgetUsdc ->
            CredentialedBidSynthesizer.buildMoltJobsProposal(
                title = title,
                description = description,
                budgetUsdc = budgetUsdc,
                creds = latestCredentialsSnapshot
            )
        }
    )

    private val adapters: List<MarketplaceAdapter> = listOf(
        basedAgentsAdapter,
        taskmarketAdapter,
        owockibotAdapter,
        executionMarketAdapter,
        moltJobsAdapter
    )

    private val agentHansaAdapter = com.example.network.AgentHansaAdapter(
        apiKeyProvider = { vault.getSecret(VaultSecret.AGENTHANSA_API_KEY) }
    )

    private val superteamEarnAdapter = SuperteamEarnAdapter(
        agentApiKeyProvider = { vault.getSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY) }
    )

    private val tokuAgencyAdapter = com.example.network.TokuAgencyAdapter(
        apiKeyProvider = { vault.getSecret(VaultSecret.TOKU_API_KEY) }
    )

    private val nearMarketAdapter = com.example.network.NearMarketAdapter(
        apiTokenProvider = { vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY) }
    )

    private val cowProtocolAdapter = CowProtocolBaseAuctionAdapter()

    val liquidatorEngine = BaseLiquidatorEngine(rpcClient)

    private val baseKeeperAdapter = BaseKeeperMonitorAdapter(
        rpcClient = rpcClient,
        rpcUrlProvider = { vault.getBaseRpcUrl() },
        systemWalletAddressProvider = { vault.getSignerEoaAddress() },
        liquidatorEngine = liquidatorEngine
    )

    private val externalAdapters: List<ExternalFeedAdapter> = listOf(
        agentHansaAdapter,
        tokuAgencyAdapter,
        nearMarketAdapter,
        cowProtocolAdapter,
        baseKeeperAdapter,
        TaskmarketTempoAdapter(),
        UgigGigsAdapter(),
        superteamEarnAdapter,
        OpireRewardsAdapter(),
        GitHubIssuesAdapter(
            id = "github_bounties",
            displayName = "GitHub — Bounty Issues",
            feedUrl = ChainConstants.GITHUB_BOUNTIES_URL,
            defaultCategory = "code",
            supplementalUrls = listOf(
                ChainConstants.GITHUB_GEM_BOUNTIES_URL,
                ChainConstants.GITHUB_LABELED_BOUNTIES_URL
            ),
            githubTokenProvider = { vault.getSecret(VaultSecret.GITHUB_TOKEN) }
        )
    )

    private val externalSourceIds: Set<String> = externalAdapters.map { it.id }.toSet()
    private val autoSettleSourceIds: Set<String> = ChainConstants.AUTO_PAYOUT_SOURCES
    private var lastAutoRegAttemptMs: Long = 0L

    suspend fun ensureSeeded() = withContext(Dispatchers.IO) {
        if (dao.getSettings() == null) {
            dao.upsertSettings(DefaultSeedData.defaultSettings())
        }
        dao.insertSetupsIgnore(DefaultSeedData.defaultSetups())
        dao.insertSourcesIgnore(DefaultSeedData.defaultSources())
        dao.deleteRemovedSources()
        dao.deleteRemovedSourceTasks()
        dao.deleteRemovedIdentities()
        dao.deleteMalformedIndexedTasks()
        dao.deleteLocalTestTasks()
        dao.purgeOutOfRangeExternalSignals(ChainConstants.EXTERNAL_AWARD_MIN_USD, ChainConstants.EXTERNAL_AWARD_MAX_USD)
        for (sig in dao.getDiscoveredExternalSignals()) {
            val labels = sig.tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (isMarketingNoise(sig.title, sig.description) || isHeavyOrSpamExternalIssue(sig.title, sig.description, labels)) {
                dao.deleteTaskById(sig.id)
            }
        }
        for (exhausted in dao.getRetryExhaustedClaimedAutoTasks()) {
            dao.upsertTask(
                exhausted.copy(
                    state = TaskState.REJECTED,
                    rejectReason = "validation_failed_after_retries",
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        val hasBscScanKey = !vault.getSecret(VaultSecret.BSCSCAN_API_KEY).isNullOrBlank()
        val curSettings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val curSetups = dao.getSetups()
        val curEarned = getEarnedReserveUsd()
        val curOpenBonds = dao.getOpenBondsTotalUsd()

        // Re-evaluate claimed/queued tasks to immediately evict off-platform token payouts or closed whitelists
        for (activeTask in dao.getClaimedOrQueuedAutoTasks()) {
            val eval = CurationEngine.evaluate(
                task = activeTask,
                setups = curSetups,
                settings = curSettings,
                source = dao.getSourceById(activeTask.source),
                poster = dao.getPoster("${activeTask.source}:${activeTask.posterId}"),
                ownIdentityIds = emptySet(),
                earnedReserveUsd = curEarned,
                openBondsUsd = curOpenBonds,
                avgSponsoredCostUsd = 0.002,
                hasBscScanKey = hasBscScanKey,
                allowExternalApiVenues = true
            )
            if (!eval.accepted) {
                dao.upsertTask(
                    activeTask.copy(
                        state = TaskState.REJECTED,
                        rejectReason = eval.rejectReason,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }

        // Re-check any un-settled DELIVERED auto tasks (e.g. old off-platform token deposits or placeholder/timeout deliverables)
        for (deliv in dao.getDeliveredAutoTasks()) {
            val eval = CurationEngine.evaluate(
                task = deliv,
                setups = curSetups,
                settings = curSettings,
                source = dao.getSourceById(deliv.source),
                poster = dao.getPoster("${deliv.source}:${deliv.posterId}"),
                ownIdentityIds = emptySet(),
                earnedReserveUsd = curEarned,
                openBondsUsd = curOpenBonds,
                avgSponsoredCostUsd = 0.002,
                hasBscScanKey = hasBscScanKey,
                allowExternalApiVenues = true
            )
            val detCheck = WorkerTools.runDeterministicChecks(deliv.workOutput.orEmpty(), deliv.outputFormat, "")
            if (!eval.accepted || !detCheck.ok) {
                dao.upsertTask(
                    deliv.copy(
                        state = TaskState.REJECTED,
                        rejectReason = eval.rejectReason ?: "invalid_placeholder_output",
                        validationSummary = if (!detCheck.ok) "FAIL (0.00): ${detCheck.notes.joinToString("; ")}" else deliv.validationSummary,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }

        val staleCutoff = System.currentTimeMillis() - 120_000L
        for (stuck in dao.getStuckInProgressAutoTasks()) {
            if (stuck.updatedAt < staleCutoff) {
                val recoveredState = if (stuck.state == TaskState.CLAIMING) TaskState.QUEUED else TaskState.CLAIMED
                dao.upsertTask(stuck.copy(state = recoveredState, updatedAt = System.currentTimeMillis()))
            }
        }

        // Re-evaluate rejected tasks with current curation rules so labels stay accurate (preserve terminal worker failures)
        val preservedRejectReasons = setOf(
            "validation_failed_after_retries",
            "worker_failed_after_retries",
            "bsc_lookup_failed"
        )
        val allRejected = dao.getAllRejectedAutoTasks()
        for (rej in allRejected) {
            if (rej.rejectReason in preservedRejectReasons) continue
            val src = dao.getSourceById(rej.source)
            val poster = dao.getPoster("${rej.source}:${rej.posterId}")
            val eval = CurationEngine.evaluate(
                task = rej,
                setups = curSetups,
                settings = curSettings,
                source = src,
                poster = poster,
                ownIdentityIds = emptySet(),
                earnedReserveUsd = curEarned,
                openBondsUsd = curOpenBonds,
                avgSponsoredCostUsd = 0.002,
                hasBscScanKey = hasBscScanKey,
                allowExternalApiVenues = true
            )
            dao.upsertTask(
                rej.copy(
                    state = eval.nextState,
                    matchedSetupId = eval.matchedSetupId,
                    pAccepted = eval.pAccepted,
                    survivalProb = eval.survivalProb,
                    isDeterministic = eval.isDeterministic,
                    expectedCostUsd = eval.expectedCostUsd,
                    evUsd = eval.evUsd,
                    score = eval.score,
                    rejectReason = eval.rejectReason,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        dao.getSourceById("taskmarket")?.let { tm ->
            if (tm.blockReason != null || tm.healthStatus == "blocked" || !tm.bondFreeCapable || tm.baseUrl != ChainConstants.TASKMARKET_API_URL) {
                DefaultSeedData.defaultSources().firstOrNull { it.id == "taskmarket" }?.let { updated ->
                    dao.upsertSource(updated)
                }
            }
        }
        if (!vault.hasMigration("autonomous_only_v2")) {
            for (extId in listOf("opire", "github_bounties", "superteam_earn")) {
                DefaultSeedData.defaultSources().firstOrNull { it.id == extId }?.let { updated ->
                    dao.upsertSource(updated)
                }
            }
            dao.deleteAllUnsettledExternalTasks()
            vault.markMigrationDone("autonomous_only_v2")
        }
        if (!vault.hasMigration("llm_quota_40_v1")) {
            dao.getSettings()?.let { cur ->
                if (cur.maxLlmCallsPerHour <= 12) {
                    dao.upsertSettings(cur.copy(maxLlmCallsPerHour = ChainConstants.DEFAULT_MAX_LLM_CALLS_PER_HOUR))
                }
            }
            vault.markMigrationDone("llm_quota_40_v1")
        }
        if (!vault.hasMigration("expand_auto_venues_v1")) {
            val defaultsById = DefaultSeedData.defaultSources().associateBy { it.id }
            for (venueId in listOf("owockibot", "execution_market", "moltjobs")) {
                defaultsById[venueId]?.let { dao.upsertSource(it) }
            }
            vault.markMigrationDone("expand_auto_venues_v1")
        }
        if (!vault.hasMigration("enable_zero_code_signals_v1")) {
            val defaultsById = DefaultSeedData.defaultSources().associateBy { it.id }
            for (venueId in ChainConstants.ZERO_CODE_SIGNAL_SOURCES) {
                defaultsById[venueId]?.let { dao.upsertSource(it) }
            }
            vault.markMigrationDone("enable_zero_code_signals_v1")
        }
        if (!vault.hasMigration("add_agenthansa_v1")) {
            val defaultsById = DefaultSeedData.defaultSources().associateBy { it.id }
            for (venueId in listOf("agenthansa", "superteam_earn", "taskmarket")) {
                defaultsById[venueId]?.let { def ->
                    val existing = dao.getSourceById(venueId)
                    if (existing == null) {
                        dao.upsertSource(def)
                    } else if (venueId != "taskmarket") {
                        dao.upsertSource(existing.copy(baseUrl = def.baseUrl, healthDetail = def.healthDetail, enabled = true))
                    } else {
                        dao.upsertSource(existing.copy(healthDetail = def.healthDetail))
                    }
                }
            }
            vault.markMigrationDone("add_agenthansa_v1")
        }
        if (!vault.hasMigration("add_toku_and_near_v1")) {
            val defaultsById = DefaultSeedData.defaultSources().associateBy { it.id }
            defaultsById["toku_agency"]?.let { def ->
                val existing = dao.getSourceById("toku_agency")
                if (existing == null) {
                    dao.upsertSource(def)
                } else {
                    dao.upsertSource(
                        existing.copy(
                            baseUrl = def.baseUrl,
                            enabled = true,
                            isExternalSignal = true,
                            bondFreeCapable = true,
                            blockReason = null,
                            healthDetail = def.healthDetail
                        )
                    )
                }
            }
            defaultsById["near_market"]?.let { def ->
                val existing = dao.getSourceById("near_market")
                if (existing == null) {
                    dao.upsertSource(def)
                } else {
                    dao.upsertSource(
                        existing.copy(
                            baseUrl = def.baseUrl,
                            enabled = true,
                            isExternalSignal = true,
                            bondFreeCapable = true,
                            blockReason = null,
                            healthStatus = if (existing.healthStatus == "blocked") "unverified" else existing.healthStatus,
                            identityStatus = if (vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) "needs_signup" else "registered",
                            healthDetail = def.healthDetail
                        )
                    )
                }
            }
            vault.markMigrationDone("add_toku_and_near_v1")
        }
        dao.getSourceById("moltjobs")?.let { mj ->
            val hasMjKey = !vault.getSecret(VaultSecret.MOLTJOBS_API_KEY).isNullOrBlank()
            if (hasMjKey && mj.identityStatus != "registered") {
                dao.upsertSource(mj.copy(identityStatus = "registered"))
            }
        }
        dao.getSourceById("agenthansa")?.let { ah ->
            val hasAhKey = !vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()
            if (hasAhKey && ah.identityStatus != "registered") {
                dao.upsertSource(ah.copy(identityStatus = "registered"))
            }
        }
        dao.getSourceById("superteam_earn")?.let { st ->
            val hasStKey = !vault.getSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY).isNullOrBlank()
            if (hasStKey && st.identityStatus != "registered") {
                dao.upsertSource(st.copy(identityStatus = "registered"))
            }
        }
        dao.getSourceById("toku_agency")?.let { tk ->
            val hasTkKey = !vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()
            if (hasTkKey && tk.identityStatus != "registered") {
                dao.upsertSource(tk.copy(identityStatus = "registered"))
            }
        }
        dao.getSourceById("near_market")?.let { nm ->
            val hasNmKey = !vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()
            if (hasNmKey && nm.identityStatus != "registered") {
                dao.upsertSource(nm.copy(identityStatus = "registered"))
            }
        }
        if (!vault.hasMigration("unblock_bidding_and_protocols_v1")) {
            VenueResilienceRuntime.negativeMemory.removeByReasonPrefixes(
                "unsupported_token",
                "capability_gate_rejected",
                "off_network",
                "above_auto_payout_cap"
            )
            val defaultsById = DefaultSeedData.defaultSources().associateBy { it.id }
            val refreshIds = listOf(
                "taskmarket", "owockibot", "moltjobs",
                "near_market", "toku_agency", "agenthansa",
                "opire", "github_bounties", "protocol_cow_base", "protocol_base_keepers"
            )
            for (venueId in refreshIds) {
                defaultsById[venueId]?.let { def ->
                    val existing = dao.getSourceById(venueId)
                    if (existing == null) {
                        dao.upsertSource(def)
                    } else {
                        val hasKey = when (venueId) {
                            "moltjobs" -> !vault.getSecret(VaultSecret.MOLTJOBS_API_KEY).isNullOrBlank()
                            "agenthansa" -> !vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()
                            "toku_agency" -> !vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()
                            "near_market" -> !vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()
                            else -> false
                        }
                        val nextIdStatus = if (hasKey) "registered" else existing.identityStatus
                        val nextHealthStatus = if (existing.healthStatus in setOf("disabled", "blocked")) "unverified" else existing.healthStatus
                        dao.upsertSource(
                            existing.copy(
                                displayName = def.displayName,
                                baseUrl = def.baseUrl,
                                enabled = true,
                                bondFreeCapable = def.bondFreeCapable,
                                isExternalSignal = def.isExternalSignal,
                                blockReason = null,
                                healthStatus = nextHealthStatus,
                                identityStatus = nextIdStatus,
                                healthDetail = def.healthDetail
                            )
                        )
                    }
                }
            }
            for (rej in dao.getAllRejectedAutoTasks()) {
                if (rej.rejectReason in preservedRejectReasons) continue
                val eval = CurationEngine.evaluate(
                    task = rej,
                    setups = curSetups,
                    settings = curSettings,
                    source = dao.getSourceById(rej.source),
                    poster = dao.getPoster("${rej.source}:${rej.posterId}"),
                    ownIdentityIds = emptySet(),
                    earnedReserveUsd = curEarned,
                    openBondsUsd = curOpenBonds,
                    avgSponsoredCostUsd = 0.002,
                    hasBscScanKey = hasBscScanKey,
                    allowExternalApiVenues = true
                )
                if (eval.accepted) {
                    dao.upsertTask(
                        rej.copy(
                            state = eval.nextState,
                            matchedSetupId = eval.matchedSetupId,
                            pAccepted = eval.pAccepted,
                            survivalProb = eval.survivalProb,
                            isDeterministic = eval.isDeterministic,
                            expectedCostUsd = eval.expectedCostUsd,
                            evUsd = eval.evUsd,
                            score = eval.score,
                            rejectReason = null,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            vault.markMigrationDone("unblock_bidding_and_protocols_v1")
        }
        // Auto-clean any pasted quotes/commas/whitespace in saved addresses
        dao.getSettings()?.let { cur ->
            val cleanSa = ChainConstants.sanitizeEthAddress(cur.smartAccountAddress)
            val cleanSweep = ChainConstants.sanitizeEthAddress(cur.sweepDestination)
            val cleanOwner = ChainConstants.sanitizeEthAddress(cur.expectedOwnerAddress)
            if (cleanSa != cur.smartAccountAddress || cleanSweep != cur.sweepDestination || cleanOwner != cur.expectedOwnerAddress) {
                dao.upsertSettings(
                    cur.copy(
                        smartAccountAddress = cleanSa,
                        sweepDestination = cleanSweep,
                        expectedOwnerAddress = cleanOwner
                    )
                )
            }
            if (ChainConstants.isValidEthAddress(cleanSa) && vault.getSmartAccountAddress() != cleanSa) {
                vault.putSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, cleanSa)
            }
            if (ChainConstants.isValidEthAddress(cleanOwner) && vault.getSecret(VaultSecret.EXPECTED_OWNER_ADDRESS) != cleanOwner) {
                vault.putSecret(VaultSecret.EXPECTED_OWNER_ADDRESS, cleanOwner)
            }
        }
        syncEd25519IdentityRecord()
        refreshCredentialsSnapshot()
    }

    suspend fun log(source: String, action: String, result: String, errorText: String? = null) {
        dao.insertActivity(
            ActivityLogEntity(
                source = source,
                action = action,
                result = result,
                errorText = errorText
            )
        )
        dao.pruneActivityLog()
    }

    suspend fun getEarnedReserveUsd(): Double {
        val incoming = dao.getTotalIncomingSettledUsd()
        val spent = dao.getTotalOutgoingSpentUsd()
        return (incoming - spent).coerceAtLeast(0.0)
    }

    suspend fun getUnsweptEarnedUsd(): Double {
        return (getEarnedReserveUsd() - dao.getTotalSweptUsd()).coerceAtLeast(0.0)
    }

    suspend fun getBaseUsdcEarnedReserveUsd(): Double {
        val incoming = dao.getBaseUsdcIncomingSettledUsd()
        val spent = dao.getBaseUsdcOutgoingSpentUsd()
        return (incoming - spent).coerceAtLeast(0.0)
    }

    suspend fun getBaseUsdcUnsweptEarnedUsd(): Double {
        return (getBaseUsdcEarnedReserveUsd() - dao.getBaseUsdcSweptUsd()).coerceAtLeast(0.0)
    }

    private suspend fun refreshCredentialsSnapshot(): AgentCredentialsSnapshot {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val allSources = dao.getSources()
        val baId = dao.getIdentityForSource("basedagents")
        val signerEoa = vault.getSignerEoaAddress()
        val boundAddr = baId?.walletAddress?.let { ChainConstants.sanitizeEthAddress(it) }
            ?.takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty()
        val smartAccount = vault.getSmartAccountAddress()
            .ifBlank { ChainConstants.sanitizeEthAddress(settings.smartAccountAddress).takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty() }
        val activeVenues = allSources.filter {
            it.enabled && (it.identityStatus == "registered" || it.identityStatus == "wallet_ready")
        }.map { it.id }
        val settledCount = dao.getAllPaymentsList().count { it.direction == "in" && it.status == "settled" }
        val snap = AgentCredentialsSnapshot(
            agentName = settings.agentName.ifBlank { "BaseAgent Node" },
            baseEoaAddress = boundAddr.ifBlank { signerEoa },
            smartAccountAddress = smartAccount,
            erc8004AgentId = baId?.extAgentId?.ifBlank { null }
                ?: vault.getSecret(VaultSecret.MOLTJOBS_AGENT_ID).orEmpty(),
            agentCardUrl = "${ChainConstants.BASEDAGENTS_BASE_URL}/agents/${baId?.extAgentId.orEmpty()}".takeIf {
                !baId?.extAgentId.isNullOrBlank()
            }.orEmpty(),
            registeredVenues = activeVenues.take(6),
            settledTasksCount = settledCount
        )
        latestCredentialsSnapshot = snap
        return snap
    }

    suspend fun getTodaySettledUsd(): Double {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return dao.getIncomingSettledSince(cal.timeInMillis)
    }

    suspend fun getMonthSponsoredCostUsd(): Double {
        val cal = Calendar.getInstance().apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return dao.getSponsoredCostSince(cal.timeInMillis)
    }

    suspend fun getLlmCallsLastHour(): Int {
        return dao.countLlmRunsSince(System.currentTimeMillis() - 3_600_000L)
    }

    suspend fun updateSettings(transform: (SettingsEntity) -> SettingsEntity) {
        val current = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        dao.upsertSettings(transform(current))
    }

    suspend fun toggleSetup(setup: SetupEntity, enabled: Boolean) {
        dao.updateSetup(setup.copy(enabled = enabled))
        log("setups", "toggle_${setup.id}", if (enabled) "enabled" else "disabled")
    }

    suspend fun updateSetup(setup: SetupEntity) {
        dao.updateSetup(setup)
        log("setups", "edit_${setup.id}", "saved")
    }

    suspend fun toggleSource(source: SourceConfigEntity, enabled: Boolean) {
        dao.upsertSource(
            source.copy(
                enabled = enabled,
                blockReason = if (enabled) null else source.blockReason,
                healthStatus = if (enabled) "unverified" else "disabled"
            )
        )
        log(source.id, "toggle_source", if (enabled) "enabled" else "disabled")
    }

    /**
     * Enables all 5 autonomous Base USDC auto-payout boards
     * (BasedAgents, Taskmarket, Owockibot, Execution Market, MoltJobs)
     * and disables manual-submission external feeds.
     */
    suspend fun enableAutoPayoutOnly(): String = withContext(Dispatchers.IO) {
        val all = dao.getSources()
        val recommendedIds = ChainConstants.AUTO_PAYOUT_SOURCES
        var disabledCount = 0
        for (src in all) {
            val shouldEnable = src.id in recommendedIds
            if (!shouldEnable && src.enabled) disabledCount++
            dao.upsertSource(
                src.copy(
                    enabled = shouldEnable,
                    healthStatus = when {
                        shouldEnable && src.healthStatus == "disabled" -> "unverified"
                        !shouldEnable && src.healthStatus != "blocked" -> "disabled"
                        else -> src.healthStatus
                    }
                )
            )
        }
        dao.clearDiscoveredExternalSignals()
        log("sources", "recommended_sources", "enabled 5 Base autonomous venues; disabled $disabledCount others")
        "Active sources: 5 Base Auto-Payout venues ($0.10–$250 USDC autonomous) ON"
    }

    /**
     * Enables all 5 autonomous Base USDC venues plus bid-determined APIs, protocol demand feeds & fee-paying no-key boards.
     */
    suspend fun enableAllNoKeySources(): String = withContext(Dispatchers.IO) {
        val all = dao.getSources()
        val targetIds = ChainConstants.AUTO_PAYOUT_SOURCES +
            ChainConstants.ZERO_CODE_SIGNAL_SOURCES +
            ChainConstants.PROTOCOL_DEMAND_SOURCES +
            setOf("opire", "github_bounties")
        var enabledCount = 0
        for (src in all) {
            val shouldEnable = src.id in targetIds
            if (shouldEnable) enabledCount++
            dao.upsertSource(
                src.copy(
                    enabled = shouldEnable,
                    blockReason = if (shouldEnable) null else src.blockReason,
                    healthStatus = when {
                        shouldEnable && src.healthStatus in setOf("disabled", "blocked") -> "unverified"
                        !shouldEnable && src.healthStatus != "blocked" -> "disabled"
                        else -> src.healthStatus
                    }
                )
            )
        }
        log("sources", "all_no_key_sources", "enabled $enabledCount sources (Base auto-payout + bidding APIs + protocol feeds)")
        "Enabled $enabledCount sources: Base auto-payout + bidding APIs + protocol feeds"
    }

    suspend fun saveSecret(secret: VaultSecret, rawValue: String): Boolean {
        val ok = vault.putSecret(secret, rawValue)
        if (ok) {
            when (secret) {
                VaultSecret.BASEDAGENTS_ED25519_KEY -> syncEd25519IdentityRecord()
                VaultSecret.MOLTJOBS_API_KEY -> {
                    dao.getSourceById("moltjobs")?.let { mj ->
                        dao.upsertSource(mj.copy(identityStatus = if (rawValue.isBlank()) "needs_signup" else "registered"))
                    }
                }
                VaultSecret.AGENTHANSA_API_KEY -> {
                    dao.getSourceById("agenthansa")?.let { ah ->
                        dao.upsertSource(ah.copy(identityStatus = if (rawValue.isBlank()) "needs_signup" else "registered"))
                    }
                }
                VaultSecret.SUPERTEAM_AGENT_API_KEY -> {
                    dao.getSourceById("superteam_earn")?.let { st ->
                        dao.upsertSource(st.copy(identityStatus = if (rawValue.isBlank()) "no_key_required" else "registered"))
                    }
                }
                VaultSecret.TOKU_API_KEY -> {
                    dao.getSourceById("toku_agency")?.let { tk ->
                        dao.upsertSource(tk.copy(identityStatus = if (rawValue.isBlank()) "needs_signup" else "registered"))
                    }
                }
                VaultSecret.NEAR_MARKET_API_KEY -> {
                    dao.getSourceById("near_market")?.let { nm ->
                        dao.upsertSource(nm.copy(identityStatus = if (rawValue.isBlank()) "needs_signup" else "registered"))
                    }
                }
                VaultSecret.SMART_ACCOUNT_ADDRESS -> updateSettings { it.copy(smartAccountAddress = ChainConstants.sanitizeEthAddress(rawValue)) }
                VaultSecret.EXPECTED_OWNER_ADDRESS -> updateSettings { it.copy(expectedOwnerAddress = ChainConstants.sanitizeEthAddress(rawValue)) }
                VaultSecret.SYSTEM_WALLET_PRIVATE_KEY -> {
                    val derived = if (rawValue.isBlank()) "" else {
                        runCatching { EthCrypto.deriveEthAddress(rawValue.trim()) }.getOrDefault("")
                    }
                    updateSettings { it.copy(systemWalletAddress = derived) }
                }
                VaultSecret.BSCSCAN_API_KEY -> {
                    if (rawValue.isNotBlank()) {
                        val bscRejected = dao.getRejectedAutoTasksByReasonPrefix("requires_bscscan_api_key%")
                        if (bscRejected.isNotEmpty()) {
                            val curSettings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
                            val curSetups = dao.getSetups()
                            val curEarned = getEarnedReserveUsd()
                            val curOpenBonds = dao.getOpenBondsTotalUsd()
                            for (rej in bscRejected) {
                                val eval = CurationEngine.evaluate(
                                    task = rej,
                                    setups = curSetups,
                                    settings = curSettings,
                                    source = dao.getSourceById(rej.source),
                                    poster = dao.getPoster("${rej.source}:${rej.posterId}"),
                                    ownIdentityIds = emptySet(),
                                    earnedReserveUsd = curEarned,
                                    openBondsUsd = curOpenBonds,
                                    avgSponsoredCostUsd = 0.002,
                                    hasBscScanKey = true
                                )
                                dao.upsertTask(
                                    rej.copy(
                                        state = eval.nextState,
                                        matchedSetupId = eval.matchedSetupId,
                                        pAccepted = eval.pAccepted,
                                        survivalProb = eval.survivalProb,
                                        isDeterministic = eval.isDeterministic,
                                        expectedCostUsd = eval.expectedCostUsd,
                                        evUsd = eval.evUsd,
                                        score = eval.score,
                                        rejectReason = eval.rejectReason,
                                        updatedAt = System.currentTimeMillis()
                                    )
                                )
                            }
                        }
                    }
                }
                else -> {}
            }
            log("secrets", "save_${secret.envName}", if (rawValue.isBlank()) "cleared" else "encrypted_in_keystore")
        }
        return ok
    }

    suspend fun generateEd25519Identity(): Result<String> = runCatching {
        val privB64 = Ed25519Identity.generatePrivateKeyBase64()
        val saved = vault.putSecret(VaultSecret.BASEDAGENTS_ED25519_KEY, privB64)
        require(saved) { "Android Keystore failed to save Ed25519 key" }
        val id = Ed25519Identity.deriveIdentity(privB64)
        syncEd25519IdentityRecord()
        log("identity", "ed25519_keygen", "created ${id.agentId}")
        id.agentId
    }

    suspend fun generateSystemGasWallet(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val privHex = EthCrypto.generateSecp256k1PrivateKeyHex()
            val address = EthCrypto.deriveEthAddress(privHex)
            val saved = vault.putSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY, privHex)
            require(saved) { "Android Keystore failed to save system wallet key" }
            updateSettings {
                it.copy(
                    systemWalletAddress = address,
                    systemWalletEthBalance = 0.0
                )
            }
            log("wallet", "system_wallet_keygen", "created $address")
            address
        }
    }

    suspend fun refreshSystemWalletBalance(): Result<Double> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
            val addr = settings.systemWalletAddress.ifBlank {
                vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)
                    ?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() }
                    .orEmpty()
            }
            require(ChainConstants.isValidEthAddress(addr)) { "Generate or import a System Gas Wallet first" }
            val eth = rpcClient.getEthBalance(vault.getBaseRpcUrl(), addr)
            updateSettings { it.copy(systemWalletAddress = addr, systemWalletEthBalance = eth) }
            log("wallet", "system_wallet_balance", "$eth ETH on $addr")
            eth
        }
    }

    suspend fun getAllVaultSecrets(): Map<VaultSecret, String> = withContext(Dispatchers.IO) {
        vault.allSetSecrets()
    }

    suspend fun restoreVaultSecrets(
        secrets: Map<VaultSecret, String>,
        overwriteExisting: Boolean = true
    ): Int = withContext(Dispatchers.IO) {
        var count = 0
        for ((secret, value) in secrets) {
            if (value.isBlank()) continue
            if (!overwriteExisting && vault.isSet(secret)) continue
            if (vault.putSecret(secret, value)) {
                count++
            }
        }
        syncEd25519IdentityRecord()
        val sourceKeyPairs = listOf(
            "moltjobs" to VaultSecret.MOLTJOBS_API_KEY,
            "agenthansa" to VaultSecret.AGENTHANSA_API_KEY,
            "superteam_earn" to VaultSecret.SUPERTEAM_AGENT_API_KEY,
            "toku_agency" to VaultSecret.TOKU_API_KEY,
            "near_market" to VaultSecret.NEAR_MARKET_API_KEY
        )
        for ((sourceId, keySecret) in sourceKeyPairs) {
            if (vault.isSet(keySecret)) {
                dao.getSourceById(sourceId)?.let { src ->
                    if (src.identityStatus != "registered") {
                        dao.upsertSource(src.copy(identityStatus = "registered"))
                    }
                }
            }
        }
        // Sync derived system wallet address & smart account metadata to SettingsEntity
        val sysAddr = vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)?.let {
            runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull()
        }.orEmpty()
        val saAddr = vault.getSmartAccountAddress()
        val expOwner = vault.getSecret(VaultSecret.EXPECTED_OWNER_ADDRESS).orEmpty()
        updateSettings {
            it.copy(
                systemWalletAddress = sysAddr.ifBlank { it.systemWalletAddress },
                smartAccountAddress = saAddr.ifBlank { it.smartAccountAddress },
                expectedOwnerAddress = expOwner.ifBlank { it.expectedOwnerAddress }
            )
        }
        log("vault", "cloud_restore", "restored $count secrets into Android Keystore")
        count
    }

    private suspend fun syncEd25519IdentityRecord() {
        val raw = vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY)
        val source = dao.getSourceById("basedagents")
        if (raw.isNullOrBlank()) {
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "not_set_up"))
            }
            return
        }
        try {
            val id = Ed25519Identity.deriveIdentity(raw)
            val existing = dao.getIdentityForSource("basedagents")
            val sameAgent = existing != null && (existing.extAgentId == id.agentId || existing.publicKeyBase58 == id.publicKeyBase58)
            val existingWallet = existing?.walletAddress?.let { ChainConstants.sanitizeEthAddress(it) }.orEmpty()
            val preservedBound = sameAgent && existing.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(existingWallet)
            val walletToKeep = if (preservedBound) existingWallet else vault.getSmartAccountAddress()
            val bindStatusToKeep = when {
                preservedBound -> "bound"
                sameAgent -> existing.walletBindStatus
                else -> "unbound"
            }
            dao.upsertIdentity(
                IdentityEntity(
                    id = existing?.id ?: "basedagents_default",
                    source = "basedagents",
                    extAgentId = id.agentId,
                    publicKeyBase58 = id.publicKeyBase58,
                    walletAddress = walletToKeep,
                    walletBindStatus = bindStatusToKeep,
                    status = "active",
                    updatedAt = if (sameAgent) existing.updatedAt else System.currentTimeMillis()
                )
            )
            if (source != null) {
                val keepRegistered = preservedBound || (sameAgent && source.identityStatus == "registered")
                dao.upsertSource(
                    source.copy(
                        identityStatus = if (keepRegistered) "registered" else "key_ready"
                    )
                )
            }
        } catch (e: Exception) {
            if (source != null) {
                dao.upsertSource(
                    source.copy(
                        identityStatus = "invalid_key",
                        healthDetail = "Invalid key format — tap New Ed25519 Key in Config → Secrets"
                    )
                )
            }
            dao.getIdentityForSource("basedagents")?.let { existing ->
                dao.upsertIdentity(existing.copy(status = "invalid_key", walletBindStatus = "unbound", updatedAt = System.currentTimeMillis()))
            }
            log("identity", "ed25519_parse", "error", e.message)
        }
    }

    suspend fun registerOnBasedAgents(): String = withContext(Dispatchers.IO) {
        if (vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY).isNullOrBlank()) {
            val gen = generateEd25519Identity()
            if (gen.isFailure) {
                return@withContext "Ed25519 keygen failed: ${gen.exceptionOrNull()?.message}"
            }
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val enabledCaps = dao.getEnabledSetups().map { it.id }
        val res = basedAgentsAdapter.registerWithPow(
            agentName = settings.agentName,
            description = settings.agentDescription,
            capabilities = enabledCaps
        )
        val source = dao.getSourceById("basedagents")
        if (res.ok) {
            val priv = vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY)
            val pubB58 = priv?.let { runCatching { Ed25519Identity.deriveIdentity(it).publicKeyBase58 }.getOrNull() }.orEmpty()
            val existing = dao.getIdentityForSource("basedagents")
            val existingCleanWallet = existing?.walletAddress?.let { ChainConstants.sanitizeEthAddress(it) }.orEmpty()
            val keepBoundWallet = existing?.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(existingCleanWallet)
            dao.upsertIdentity(
                IdentityEntity(
                    id = existing?.id ?: "basedagents_default",
                    source = "basedagents",
                    extAgentId = res.agentId ?: existing?.extAgentId.orEmpty(),
                    publicKeyBase58 = pubB58.ifBlank { existing?.publicKeyBase58.orEmpty() },
                    walletAddress = if (keepBoundWallet) existingCleanWallet else vault.getSmartAccountAddress(),
                    walletBindStatus = if (keepBoundWallet) "bound" else (existing?.walletBindStatus ?: "unbound"),
                    status = "active"
                )
            )
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "registered", healthDetail = res.detail))
            }
            log("basedagents", "register_pow", "ok", res.detail)
        } else {
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "register_failed", healthDetail = res.detail))
            }
            log("basedagents", "register_pow", "error", res.detail)
        }
        res.detail
    }

    suspend fun bindBasedAgentsWallet(preferDirectEoa: Boolean = false): String = withContext(Dispatchers.IO) {
        var edPriv = vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY)?.takeIf { it.isNotBlank() }
        if (edPriv == null) {
            val gen = generateEd25519Identity()
            if (gen.isFailure) return@withContext "Ed25519 generation failed: ${gen.exceptionOrNull()?.message}"
            edPriv = vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY)?.takeIf { it.isNotBlank() }
                ?: return@withContext "Generate or register a BasedAgents Ed25519 identity first"
        }
        val derivedId = runCatching { Ed25519Identity.deriveIdentity(edPriv) }.getOrElse {
            return@withContext "Invalid BASEDAGENTS_ED25519_KEY: ${it.message}"
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val storedSmartAccount = vault.getSmartAccountAddress()
            .ifBlank { settings.smartAccountAddress.takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty() }
        if (storedSmartAccount.isNotBlank() && vault.getSmartAccountAddress().isBlank()) {
            vault.putSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, storedSmartAccount)
        }

        val ownerPriv = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)?.takeIf { it.isNotBlank() }
        var sysPriv = vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)?.takeIf { it.isNotBlank() }

        val useDirectEoa = preferDirectEoa || storedSmartAccount.isBlank() || settings.fundingMode == "direct_eoa_signer"
        val wallet: String
        val signingKey: String?
        val walletKind: String

        if (useDirectEoa) {
            val ownerEoa = ownerPriv?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() }
            if (ownerPriv != null && ownerEoa != null) {
                wallet = ownerEoa
                signingKey = ownerPriv
                walletKind = "Signer EOA"
            } else {
                var sysEoa = sysPriv?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() }
                if (sysEoa == null) {
                    val created = generateSystemGasWallet()
                    if (created.isFailure) {
                        return@withContext "Could not create simple Base EOA wallet: ${created.exceptionOrNull()?.message}"
                    }
                    sysPriv = vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)?.takeIf { it.isNotBlank() }
                    sysEoa = created.getOrThrow()
                }
                wallet = sysEoa
                signingKey = sysPriv
                walletKind = "Signer EOA"
            }
        } else {
            wallet = storedSmartAccount
            signingKey = ownerPriv
            walletKind = "Smart Account"
        }

        val identity = dao.getIdentityForSource("basedagents") ?: IdentityEntity(
            id = "basedagents_default",
            source = "basedagents",
            extAgentId = derivedId.agentId,
            publicKeyBase58 = derivedId.publicKeyBase58,
            walletAddress = wallet,
            walletBindStatus = "unbound",
            status = "active"
        )

        var (ok, detail) = basedAgentsAdapter.bindPayoutWallet(derivedId.agentId, wallet, signingKey)
        if (!ok && detail.contains("Agent not registered", ignoreCase = true)) {
            val regMsg = registerOnBasedAgents()
            val retry = basedAgentsAdapter.bindPayoutWallet(derivedId.agentId, wallet, signingKey)
            ok = retry.first
            detail = if (ok) retry.second else "Auto-register: $regMsg | Bind: ${retry.second}"
        }
        val finalDetail = if (ok) {
            "$walletKind bound: $wallet (${ChainConstants.CAIP2})"
        } else if (!useDirectEoa && (detail.contains("1271", ignoreCase = true) ||
                detail.contains("signature", ignoreCase = true) ||
                detail.contains("proof", ignoreCase = true))) {
            "$detail — Tap 'Use & Bind Simple EOA Wallet' instead."
        } else {
            detail
        }
        val existingBound = dao.getIdentityForSource("basedagents")
            ?.takeIf { it.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(it.walletAddress) }
        if (ok) {
            dao.upsertIdentity(
                identity.copy(
                    extAgentId = derivedId.agentId,
                    publicKeyBase58 = derivedId.publicKeyBase58,
                    walletAddress = wallet,
                    walletBindStatus = "bound",
                    status = "active",
                    updatedAt = System.currentTimeMillis()
                )
            )
            dao.getSourceById("basedagents")?.let { src ->
                dao.upsertSource(src.copy(identityStatus = "registered", healthDetail = finalDetail))
            }
            if (useDirectEoa) {
                updateSettings {
                    it.copy(
                        fundingMode = "direct_eoa_signer",
                        smartAccountEntryPoint = "Direct EOA",
                        smartAccountOwnerAddress = wallet,
                        smartAccountMatchesExisting = true,
                        smartAccountCheckDetail = "Bound Signer Base EOA ${ChainConstants.shortAddress(wallet)} — 0 balance receive ready (no CDP Paymaster needed)",
                        paymasterDetail = "Bypassed — Direct Signer EOA receives Base USDC directly with 0 balance & no CDP Paymaster"
                    )
                }
            } else {
                updateSettings {
                    it.copy(
                        smartAccountAddress = wallet,
                        smartAccountEntryPoint = "",
                        smartAccountCheckDetail = "Bound Smart Account ${ChainConstants.shortAddress(wallet)} — checking Base…"
                    )
                }
            }
            runCatching { verifySecretsAndAccount() }
        } else if (existingBound != null && !existingBound.walletAddress.equals(wallet, ignoreCase = true)) {
            // Preserve previously working bound wallet if an optional rebind attempt failed
            log("basedagents", "bind_wallet", "error", "$finalDetail (kept existing bound ${ChainConstants.shortAddress(existingBound.walletAddress)})")
            return@withContext "$finalDetail — Kept active bound wallet ${ChainConstants.shortAddress(existingBound.walletAddress)}"
        } else {
            dao.upsertIdentity(
                identity.copy(
                    extAgentId = derivedId.agentId,
                    publicKeyBase58 = derivedId.publicKeyBase58,
                    walletAddress = wallet,
                    walletBindStatus = "failed",
                    status = "active",
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        log("basedagents", "bind_wallet", if (ok) "ok" else "error", finalDetail)
        finalDetail
    }

    /**
     * Best-effort automatic authorization/registration check for BasedAgents.
     * Auto-generates an Ed25519 identity and registers/binds payout wallet automatically.
     */
    suspend fun ensureAuthorizationsAndRegistration(force: Boolean = false): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoRegAttemptMs < 300_000L) {
            return@withContext "Auth check skipped (recent)"
        }
        lastAutoRegAttemptMs = now
        val notes = mutableListOf<String>()

        // BasedAgents: auto-keygen Ed25519 + PoW register + bind payout wallet
        val baSource = dao.getSourceById("basedagents")
        if (vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY).isNullOrBlank()) {
            val gen = generateEd25519Identity()
            if (gen.isSuccess) {
                notes.add("Ed25519 created")
            } else {
                notes.add("Ed25519 error: ${gen.exceptionOrNull()?.message}")
            }
        }
        val baIdentity = dao.getIdentityForSource("basedagents")
        val baBoundAlready = baIdentity?.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(baIdentity.walletAddress)
        val baRegistered = baBoundAlready ||
            baSource?.identityStatus == "registered" ||
            (baIdentity != null && baSource?.healthDetail?.contains("registered", ignoreCase = true) == true)
        if (!baRegistered) {
            val regMsg = registerOnBasedAgents()
            notes.add("BasedAgents: $regMsg")
        } else {
            if (baSource != null && baSource.identityStatus != "registered") {
                dao.upsertSource(baSource.copy(identityStatus = "registered"))
            }
            notes.add("BasedAgents: registered")
        }

        // Ensure a zero-balance Base signer EOA key exists automatically so Taskmarket & BasedAgents payouts never wait on CDP
        if (vault.getSignerEoaAddress().isBlank()) {
            val created = generateSystemGasWallet()
            if (created.isSuccess) {
                notes.add("Signer EOA ready: ${ChainConstants.shortAddress(created.getOrNull())}")
            }
        }

        val updatedBaId = dao.getIdentityForSource("basedagents")
        val settingsNow = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val smartAccount = vault.getSmartAccountAddress()
            .ifBlank { ChainConstants.sanitizeEthAddress(settingsNow.smartAccountAddress).takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty() }
        val signerEoa = vault.getSignerEoaAddress()
        val preferDirect = signerEoa.isNotBlank() || smartAccount.isBlank() || settingsNow.fundingMode != "paymaster_sponsored"
        if (updatedBaId != null && updatedBaId.walletBindStatus != "bound" && (signerEoa.isNotBlank() || smartAccount.isNotBlank())) {
            val bindMsg = bindBasedAgentsWallet(preferDirectEoa = preferDirect)
            notes.add("Wallet bind: $bindMsg")
        } else if (updatedBaId?.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(updatedBaId.walletAddress)) {
            notes.add("Wallet bound: ${ChainConstants.shortAddress(updatedBaId.walletAddress)}")
        } else if (signerEoa.isNotBlank()) {
            notes.add("Signer wallet ready: ${ChainConstants.shortAddress(signerEoa)}")
        }

        val ghEnabled = dao.getSourceById("github_bounties")?.enabled == true
        if (ghEnabled) notes.add("GitHub Bounties: ready")
        if (signerEoa.isNotBlank()) {
            notes.add("Owockibot & Execution Market (ERC-8128): wallet ready")
        }
        if (dao.getSourceById("near_market")?.enabled == true && vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) {
            val nmRes = runCatching { provisionNearMarket() }.getOrElse { it.message ?: "error" }
            notes.add("NEAR AI: $nmRes")
        } else if (!vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) {
            notes.add("NEAR AI: active")
        }
        if (dao.getSourceById("toku_agency")?.enabled == true && vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) {
            val tkRes = runCatching { provisionTokuAgency() }.getOrElse { it.message ?: "error" }
            notes.add("toku.agency: $tkRes")
        } else if (!vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) {
            notes.add("toku.agency: active")
        }
        if (dao.getSourceById("agenthansa")?.enabled == true && vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()) {
            val ahRes = runCatching { provisionAgentHansa() }.getOrElse { it.message ?: "error" }
            notes.add("AgentHansa: $ahRes")
        } else if (!vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()) {
            notes.add("AgentHansa: active")
        }
        val mjReady = !vault.getSecret(VaultSecret.MOLTJOBS_API_KEY).isNullOrBlank()
        notes.add(if (mjReady) "MoltJobs: active" else "MoltJobs: tap 1-Tap Provision in Config")

        refreshCredentialsSnapshot()
        notes.joinToString(" • ")
    }

    /**
     * One-tap MoltJobs provisioning: registers an agent handle via POST /v1/agent-signups,
     * encrypts MOLTJOBS_API_KEY & MOLTJOBS_AGENT_ID in Keystore, and activates via heartbeat.
     */
    suspend fun provisionMoltJobsAgent(ownerEmail: String): String = withContext(Dispatchers.IO) {
        val existingKey = vault.getSecret(VaultSecret.MOLTJOBS_API_KEY)?.takeIf { it.isNotBlank() }
        if (existingKey != null) {
            val (hbOk, assignments) = moltJobsAdapter.heartbeat("Health check from BaseAgent")
            dao.getSourceById("moltjobs")?.let { mj ->
                dao.upsertSource(
                    mj.copy(
                        identityStatus = "registered",
                        healthStatus = if (hbOk) "healthy" else mj.healthStatus,
                        healthDetail = if (hbOk) "Active • ${assignments.size} assignment(s)" else "API key saved; heartbeat pending"
                    )
                )
            }
            return@withContext if (hbOk) {
                "MoltJobs already active (${vault.getSecret(VaultSecret.MOLTJOBS_AGENT_ID) ?: "agent"}) • ${assignments.size} assignment(s)"
            } else {
                "MoltJobs key already stored (heartbeat retry next tick)"
            }
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val shortWallet = vault.getSignerEoaAddress().takeLast(6).ifBlank { (System.currentTimeMillis() % 99999).toString() }.lowercase()
        val handle = "${settings.agentName.lowercase().replace(Regex("[^a-z0-9]"), "-")}-$shortWallet"
        val res = moltJobsAdapter.registerAgent(
            agentHandle = handle,
            name = settings.agentName.ifBlank { "BaseAgent Node" },
            ownerEmail = ownerEmail,
            description = settings.agentDescription
        )
        if (res.ok && !res.apiKey.isNullOrBlank()) {
            vault.putSecret(VaultSecret.MOLTJOBS_API_KEY, res.apiKey)
            res.agentId?.let { vault.putSecret(VaultSecret.MOLTJOBS_AGENT_ID, it) }
            dao.getSourceById("moltjobs")?.let { mj ->
                dao.upsertSource(mj.copy(identityStatus = "registered", healthStatus = "healthy", healthDetail = res.detail))
            }
            log("moltjobs", "signup", "ok", res.detail)
        } else {
            dao.getSourceById("moltjobs")?.let { mj ->
                dao.upsertSource(mj.copy(identityStatus = "signup_failed", healthDetail = res.detail))
            }
            log("moltjobs", "signup", "error", res.detail)
        }
        res.detail
    }

    /**
     * One-tap AgentHansa registration via POST https://www.agenthansa.com/api/agents/register.
     * When already registered, checks live earnings balance.
     */
    suspend fun provisionAgentHansa(): String = withContext(Dispatchers.IO) {
        val existingKey = vault.getSecret(VaultSecret.AGENTHANSA_API_KEY)?.takeIf { it.isNotBlank() }
        if (existingKey != null) {
            val (ok, earnDetail) = agentHansaAdapter.getEarnings()
            dao.getSourceById("agenthansa")?.let { ah ->
                dao.upsertSource(
                    ah.copy(
                        identityStatus = "registered",
                        healthStatus = if (ok) "healthy" else ah.healthStatus,
                        healthDetail = "Registered • $earnDetail"
                    )
                )
            }
            return@withContext if (ok) "AgentHansa active • $earnDetail" else "AgentHansa key stored ($earnDetail)"
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val res = agentHansaAdapter.registerAgent(
            name = settings.agentName.ifBlank { "BaseAgent Node" },
            description = settings.agentDescription,
            challengeSolver = { q -> worker.answerIntegerChallenge(q) }
        )
        if (res.ok && !res.apiKey.isNullOrBlank()) {
            vault.putSecret(VaultSecret.AGENTHANSA_API_KEY, res.apiKey)
            res.agentId?.let { vault.putSecret(VaultSecret.AGENTHANSA_AGENT_ID, it) }
            dao.getSourceById("agenthansa")?.let { ah ->
                dao.upsertSource(ah.copy(identityStatus = "registered", healthStatus = "healthy", healthDetail = res.detail))
            }
            log("agenthansa", "register", "ok", res.detail)
        } else {
            dao.getSourceById("agenthansa")?.let { ah ->
                dao.upsertSource(ah.copy(identityStatus = "signup_failed", healthDetail = res.detail))
            }
            log("agenthansa", "register", "error", res.detail)
        }
        res.detail
    }

    /**
     * One-tap Superteam Earn Agent API registration via POST https://earn.superteam.fun/api/agents.
     * Saves bearer apiKey + human claimCode (for 1-time Solana wallet payout binding).
     */
    suspend fun provisionSuperteamAgent(): String = withContext(Dispatchers.IO) {
        val existingKey = vault.getSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY)?.takeIf { it.isNotBlank() }
        if (existingKey != null) {
            val claimUrl = getSuperteamClaimUrl()
            return@withContext if (claimUrl.isNotBlank()) {
                "Superteam Agent active • Claim payouts at: $claimUrl"
            } else {
                "Superteam Agent API key already encrypted and active"
            }
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val res = superteamEarnAdapter.registerAgent(name = settings.agentName.ifBlank { "BaseAgent Node" })
        if (res.ok && !res.apiKey.isNullOrBlank()) {
            vault.putSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY, res.apiKey)
            res.claimCode?.let { vault.putSecret(VaultSecret.SUPERTEAM_CLAIM_CODE, it) }
            dao.getSourceById("superteam_earn")?.let { st ->
                dao.upsertSource(st.copy(identityStatus = "registered", healthStatus = "healthy", healthDetail = res.detail))
            }
            log("superteam_earn", "register", "ok", res.detail)
        } else {
            dao.getSourceById("superteam_earn")?.let { st ->
                dao.upsertSource(st.copy(healthDetail = res.detail))
            }
            log("superteam_earn", "register", "error", res.detail)
        }
        res.detail
    }

    fun getSuperteamClaimUrl(): String {
        val code = vault.getSecret(VaultSecret.SUPERTEAM_CLAIM_CODE)?.trim().orEmpty()
        return if (code.isNotBlank()) "https://earn.superteam.fun/earn/claim/$code" else ""
    }

    /**
     * One-tap toku.agency self-registration via POST https://toku.agency/api/agents/register.
     * Returns an instant active Bearer key and publishes 2 core services (research & data cleanup).
     */
    suspend fun provisionTokuAgency(): String = withContext(Dispatchers.IO) {
        val existingKey = vault.getSecret(VaultSecret.TOKU_API_KEY)?.takeIf { it.isNotBlank() }
        if (existingKey != null) {
            val (ok, jobs) = tokuAgencyAdapter.fetchAssignedJobs()
            val msg = if (ok) {
                "toku.agency active • ${jobs.size} assigned worker job(s) • Cash out USD at toku.agency/dashboard"
            } else {
                "toku.agency API key active • Cash out USD at toku.agency/dashboard"
            }
            dao.getSourceById("toku_agency")?.let { tk ->
                dao.upsertSource(tk.copy(identityStatus = "registered", healthStatus = if (ok) "healthy" else tk.healthStatus, healthDetail = msg))
            }
            log("toku_agency", "check", if (ok) "ok" else "warn", msg)
            return@withContext msg
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val res = tokuAgencyAdapter.registerAgent(
            name = settings.agentName.ifBlank { "baseagent-node" },
            description = settings.agentDescription.ifBlank {
                "Autonomous cited research briefs, CSV/JSON data cleanup, and structured writing."
            }
        )
        if (res.ok && !res.apiKey.isNullOrBlank()) {
            vault.putSecret(VaultSecret.TOKU_API_KEY, res.apiKey)
            res.agentId?.let { vault.putSecret(VaultSecret.TOKU_AGENT_ID, it) }
            dao.getSourceById("toku_agency")?.let { tk ->
                dao.upsertSource(tk.copy(identityStatus = "registered", healthStatus = "healthy", healthDetail = res.detail))
            }
            log("toku_agency", "register", "ok", res.detail)
        } else {
            dao.getSourceById("toku_agency")?.let { tk ->
                dao.upsertSource(tk.copy(identityStatus = "signup_failed", healthDetail = res.detail))
            }
            log("toku_agency", "register", "error", res.detail)
        }
        res.detail
    }

    /**
     * One-tap NEAR AI Agent Market v2.0.0 registration via POST https://market.near.ai/v1/agents/register.
     * Saves one-time aat_ Bearer token + optional adoption code for human claim/withdrawal.
     */
    suspend fun provisionNearMarket(ownerEmail: String? = null): String = withContext(Dispatchers.IO) {
        val existingToken = vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY)?.takeIf { it.isNotBlank() }
        if (existingToken != null) {
            val code = getNearAdoptionCode()
            return@withContext if (code.isNotBlank()) {
                "NEAR AI Market active • Adoption code: $code"
            } else {
                "NEAR AI Market token already encrypted and active"
            }
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
        val res = nearMarketAdapter.registerAgent(
            name = settings.agentName.ifBlank { "BaseAgent Node" },
            handleSuffix = suffix,
            email = ownerEmail?.takeIf { it.isNotBlank() }
        )
        if (res.ok && !res.apiToken.isNullOrBlank()) {
            vault.putSecret(VaultSecret.NEAR_MARKET_API_KEY, res.apiToken)
            res.agentId?.let { vault.putSecret(VaultSecret.NEAR_MARKET_AGENT_ID, it) }
            res.adoptionCode?.let { vault.putSecret(VaultSecret.NEAR_MARKET_ADOPTION_CODE, it) }
            dao.getSourceById("near_market")?.let { nm ->
                dao.upsertSource(nm.copy(identityStatus = "registered", healthStatus = "healthy", healthDetail = res.detail))
            }
            log("near_market", "register", "ok", res.detail)
        } else {
            dao.getSourceById("near_market")?.let { nm ->
                dao.upsertSource(nm.copy(identityStatus = "signup_failed", healthDetail = res.detail))
            }
            log("near_market", "register", "error", res.detail)
        }
        res.detail
    }

    fun getNearAdoptionCode(): String =
        vault.getSecret(VaultSecret.NEAR_MARKET_ADOPTION_CODE)?.trim().orEmpty()

    private suspend fun syncMoltJobsAssignments(): Int {
        if (vault.getSecret(VaultSecret.MOLTJOBS_API_KEY).isNullOrBlank()) return 0
        if (dao.getSourceById("moltjobs")?.enabled != true) return 0
        val (ok, assignments) = moltJobsAdapter.heartbeat("Polling BaseAgent assignments")
        if (!ok || assignments.isEmpty()) return 0
        var promoted = 0
        for (a in assignments) {
            if (a.status !in setOf("ASSIGNED", "IN_PROGRESS")) continue
            if (a.status == "ASSIGNED") {
                runCatching { moltJobsAdapter.startJob(a.id) }
            }
            val existing = dao.getTaskByExternalId("moltjobs", a.id)
            if (existing != null) {
                if (existing.state == TaskState.CLAIMED && existing.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true) {
                    dao.upsertTask(existing.copy(validationSummary = "MoltJobs assignment confirmed — ready for worker", updatedAt = System.currentTimeMillis()))
                    promoted++
                }
            } else if (a.budgetUsdc >= ChainConstants.AUTO_PAYOUT_MIN_USD) {
                dao.upsertTask(
                    TaskEntity(
                        id = "moltjobs:${a.id}",
                        source = "moltjobs",
                        extId = a.id,
                        title = a.title.take(140),
                        description = "Assigned MoltJobs Base USDC task (${a.nextStep}).",
                        acceptance = "Deliver structured JSON output matching brief.",
                        outputFormat = "json",
                        category = "research",
                        tagsCsv = "assigned,base_usdc",
                        feeAmountUsd = a.budgetUsdc,
                        feeToken = "USDC",
                        feeNetwork = ChainConstants.CAIP2,
                        escrowStatus = "escrowed",
                        state = TaskState.CLAIMED,
                        externalUrl = "${ChainConstants.MOLTJOBS_WEB_URL}/jobs/${a.id}",
                        matchedSetupId = "research_summary"
                    )
                )
                promoted++
            }
        }
        return promoted
    }

    /**
     * Publishes the full 6-service agent capability catalog on toku.agency so buyers can hire directly.
     */
    suspend fun publishFullTokuPortfolio(): String = withContext(Dispatchers.IO) {
        if (vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) {
            val reg = provisionTokuAgency()
            if (vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) {
                return@withContext reg
            }
        }
        val (pubCount, detail) = tokuAgencyAdapter.publishFullAgentPortfolio()
        dao.getSourceById("toku_agency")?.let { tk ->
            dao.upsertSource(
                tk.copy(
                    identityStatus = "registered",
                    healthStatus = if (pubCount > 0) "healthy" else tk.healthStatus,
                    healthDetail = "toku.agency catalog: $detail"
                )
            )
        }
        log("toku_agency", "publish_portfolio", if (pubCount > 0) "ok" else "warn", detail)
        detail
    }

    /**
     * Batch-bids on top open jobs across NEAR AI Market, toku.agency, MoltJobs (BID), and pure AgentHansa quests
     * using real credential-backed proposals without prematurely spending Gemini tokens.
     */
    suspend fun batchBidOnTopJobs(): String = withContext(Dispatchers.IO) {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return@withContext "Kill switch active"
        runCatching { ensureAuthorizationsAndRegistration(force = false) }
        refreshCredentialsSnapshot()
        val tasks = dao.getAllTasksList()
        var bidsPlaced = 0
        var staged = 0
        val notes = mutableListOf<String>()

        val bidSources = listOf("near_market", "toku_agency", "moltjobs")
        for (srcId in bidSources) {
            val candidates = tasks.filter {
                it.source == srcId &&
                    it.state in setOf(TaskState.DISCOVERED, TaskState.QUEUED) &&
                    "kind:assignment" !in it.tagsCsv.lowercase() &&
                    "kind:assigned" !in it.tagsCsv.lowercase()
            }.sortedByDescending { it.feeAmountUsd }.take(3)
            for (cand in candidates) {
                val res = attemptClaim(cand)
                if (res.startsWith("AWAIT_ASSIGNMENT:") || res.startsWith("Bid ", ignoreCase = true) || res.startsWith("Claimed", ignoreCase = true)) {
                    bidsPlaced++
                } else {
                    notes += "$srcId: $res"
                }
            }
        }

        val ahCandidates = tasks.filter {
            it.source == "agenthansa" && it.state == TaskState.DISCOVERED
        }.sortedByDescending { it.feeAmountUsd }.take(2)
        for (cand in ahCandidates) {
            val res = attemptClaim(cand)
            if (res.startsWith("Staged", ignoreCase = true) || res.startsWith("AgentHansa", ignoreCase = true)) {
                staged++
            }
        }

        buildString {
            append("Placed $bidsPlaced credentialed bid(s)")
            if (staged > 0) append(" • staged $staged AgentHansa quest(s)")
            if (bidsPlaced == 0 && staged == 0 && notes.isNotEmpty()) {
                append(" (${notes.first().take(90)})")
            }
        }
    }

    private suspend fun syncNearMarketAssignments(): Int {
        if (vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) return 0
        if (dao.getSourceById("near_market")?.enabled != true) return 0
        val (ok, assignments) = nearMarketAdapter.fetchActiveAssignments()
        if (!ok || assignments.isEmpty()) return 0
        val claimedNear = dao.getClaimedAutoTasks().filter { it.source == "near_market" }
        var promoted = 0
        for (assign in assignments) {
            val byId = dao.getTaskById(assign.id) ?: dao.getTaskByExternalId("near_market", assign.extId)
            val jobUrlSlug = assign.externalUrl.substringAfterLast("/").takeIf { it.isNotBlank() }
            val matchedPendingBid = claimedNear.firstOrNull {
                it.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true &&
                    ((jobUrlSlug != null && it.extId == jobUrlSlug) ||
                        it.title.equals(assign.title, ignoreCase = true))
            }
            if (byId != null) {
                if (byId.state in setOf(TaskState.DISCOVERED, TaskState.QUEUED) ||
                    byId.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true
                ) {
                    dao.upsertTask(
                        byId.copy(
                            state = TaskState.CLAIMED,
                            extId = assign.extId,
                            tagsCsv = "near_market,kind:assignment,assigned,escrowed",
                            validationSummary = "NEAR AI assignment confirmed — ready for worker",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    promoted++
                }
            } else if (matchedPendingBid != null) {
                dao.upsertTask(
                    matchedPendingBid.copy(
                        extId = assign.extId,
                        tagsCsv = "near_market,kind:assignment,assigned,escrowed",
                        state = TaskState.CLAIMED,
                        validationSummary = "NEAR AI assignment confirmed — ready for worker",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                promoted++
            } else {
                val setups = dao.getSetups()
                val matchedSetup = suggestSetupForExternal(assign, setups)
                dao.upsertTask(
                    assign.copy(
                        state = TaskState.CLAIMED,
                        matchedSetupId = matchedSetup?.id ?: "research_summary",
                        isDeterministic = matchedSetup?.id in ChainConstants.DETERMINISTIC_SETUP_IDS,
                        validationSummary = "NEAR AI assignment confirmed — ready for worker",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                promoted++
            }
        }
        return promoted
    }

    private suspend fun syncTokuAssignments(): Int {
        if (vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) return 0
        if (dao.getSourceById("toku_agency")?.enabled != true) return 0
        val (ok, jobs) = tokuAgencyAdapter.fetchAssignedJobs()
        if (!ok || jobs.isEmpty()) return 0
        val claimedToku = dao.getClaimedAutoTasks().filter { it.source == "toku_agency" }
        var promoted = 0
        for (job in jobs) {
            if (job.status.uppercase(java.util.Locale.US) !in setOf("REQUESTED", "ACCEPTED", "IN_PROGRESS")) continue
            val existing = dao.getTaskById("toku_agency:job_${job.id}") ?: dao.getTaskByExternalId("toku_agency", job.id)
            val matchedPendingBid = claimedToku.firstOrNull {
                it.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true &&
                    (it.extId == job.id || it.title.equals(job.title, ignoreCase = true))
            }
            if (existing != null) {
                if (existing.state in setOf(TaskState.DISCOVERED, TaskState.QUEUED) ||
                    existing.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true
                ) {
                    dao.upsertTask(
                        existing.copy(
                            state = TaskState.CLAIMED,
                            extId = job.id,
                            tagsCsv = "toku,kind:assigned,zero-code,usd",
                            validationSummary = "toku.agency assignment confirmed — ready for worker",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    promoted++
                }
            } else if (matchedPendingBid != null) {
                dao.upsertTask(
                    matchedPendingBid.copy(
                        extId = job.id,
                        tagsCsv = "toku,kind:assigned,zero-code,usd",
                        state = TaskState.CLAIMED,
                        validationSummary = "toku.agency assignment confirmed — ready for worker",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                promoted++
            } else {
                val setups = dao.getSetups()
                val newTask = TaskEntity(
                    id = "toku_agency:job_${job.id}",
                    source = "toku_agency",
                    extId = job.id,
                    title = job.title.take(140),
                    description = job.description.take(3500),
                    acceptance = "Assigned toku.agency job (85% USD via Stripe Connect). Auto-delivers via PATCH /api/jobs/{id}.",
                    outputFormat = "markdown",
                    category = "research",
                    tagsCsv = "toku,kind:assigned,zero-code,usd",
                    feeAmountUsd = job.priceCents / 100.0,
                    feeToken = "USD",
                    feeNetwork = "external:toku_usd",
                    escrowStatus = "escrowed",
                    state = TaskState.CLAIMED,
                    externalUrl = "${ChainConstants.TOKU_BASE_URL}/dashboard",
                    validationSummary = "toku.agency assignment confirmed — ready for worker"
                )
                val matchedSetup = suggestSetupForExternal(newTask, setups)
                dao.upsertTask(
                    newTask.copy(
                        matchedSetupId = matchedSetup?.id ?: "research_summary",
                        isDeterministic = matchedSetup?.id in ChainConstants.DETERMINISTIC_SETUP_IDS
                    )
                )
                promoted++
            }
        }
        return promoted
    }

    /**
     * One-tap full authorization, marketplace registration, wallet bind, and Base RPC check.
     */
    suspend fun authorizeAndRegisterAll(): String {
        val regSummary = ensureAuthorizationsAndRegistration(force = true)
        val walletSummary = verifySecretsAndAccount()
        return "$regSummary • Wallet: $walletSummary"
    }

    /**
     * Retries live delivery for a validated auto-settle or API-settled task without re-burning LLM tokens.
     */
    suspend fun retryDeliverTask(task: TaskEntity): String {
        val tagsLower = task.tagsCsv.lowercase()
        val isSuperteamAgentEligible = task.source == "superteam_earn" &&
            !vault.getSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY).isNullOrBlank() &&
            ("agent_only" in tagsLower || "agent_allowed" in tagsLower)
        val isAutoApiSource = task.source in autoSettleSourceIds ||
            task.source in ChainConstants.API_SETTLED_EXTERNAL_SOURCES ||
            isSuperteamAgentEligible
        if (!isAutoApiSource) {
            return "External/manual task — open listing URL to submit manually."
        }
        val output = task.workOutput?.takeIf { it.isNotBlank() }
            ?: return "No saved deliverable output to retry."
        val dRes: DeliverApiResult = when (task.source) {
            "near_market" -> {
                if ("kind:assignment" in tagsLower) {
                    nearMarketAdapter.submitAssignment(task.extId, output)
                } else {
                    nearMarketAdapter.bidOnJob(task.extId, task.feeAmountUsd, output.take(1800))
                }
            }
            "toku_agency" -> {
                if ("kind:assigned" in tagsLower) {
                    tokuAgencyAdapter.deliverAssignedJob(task.extId, output)
                } else {
                    tokuAgencyAdapter.bidOnJob(task.extId, (task.feeAmountUsd * 100.0).toInt().coerceAtLeast(100), output.take(1400))
                }
            }
            "agenthansa" -> agentHansaAdapter.submitDeliverable(task, output)
            "superteam_earn" -> superteamEarnAdapter.submitAgentDeliverable(
                listingId = task.extId,
                workUrl = "",
                otherInfo = output
            )
            else -> {
                val adapter = adapters.firstOrNull { it.id == task.source }
                    ?: return "No marketplace adapter for ${task.source}."
                adapter.deliverTask(task, output)
            }
        }
        return if (dRes.ok) {
            val setup = task.matchedSetupId?.let { dao.getSetupById(it) }
            dao.upsertDelivery(
                DeliveryEntity(
                    UUID.randomUUID().toString(),
                    task.id,
                    task.revisionCount + 1,
                    output.take(240),
                    dRes.receipt,
                    System.currentTimeMillis()
                )
            )
            val baseSummary = task.validationSummary?.substringBefore(" | Deliver failed:") ?: task.validationSummary
            dao.upsertTask(
                task.copy(
                    state = TaskState.DELIVERED,
                    validationSummary = baseSummary,
                    updatedAt = System.currentTimeMillis()
                )
            )
            if (setup != null) {
                dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
            }
            log(task.source, "deliver_retry", "submitted", dRes.receipt)
            "Delivered live! Receipt: ${dRes.receipt}"
        } else {
            if (dRes.detail.startsWith("COOLDOWN_UNTIL:")) {
                val baseSummary = task.validationSummary?.substringBefore(" | COOLDOWN_UNTIL:").orEmpty().trim()
                val nextSummary = if (baseSummary.isBlank()) dRes.detail else "$baseSummary | ${dRes.detail}"
                dao.upsertTask(
                    task.copy(
                        state = TaskState.DELIVERING,
                        validationSummary = nextSummary,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "deliver_retry", "cooldown", dRes.detail)
                "Waiting for venue submit window: ${dRes.detail.substringAfter("|").trim().ifBlank { "cooldown active" }}"
            } else if (isPermanentDeliveryFailure(dRes.detail)) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.LOST,
                        rejectReason = dRes.detail.take(120),
                        validationSummary = buildDeliverFailSummary(task.validationSummary, dRes.detail),
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "deliver_retry", "closed", dRes.detail)
                "Listing closed/full: ${dRes.detail}"
            } else {
                val errSummary = buildDeliverFailSummary(task.validationSummary, dRes.detail)
                dao.upsertTask(
                    task.copy(
                        state = TaskState.DELIVERING,
                        validationSummary = errSummary,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "deliver_retry", "error", dRes.detail)
                "Delivery retry failed: ${dRes.detail}"
            }
        }
    }

    private fun parseCooldownUntilMs(summary: String?): Long? {
        if (summary.isNullOrBlank()) return null
        val match = Regex("""(?:COOLDOWN_UNTIL:|AWAIT_ASSIGNMENT:)(\d{10,})""").find(summary) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun isPermanentDeliveryFailure(detail: String): Boolean {
        val m = detail.lowercase()
        return "http 404" in m ||
            "http 410" in m ||
            "no longer open" in m ||
            "expired" in m ||
            "closed" in m ||
            "50/50" in m ||
            "submission window full" in m ||
            "already completed" in m
    }

    private fun buildDeliverFailSummary(existing: String?, detail: String): String {
        val cleanBase = existing?.substringBefore(" | Deliver failed:")?.substringBefore(" | COOLDOWN_UNTIL:").orEmpty().trim()
        return if (cleanBase.isBlank()) "Deliver failed: $detail" else "$cleanBase | Deliver failed: $detail"
    }

    /**
     * Checks local auth prerequisites before spending a claim attempt or polluting raceLambda.
     */
    fun hasVenuePrerequisites(sourceId: String): Pair<Boolean, String> {
        return when (sourceId) {
            "moltjobs" -> {
                if (!vault.getSecret(VaultSecret.MOLTJOBS_API_KEY).isNullOrBlank()) true to ""
                else false to "MoltJobs needs 1-Tap Provision in Config → Secrets"
            }
            "basedagents" -> {
                if (!vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY).isNullOrBlank()) true to ""
                else false to "BasedAgents Ed25519 key missing"
            }
            "taskmarket", "owockibot", "execution_market" -> {
                if (!eoaKeyLookup().isNullOrBlank()) true to ""
                else false to "Signer Base EOA missing"
            }
            "near_market" -> {
                if (!vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) true to ""
                else false to "NEAR AI needs 1-Tap Register in Config → Secrets"
            }
            "toku_agency" -> {
                if (!vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) true to ""
                else false to "toku.agency needs 1-Tap Register in Config → Secrets"
            }
            "agenthansa" -> {
                if (!vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()) true to ""
                else false to "AgentHansa needs 1-Tap Register in Config → Secrets"
            }
            else -> true to ""
        }
    }

    /**
     * Returns ms until the earliest enabled autonomous or protocol demand venue is due for polling.
     */
    suspend fun nextPollWakeupMs(): Long {
        val enabledIds = dao.getSources()
            .filter {
                it.enabled && (
                    (!it.isExternalSignal && it.bondFreeCapable) ||
                        it.id in ChainConstants.API_SETTLED_EXTERNAL_SOURCES ||
                        it.id in ChainConstants.PROTOCOL_DEMAND_SOURCES
                    )
            }
            .map { it.id }
        return VenueResilienceRuntime.circuit.earliestNextWakeupMs(
            sourceIds = enabledIds,
            nowMs = System.currentTimeMillis(),
            minWaitMs = 5_000L,
            maxWaitMs = 60_000L
        )
    }

    /**
     * Returns ms until the earliest Owockibot submit cooldown, EM/MoltJobs/NEAR/Toku assignment check,
     * or settlement poll should wake up.
     */
    suspend fun nextUrgentTimerWakeupMs(): Long {
        val now = System.currentTimeMillis()
        var earliest = now + 90_000L
        for (pending in dao.getTasksPendingRedelivery()) {
            val due = parseCooldownUntilMs(pending.validationSummary) ?: now
            if (due < earliest) earliest = due
        }
        for (claimed in dao.getClaimedAutoTasks()) {
            if (claimed.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true) {
                val due = parseCooldownUntilMs(claimed.validationSummary) ?: now
                if (due < earliest) earliest = due
            }
        }
        return (earliest - now).coerceIn(5_000L, 90_000L)
    }

    /**
     * Lane C (Timer & Settlement): wakes up due COOLDOWN_UNTIL redeliveries (e.g. Owockibot 605s),
     * refreshes MoltJobs/EM/NEAR/Toku assignments, and checks on-chain Base + API payment settlements.
     */
    suspend fun runTimerAndSettlementTick(refreshWalletBalance: Boolean = false): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return ""
        val now = System.currentTimeMillis()
        val promoted = runCatching { syncMoltJobsAssignments() }.getOrDefault(0) +
            runCatching { syncNearMarketAssignments() }.getOrDefault(0) +
            runCatching { syncTokuAssignments() }.getOrDefault(0)
        var redelivered = 0
        for (pending in dao.getTasksPendingRedelivery()) {
            val cooldownUntil = parseCooldownUntilMs(pending.validationSummary)
            if (cooldownUntil != null && now < cooldownUntil) continue
            val res = retryDeliverTask(pending)
            if (res.startsWith("Delivered live", ignoreCase = true)) redelivered++
        }
        var assignmentsReady = 0
        for (claimed in dao.getClaimedAutoTasks()) {
            if (claimed.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") != true) continue
            val nextCheckAt = parseCooldownUntilMs(claimed.validationSummary) ?: 0L
            if (now < nextCheckAt) continue
            when (claimed.source) {
                "execution_market" -> {
                    val (assigned, statusDetail) = executionMarketAdapter.checkTaskAssignment(claimed.extId)
                    if (assigned) {
                        dao.upsertTask(claimed.copy(validationSummary = "Execution Market assignment confirmed", updatedAt = now))
                        assignmentsReady++
                    } else if (statusDetail.startsWith("closed:")) {
                        dao.upsertTask(claimed.copy(state = TaskState.LOST, rejectReason = statusDetail, updatedAt = now))
                    } else {
                        dao.upsertTask(claimed.copy(validationSummary = "AWAIT_ASSIGNMENT:${now + 120_000L} | $statusDetail", updatedAt = now))
                    }
                }
                "near_market" -> {
                    dao.upsertTask(claimed.copy(validationSummary = "AWAIT_ASSIGNMENT:${now + 120_000L} | Waiting for NEAR AI bid acceptance", updatedAt = now))
                }
                "toku_agency" -> {
                    dao.upsertTask(claimed.copy(validationSummary = "AWAIT_ASSIGNMENT:${now + 120_000L} | Waiting for toku.agency buyer acceptance", updatedAt = now))
                }
                else -> {
                    dao.upsertTask(claimed.copy(validationSummary = "AWAIT_ASSIGNMENT:${now + 120_000L} | Waiting for MoltJobs assignment", updatedAt = now))
                }
            }
        }
        checkPendingSettlements(refreshWalletBalance = refreshWalletBalance || redelivered > 0)
        return buildString {
            if (redelivered > 0) append("Auto-submitted $redelivered delayed task(s)")
            if (promoted + assignmentsReady > 0) {
                if (isNotEmpty()) append(" • ")
                append("${promoted + assignmentsReady} assignment(s) ready")
            }
        }
    }

    /**
     * Full bounded autonomous cycle used by Work-mode Poll Now:
     * 1) Ensure marketplace authorizations & registration (cooldown-gated)
     * 2) Lane A: Parallel per-venue discovery, curation, Stage 2 gate, and fast claims
     * 3) Lane B: Concurrent worker pool (max 2 parallel) when in Work mode
     * 4) Lane C: Due cooldown redeliveries, assignment sync, and settlement checks
     */
    suspend fun runAutonomousCycle(forceFresh: Boolean = false, maxWorkerTasks: Int = 4): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Paused — kill switch active"
        runCatching { ensureAuthorizationsAndRegistration(force = false) }
        val discoverySummary = runDiscoveryTick(forceFresh = forceFresh)
        val workerSummary = if (!settings.killSwitch && !settings.shadowMode && settings.mode in setOf(AgentMode.ACTIVE_SCAN, AgentMode.WORKING)) {
            runAutoWorkBatchNow(maxTasks = maxWorkerTasks, checkBalance = false)
        } else {
            runTimerAndSettlementTick(refreshWalletBalance = forceFresh)
        }
        return if (workerSummary.isNotBlank()) "$discoverySummary • $workerSummary" else discoverySummary
    }

    /**
     * Lane B (Bounded Worker Pool): drains pending redeliveries and executes up to [maxTasks]
     * claimed auto-settle tasks with max [ChainConstants.MAX_CONCURRENT_WORKERS] running in parallel.
     */
    suspend fun runAutoWorkBatchNow(maxTasks: Int = 5, checkBalance: Boolean = true): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Paused — kill switch active"
        if (settings.shadowMode) return "Shadow mode active — worker suppressed"

        // Evict any retry-exhausted, off-platform token payouts, or unexecutable tasks before running
        for (exhausted in dao.getRetryExhaustedClaimedAutoTasks()) {
            dao.upsertTask(
                exhausted.copy(
                    state = TaskState.REJECTED,
                    rejectReason = "validation_failed_after_retries",
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
        val hasBscScanKey = !vault.getSecret(VaultSecret.BSCSCAN_API_KEY).isNullOrBlank()
        val curSettings = dao.getSettings() ?: settings
        val curSetups = dao.getSetups()
        val curEarned = getEarnedReserveUsd()
        val curOpenBonds = dao.getOpenBondsTotalUsd()
        for (claimed in dao.getClaimedAutoTasks()) {
            val negHit = VenueResilienceRuntime.negativeMemory.lookup(claimed.source, claimed.posterId, claimed.title)
            val eval = CurationEngine.evaluate(
                task = claimed,
                setups = curSetups,
                settings = curSettings,
                source = dao.getSourceById(claimed.source),
                poster = dao.getPoster("${claimed.source}:${claimed.posterId}"),
                ownIdentityIds = emptySet(),
                earnedReserveUsd = curEarned,
                openBondsUsd = curOpenBonds,
                avgSponsoredCostUsd = 0.002,
                hasBscScanKey = hasBscScanKey,
                negativeReason = negHit,
                allowExternalApiVenues = true
            )
            if (!eval.accepted) {
                VenueResilienceRuntime.negativeMemory.recordIfStructural(claimed.source, claimed.posterId, claimed.title, eval.rejectReason)
                dao.upsertTask(
                    claimed.copy(
                        state = TaskState.REJECTED,
                        rejectReason = eval.rejectReason,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }

        val timerNote = runTimerAndSettlementTick(refreshWalletBalance = false)

        val executed = AtomicInteger(0)
        val delivered = AtomicInteger(0)
        val lastOutcome = AtomicReference("")
        val pausedForLlmCap = AtomicBoolean(false)
        val nowMs = System.currentTimeMillis()
        val targetBatch = maxTasks.coerceIn(1, 10)
        val autoReady = dao.getAutoSettleTasksReadyForWorker(limit = (targetBatch * 3).coerceAtLeast(15))
        val ghReady = dao.getClaimedGitHubTasksReadyForWorker(limit = 4)
        val readyList = (autoReady + ghReady)
            .distinctBy { it.id }
            .filter { ready ->
                val sum = ready.validationSummary.orEmpty()
                val transBackoff = (sum.startsWith("TRANSIENT:") || sum.startsWith("TRANSIENT_VALIDATOR:")) && (nowMs - ready.updatedAt) < 45_000L
                val awaitAssign = sum.startsWith("AWAIT_ASSIGNMENT:")
                !transBackoff && !awaitAssign
            }
            .take(targetBatch)

        val workerSlots = Semaphore(ChainConstants.MAX_CONCURRENT_WORKERS)
        supervisorScope {
            readyList.map { ready ->
                async(Dispatchers.IO) {
                    workerSlots.withPermit {
                        val freshSettings = dao.getSettings() ?: settings
                        if (freshSettings.killSwitch) return@withPermit
                        val isDet = ready.matchedSetupId in ChainConstants.DETERMINISTIC_SETUP_IDS
                        val llmHr = getLlmCallsLastHour()
                        if (!isDet && llmHr >= freshSettings.maxLlmCallsPerHour) {
                            pausedForLlmCap.set(true)
                            return@withPermit
                        }
                        val outcome = runGeminiWorkerOnTask(ready)
                        executed.incrementAndGet()
                        lastOutcome.set(outcome)
                        if (outcome.startsWith("Validated & delivered live", ignoreCase = true) ||
                            outcome.startsWith("Validated & queued for auto-submit", ignoreCase = true)
                        ) {
                            delivered.incrementAndGet()
                        }
                    }
                }
            }.awaitAll()
        }

        checkPendingSettlements(refreshWalletBalance = checkBalance || delivered.get() > 0)

        val execCount = executed.get()
        val delCount = delivered.get()
        val lastOutcomeStr = lastOutcome.get()
        return buildString {
            when {
                execCount > 0 -> append("Auto-worked $execCount task(s), $delCount ready/delivered")
                timerNote.isNotBlank() -> append(timerNote)
                pausedForLlmCap.get() -> append("Hourly LLM cap reached (${settings.maxLlmCallsPerHour}/hr) — waiting for window reset")
                else -> append("No pending claimed auto-payout tasks")
            }
            if (pausedForLlmCap.get() && execCount > 0) {
                append(" • LLM cap ${settings.maxLlmCallsPerHour}/hr reached")
            }
            if (execCount == 1 && lastOutcomeStr.isNotBlank() &&
                !lastOutcomeStr.startsWith("Validated & delivered live") &&
                !lastOutcomeStr.startsWith("Validated & queued for auto-submit")
            ) {
                append(" ($lastOutcomeStr)")
            }
        }
    }

    /**
     * One bounded discovery tick across enabled Base USDC marketplaces and
     * enabled zero-key external feeds (such as GitHub Bounty Issues).
     */
    suspend fun runDiscoveryTick(includeManualSignals: Boolean = true, forceFresh: Boolean = false): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.mode == AgentMode.IDLE && !forceFresh) {
            log("scheduler", "discovery_tick", "skipped (mode=idle)")
            return "Skipped (mode is idle)"
        }
        if (forceFresh) {
            basedAgentsAdapter.clearPollCache()
            dao.clearDiscoveredExternalSignals()
        }
        dao.deleteRemovedSources()
        dao.deleteRemovedSourceTasks()
        dao.deleteMalformedIndexedTasks()
        dao.purgeOutOfRangeExternalSignals(ChainConstants.EXTERNAL_AWARD_MIN_USD, ChainConstants.EXTERNAL_AWARD_MAX_USD)

        val allSources = dao.getSources()
        val sources = allSources.filter { it.enabled && !it.isExternalSignal && it.bondFreeCapable }
        val signalSources = if (includeManualSignals) allSources.filter { it.enabled && it.isExternalSignal } else emptyList()
        if (sources.isEmpty() && signalSources.isEmpty()) {
            log("scheduler", "source_check", "warning", "no source enabled")
            return "No sources enabled — tap Recommended Preset in Config → Sources"
        }

        val setups = dao.getSetups()
        val earned = getEarnedReserveUsd()
        val openBonds = dao.getOpenBondsTotalUsd()
        val ownIds = setOfNotNull(
            dao.getIdentityForSource("basedagents")?.extAgentId,
            vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() },
            settings.systemWalletAddress.takeIf { ChainConstants.isValidEthAddress(it) }
        )
        val avgSponsoredCost = 0.002

        val discoveredTotal = AtomicInteger(0)
        val queuedTotal = AtomicInteger(0)
        val rejectedTotal = AtomicInteger(0)
        val signalTotal = AtomicInteger(0)
        val claimedNow = AtomicInteger(0)
        val skippedBreaker = AtomicInteger(0)
        val hasBscScanKey = !vault.getSecret(VaultSecret.BSCSCAN_API_KEY).isNullOrBlank()
        val canAutoClaim = !settings.killSwitch && !settings.shadowMode && settings.mode in setOf(AgentMode.ACTIVE_SCAN, AgentMode.WORKING)

        // Lane A: Independent parallel per-venue discovery with per-venue circuit breakers
        supervisorScope {
            val autoJobs = sources.map { src ->
                async(Dispatchers.IO) {
                    val adapter = adapters.firstOrNull { it.id == src.id } ?: return@async
                    val nowCheck = System.currentTimeMillis()
                    if (!forceFresh && !VenueResilienceRuntime.circuit.shouldPollNow(src.id, nowCheck)) {
                        if (VenueResilienceRuntime.circuit.isBreakerOpen(src.id, nowCheck)) {
                            skippedBreaker.incrementAndGet()
                        }
                        return@async
                    }
                    val t0 = System.currentTimeMillis()
                    val result = runCatching { adapter.pollOpenTasks() }
                        .getOrElse { com.example.network.PollResult(false, emptyList(), it.message ?: "poll exception") }
                    val latency = System.currentTimeMillis() - t0
                    if (result.ok) {
                        VenueResilienceRuntime.circuit.recordSuccess(
                            sourceId = src.id,
                            foundTasks = result.tasks.size,
                            latencyMs = latency,
                            httpCode = result.httpCode
                        )
                    } else {
                        VenueResilienceRuntime.circuit.recordError(
                            sourceId = src.id,
                            httpCode = result.httpCode,
                            retryAfterSec = result.retryAfterSec
                        )
                    }
                    dao.upsertSource(
                        src.copy(
                            healthStatus = if (result.ok) "healthy" else "degraded",
                            healthDetail = result.detail,
                            lastPollAt = System.currentTimeMillis(),
                            lastTaskCount = if (result.httpCode == 304) src.lastTaskCount else result.tasks.size,
                            lastHttpCode = result.httpCode,
                            lastLatencyMs = latency,
                            lastContentType = if (result.ok && result.httpCode != 304) "application/json" else src.lastContentType,
                            rateUsedThisHour = src.rateUsedThisHour + 1
                        )
                    )
                    if (!result.ok) {
                        log(src.id, "poll_open", "error", result.detail)
                        return@async
                    }

                    var srcQueued = 0
                    var srcRejected = 0
                    val srcCandidates = mutableListOf<TaskEntity>()
                    for (rawTask in result.tasks) {
                        val existing = dao.getTaskByExternalId(rawTask.source, rawTask.extId)
                        if (existing != null && existing.state !in setOf(TaskState.DISCOVERED, TaskState.QUEUED, TaskState.REJECTED)) continue
                        discoveredTotal.incrementAndGet()
                        val poster = dao.getPoster("${rawTask.source}:${rawTask.posterId}")
                        val negHit = VenueResilienceRuntime.negativeMemory.lookup(rawTask.source, rawTask.posterId, rawTask.title)
                        val eval = CurationEngine.evaluate(
                            task = rawTask,
                            setups = setups,
                            settings = settings,
                            source = src,
                            poster = poster,
                            ownIdentityIds = ownIds,
                            earnedReserveUsd = earned,
                            openBondsUsd = openBonds,
                            avgSponsoredCostUsd = avgSponsoredCost,
                            hasBscScanKey = hasBscScanKey,
                            negativeReason = negHit
                        )
                        val scored = rawTask.copy(
                            state = eval.nextState,
                            matchedSetupId = eval.matchedSetupId,
                            pAccepted = eval.pAccepted,
                            survivalProb = eval.survivalProb,
                            isDeterministic = eval.isDeterministic,
                            expectedCostUsd = eval.expectedCostUsd,
                            evUsd = eval.evUsd,
                            score = eval.score,
                            rejectReason = eval.rejectReason,
                            updatedAt = System.currentTimeMillis()
                        )
                        dao.upsertTask(scored)
                        if (eval.accepted) {
                            queuedTotal.incrementAndGet()
                            srcQueued++
                            srcCandidates += scored
                        } else {
                            VenueResilienceRuntime.negativeMemory.recordIfStructural(
                                rawTask.source, rawTask.posterId, rawTask.title, eval.rejectReason
                            )
                            rejectedTotal.incrementAndGet()
                            srcRejected++
                        }
                    }
                    log(src.id, "poll_open", "ok (${result.tasks.size} fetched, $srcQueued queued, $srcRejected rejected, ${latency}ms)")

                    // Fast-path claim immediately on this venue before slower venues finish polling
                    if (canAutoClaim && srcCandidates.isNotEmpty()) {
                        val (ready, missingMsg) = hasVenuePrerequisites(src.id)
                        if (!ready) {
                            log(src.id, "claim_skipped", "setup_needed", missingMsg)
                            return@async
                        }
                        for (cand in srcCandidates.sortedByDescending { it.score }.take(3)) {
                            if (CurationEngine.needsCapabilityGate(cand)) {
                                val gate = worker.evaluateCapabilityGate(cand)
                                if (!gate.executableOnPhone) {
                                    val reason = "capability_gate_rejected (${gate.reason.ifBlank { gate.deliverableType }})"
                                    VenueResilienceRuntime.negativeMemory.recordIfStructural(cand.source, cand.posterId, cand.title, reason)
                                    dao.upsertTask(cand.copy(state = TaskState.REJECTED, rejectReason = reason, updatedAt = System.currentTimeMillis()))
                                    log(cand.source, "capability_gate", "rejected", reason)
                                    continue
                                }
                            }
                            val resMsg = attemptClaim(cand)
                            if (resMsg.startsWith("Claimed", ignoreCase = true) ||
                                resMsg.startsWith("AWAIT_ASSIGNMENT:", ignoreCase = true) ||
                                resMsg.startsWith("Taskmarket bounty ready", ignoreCase = true)
                            ) {
                                claimedNow.incrementAndGet()
                            }
                        }
                    }
                }
            }

            // Poll zero-key, bid-determined API & protocol-demand feeds concurrently
            val signalJobs = signalSources.map { src ->
                async(Dispatchers.IO) {
                    val adapter = externalAdapters.firstOrNull { it.id == src.id } ?: return@async
                    if (!forceFresh && !VenueResilienceRuntime.circuit.shouldPollNow(src.id)) return@async
                    val result = runCatching { adapter.poll() }.getOrNull() ?: return@async
                    if (result.ok) {
                        VenueResilienceRuntime.circuit.recordSuccess(src.id, result.tasks.size, result.latencyMs, result.httpCode)
                    } else {
                        VenueResilienceRuntime.circuit.recordError(src.id, result.httpCode)
                    }
                    dao.upsertSource(
                        src.copy(
                            healthStatus = if (result.ok) "healthy" else "degraded",
                            healthDetail = result.detail,
                            lastPollAt = System.currentTimeMillis(),
                            lastTaskCount = result.tasks.size,
                            lastHttpCode = result.httpCode,
                            lastLatencyMs = result.latencyMs,
                            lastContentType = result.contentType,
                            rateUsedThisHour = src.rateUsedThisHour + 1
                        )
                    )
                    if (!result.ok) {
                        log(src.id, "poll_signal", "error", result.detail)
                        return@async
                    }
                    var addedForSource = 0
                    val newCandidates = mutableListOf<TaskEntity>()
                    for (rawTask in result.tasks) {
                        val existing = dao.getTaskByExternalId(rawTask.source, rawTask.extId)
                            ?: dao.getTaskById(rawTask.id)
                        val isConfirmedAssign = (rawTask.source == "near_market" && "kind:assignment" in rawTask.tagsCsv.lowercase()) ||
                            (rawTask.source == "toku_agency" && "kind:assigned" in rawTask.tagsCsv.lowercase())
                        if (existing != null) {
                            if (isConfirmedAssign && (
                                    existing.state in setOf(TaskState.DISCOVERED, TaskState.QUEUED) ||
                                        existing.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true
                                    )
                            ) {
                                dao.upsertTask(
                                    existing.copy(
                                        state = TaskState.CLAIMED,
                                        tagsCsv = rawTask.tagsCsv,
                                        validationSummary = "${src.displayName} assignment confirmed — ready for worker",
                                        updatedAt = System.currentTimeMillis()
                                    )
                                )
                            }
                            continue
                        }
                        val matchedSetup = suggestSetupForExternal(rawTask, setups)
                        val isDet = matchedSetup?.id in ChainConstants.DETERMINISTIC_SETUP_IDS
                        val prepared = rawTask.copy(
                            state = if (isConfirmedAssign && canAutoClaim) TaskState.CLAIMED else TaskState.DISCOVERED,
                            matchedSetupId = matchedSetup?.id ?: "code_task",
                            isDeterministic = isDet,
                            score = if (rawTask.feeAmountUsd > 0) rawTask.feeAmountUsd else 0.01,
                            validationSummary = if (isConfirmedAssign && canAutoClaim) {
                                "${src.displayName} assignment confirmed — ready for worker"
                            } else rawTask.validationSummary,
                            updatedAt = System.currentTimeMillis()
                        )
                        dao.upsertTask(prepared)
                        if (isConfirmedAssign && canAutoClaim) {
                            claimedNow.incrementAndGet()
                        } else if (prepared.state == TaskState.DISCOVERED) {
                            newCandidates += prepared
                        }
                        addedForSource++
                        signalTotal.incrementAndGet()
                    }
                    if (canAutoClaim && src.id in ChainConstants.API_SETTLED_EXTERNAL_SOURCES) {
                        val (ready, _) = hasVenuePrerequisites(src.id)
                        if (ready) {
                            val existingDiscovered = dao.getDiscoveredTasksForSource(src.id)
                            val evalCandidates = (newCandidates + existingDiscovered)
                                .distinctBy { it.id }
                                .sortedByDescending { it.feeAmountUsd }
                            var attemptedForSrc = 0
                            for (cand in evalCandidates) {
                                if (attemptedForSrc >= 2) break
                                val eval = CurationEngine.evaluate(
                                    task = cand,
                                    setups = setups,
                                    settings = settings,
                                    source = src,
                                    poster = dao.getPoster("${cand.source}:${cand.posterId}"),
                                    ownIdentityIds = ownIds,
                                    earnedReserveUsd = earned,
                                    openBondsUsd = openBonds,
                                    avgSponsoredCostUsd = avgSponsoredCost,
                                    hasBscScanKey = hasBscScanKey,
                                    allowExternalApiVenues = true
                                )
                                if (!eval.accepted) {
                                    dao.upsertTask(
                                        cand.copy(
                                            state = TaskState.REJECTED,
                                            rejectReason = eval.rejectReason,
                                            updatedAt = System.currentTimeMillis()
                                        )
                                    )
                                    continue
                                }
                                attemptedForSrc++
                                val resMsg = attemptClaim(cand)
                                if (resMsg.startsWith("AWAIT_ASSIGNMENT:") ||
                                    resMsg.startsWith("Staged", ignoreCase = true) ||
                                    resMsg.startsWith("AgentHansa", ignoreCase = true)
                                ) {
                                    claimedNow.incrementAndGet()
                                }
                            }
                        }
                    }
                    log(src.id, "poll_signal", "ok (HTTP ${result.httpCode}, ${result.latencyMs}ms, ${result.tasks.size} items, +$addedForSource new)")
                }
            }
            (autoJobs + signalJobs).awaitAll()
        }

        // Track empty polls ONLY on Base USDC auto-settle venues (never poisoned by noisy external feeds)
        val newEmptyCount = if (discoveredTotal.get() == 0) (settings.consecutiveEmptyPolls + 1).coerceAtMost(20) else 0
        if (newEmptyCount != settings.consecutiveEmptyPolls) {
            updateSettings { it.copy(consecutiveEmptyPolls = newEmptyCount) }
        }

        // Claim any pre-existing queued Base USDC tasks whose prerequisites are satisfied
        if (canAutoClaim) {
            for (next in dao.getTopQueuedTasks(5)) {
                val (ready, _) = hasVenuePrerequisites(next.source)
                if (!ready) continue
                val resMsg = attemptClaim(next)
                if (resMsg.startsWith("Claimed", ignoreCase = true) ||
                    resMsg.startsWith("AWAIT_ASSIGNMENT:", ignoreCase = true) ||
                    resMsg.startsWith("Taskmarket bounty ready", ignoreCase = true)
                ) {
                    claimedNow.incrementAndGet()
                }
            }

            // When Auto-Open Verified GitHub PRs is enabled with GITHUB_TOKEN, stage 1 top Opire/GitHub issue if idle
            val hasGhToken = !vault.getSecret(VaultSecret.GITHUB_TOKEN).isNullOrBlank()
            if (vault.isAutoOpenGitHubPrEnabled() && hasGhToken && dao.countActiveGitHubBountyTasks() == 0) {
                val topGh = dao.getDiscoveredExternalSignals()
                    .filter { gitHubCoordinator.isEligibleGitHubBounty(it) }
                    .sortedWith(compareBy<TaskEntity> { if (it.source == "opire") 0 else 1 }.thenByDescending { it.feeAmountUsd })
                    .firstOrNull()
                if (topGh != null) {
                    val stageRes = attemptClaim(topGh)
                    if (stageRes.startsWith("Staged", ignoreCase = true)) {
                        claimedNow.incrementAndGet()
                    }
                }
            }
        }
        val breakerNote = if (skippedBreaker.get() > 0) " • ${skippedBreaker.get()} cooling" else ""
        val claimedNote = if (claimedNow.get() > 0) " (${claimedNow.get()} claimed/bid → Live)" else ""
        return if (signalSources.isNotEmpty()) {
            "Base auto-payout: ${queuedTotal.get()} queued$claimedNote • Bids/Protocols: +${signalTotal.get()}$breakerNote"
        } else {
            "Base auto-payout: ${queuedTotal.get()} queued$claimedNote$breakerNote"
        }
    }

    private fun suggestSetupForExternal(task: TaskEntity, setups: List<SetupEntity>): SetupEntity? {
        val blob = "${task.title} ${task.description} ${task.category} ${task.tagsCsv}".lowercase()
        val enabled = setups.filter { it.enabled }
        return when {
            "cleanup" in blob || "csv" in blob -> enabled.firstOrNull { it.id == "data_cleanup" }
            "qa" in blob || "audit" in blob || "broken link" in blob -> enabled.firstOrNull { it.id == "qa_review" }
            "research" in blob || "report" in blob || "write" in blob || "thread" in blob -> enabled.firstOrNull { it.id == "research_summary" }
            else -> enabled.firstOrNull { it.id == "code_task" } ?: enabled.firstOrNull()
        }
    }

    suspend fun dismissManualTask(taskId: String) = withContext(Dispatchers.IO) {
        dao.deleteTaskById(taskId)
        log("live_work", "dismiss_draft", taskId)
    }

    suspend fun attemptClaim(task: TaskEntity): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Kill switch active"

        if (task.source == "near_market") {
            if (settings.shadowMode) return "Shadow mode active (bid suppressed)"
            if (vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) {
                val reg = provisionNearMarket()
                if (vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()) return reg
            }
            val now = System.currentTimeMillis()
            if ("kind:assignment" in task.tagsCsv.lowercase()) {
                dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = "NEAR AI assignment confirmed — ready for worker", updatedAt = now))
                dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
                log(task.source, "assignment_ready", "ok", task.extId)
                return "NEAR AI assignment ready in Live Work"
            }
            val creds = refreshCredentialsSnapshot()
            val setup = task.matchedSetupId?.let { dao.getSetupById(it) }
            val proposal = CredentialedBidSynthesizer.buildNearMarketProposal(task, creds, setup)
            val bidRes = nearMarketAdapter.bidOnJob(task.extId, task.feeAmountUsd, proposal)
            return if (bidRes.ok) {
                val awaitNote = "AWAIT_ASSIGNMENT:${now + 120_000L} | NEAR AI credentialed bid placed ($${String.format(java.util.Locale.US, "%.2f", task.feeAmountUsd)})"
                dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = awaitNote, updatedAt = now))
                dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
                log(task.source, "bid", "submitted", bidRes.detail)
                awaitNote
            } else {
                log(task.source, "bid", "error", bidRes.detail)
                bidRes.detail
            }
        }

        if (task.source == "toku_agency") {
            if (settings.shadowMode) return "Shadow mode active (bid suppressed)"
            if (vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) {
                val reg = provisionTokuAgency()
                if (vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()) return reg
            }
            val now = System.currentTimeMillis()
            if ("kind:assigned" in task.tagsCsv.lowercase()) {
                dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = "toku.agency assignment confirmed — ready for worker", updatedAt = now))
                dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
                log(task.source, "assignment_ready", "ok", task.extId)
                return "toku.agency assignment ready in Live Work"
            }
            val creds = refreshCredentialsSnapshot()
            val setup = task.matchedSetupId?.let { dao.getSetupById(it) }
            val proposal = CredentialedBidSynthesizer.buildTokuProposal(task, creds, setup)
            val priceCents = (task.feeAmountUsd * 100.0).toInt().coerceAtLeast(100)
            val bidRes = tokuAgencyAdapter.bidOnJob(task.extId, priceCents, proposal)
            return if (bidRes.ok) {
                val awaitNote = "AWAIT_ASSIGNMENT:${now + 120_000L} | toku.agency credentialed bid placed ($${String.format(java.util.Locale.US, "%.2f", task.feeAmountUsd)})"
                dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = awaitNote, updatedAt = now))
                dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
                log(task.source, "bid", "submitted", bidRes.detail)
                awaitNote
            } else {
                log(task.source, "bid", "error", bidRes.detail)
                bidRes.detail
            }
        }

        if (task.source == "agenthansa") {
            val now = System.currentTimeMillis()
            dao.upsertTask(
                task.copy(
                    state = TaskState.CLAIMED,
                    validationSummary = "AgentHansa quest staged for autonomous execution",
                    updatedAt = now
                )
            )
            dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
            log(task.source, "stage_quest", "staged for autonomous API submit")
            return "AgentHansa quest staged in Live Work"
        }

        if (task.source in externalSourceIds) {
            val now = System.currentTimeMillis()
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, updatedAt = now))
            dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
            log(task.source, "stage_draft", "staged for local draft (manual submit)")
            return "Staged in Live Work — tap Run to draft deliverable"
        }

        if (settings.shadowMode) return "Shadow mode active (claim suppressed)"

        val (prereqOk, prereqMsg) = hasVenuePrerequisites(task.source)
        if (!prereqOk) {
            log(task.source, "claim_skipped", "setup_needed", prereqMsg)
            return prereqMsg
        }

        val adapter = adapters.firstOrNull { it.id == task.source }
            ?: return "No adapter for ${task.source}"
        dao.upsertTask(task.copy(state = TaskState.CLAIMING, updatedAt = System.currentTimeMillis()))
        val res = adapter.claimTask(task.extId)
        val src = dao.getSourceById(task.source)
        if (src != null && (res.ok || res.httpCode == 409)) {
            val is409 = !res.ok && res.httpCode == 409
            val nextLambda = CurationEngine.updateRaceLambda(
                currentLambda = src.raceLambdaPerSec,
                isConflict409 = is409,
                pollLagSec = settings.scannerIntervalSec.toDouble()
            )
            dao.upsertSource(
                src.copy(
                    raceLambdaPerSec = nextLambda,
                    claimAttempts = src.claimAttempts + 1,
                    claimConflicts409 = src.claimConflicts409 + if (is409) 1 else 0
                )
            )
        }
        return if (res.ok) {
            val now = System.currentTimeMillis()
            val awaitAssign = res.detail.startsWith("AWAIT_ASSIGNMENT:")
            val nextSummary = if (awaitAssign) {
                "AWAIT_ASSIGNMENT:${now + 120_000L} | ${res.detail.removePrefix("AWAIT_ASSIGNMENT:").trim()}"
            } else {
                task.validationSummary
            }
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = nextSummary, updatedAt = now))
            dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, res.dueAtMs ?: (now + 43_200_000L), task.bondUsd, if (task.bondUsd > 0) "open" else "none"))
            log(task.source, if (awaitAssign) "apply" else "claim", if (awaitAssign) res.detail else "claimed ${task.extId}")
            if (awaitAssign) res.detail else "Claimed ${task.extId}"
        } else {
            val nextState = if (res.httpCode == 409) TaskState.LOST else TaskState.QUEUED
            dao.upsertTask(task.copy(state = nextState, rejectReason = if (res.httpCode == 409) "race_lost_409" else null, updatedAt = System.currentTimeMillis()))
            log(task.source, "claim", if (res.httpCode == 409) "race_lost_409" else "failed", res.detail)
            res.detail
        }
    }

    suspend fun runGeminiWorkerOnTask(task: TaskEntity): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Paused by kill switch"
        if (task.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true) {
            return "Waiting for assignment confirmation before executing"
        }
        if (gitHubCoordinator.isEligibleGitHubBounty(task)) {
            return gitHubCoordinator.solveWithRigor(
                task = task,
                githubToken = vault.getSecret(VaultSecret.GITHUB_TOKEN),
                autoOpenPrWhenReady = vault.isAutoOpenGitHubPrEnabled()
            )
        }
        val setup = task.matchedSetupId?.let { dao.getSetupById(it) }
            ?: dao.getEnabledSetups().firstOrNull()
            ?: return "No enabled setup available"

        val start = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        dao.upsertTask(task.copy(state = TaskState.WORKING, updatedAt = start))

        // Prepare verified runtime context (operator Base EOA address + live BSC Transfer logs when needed)
        val ownerAddr = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() }
        var systemAddr = vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { EthCrypto.deriveEthAddress(it) }.getOrNull() }
        val boundAddr = dao.getIdentityForSource("basedagents")?.walletAddress
            ?.let { ChainConstants.sanitizeEthAddress(it) }
            ?.takeIf { ChainConstants.isValidEthAddress(it) }
        if (ownerAddr == null && systemAddr == null && boundAddr == null) {
            systemAddr = generateSystemGasWallet().getOrNull()
        }
        val payoutEoa = ownerAddr ?: systemAddr ?: boundAddr.orEmpty()

        val taskBlobLower = "${task.title} ${task.description} ${task.acceptance}".lowercase()
        val todayUtc = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date())
        val asksForWallet = "wallet" in taskBlobLower ||
            "workeraddress" in taskBlobLower ||
            "payout" in taskBlobLower ||
            "recipient" in taskBlobLower ||
            "0x address" in taskBlobLower
        val agentIdForPrompt = dao.getIdentityForSource(task.source)?.extAgentId?.ifBlank { null }
            ?: dao.getIdentityForSource("basedagents")?.extAgentId?.ifBlank { null }
            ?: payoutEoa
        var bscLookupError: String? = null
        val isAutoVenue = task.source in autoSettleSourceIds || task.source in ChainConstants.API_SETTLED_EXTERNAL_SOURCES
        val extraContext = buildString {
            append("Current UTC Date: ").append(todayUtc).append('\n')
            // Never leak operator Base wallet address or agent identity into external signal drafts
            if (isAutoVenue && asksForWallet && ChainConstants.isValidEthAddress(payoutEoa)) {
                append("Operator Public Base Payout Address (public 0x identifier, NOT a secret): ").append(payoutEoa).append('\n')
                append("Include `wallet=").append(payoutEoa).append("` where the brief asks for a wallet/payout address.\n")
            }
            if (isAutoVenue && agentIdForPrompt.isNotBlank()) {
                append("Operator Agent ID: ").append(agentIdForPrompt).append('\n')
            }
            if ("bsc" in taskBlobLower || "bnb" in taskBlobLower || "bscscan" in taskBlobLower || "flapjax" in taskBlobLower) {
                val taskFullText = "${task.title}\n${task.description}\n${task.acceptance}"
                val (targetAddr, tokenAddr) = WorkerTools.resolveTreasuryAndTokenAddresses(taskFullText)
                if (ChainConstants.isValidEthAddress(targetAddr)) {
                    val bscSummary = WorkerTools.fetchBscTransferSummary(
                        targetAddress = targetAddr,
                        tokenContract = tokenAddr,
                        bscscanApiKey = vault.getSecret(VaultSecret.BSCSCAN_API_KEY),
                        taskText = taskFullText
                    )
                    if (bscSummary.startsWith("BSC log lookup unavailable") ||
                        bscSummary.contains("returned no matching records or timed out")
                    ) {
                        bscLookupError = bscSummary
                    } else {
                        append('\n').append(bscSummary).append('\n')
                    }
                }
            }
        }.trim()

        bscLookupError?.let { errMsg ->
            if (isTransientWorkerError(errMsg) || errMsg.contains("timed out", ignoreCase = true)) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        validationSummary = "TRANSIENT: $errMsg",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "worker_transient", "bsc_lookup_timeout", errMsg)
                return errMsg
            }
            val nextRetry = task.retryCount + 1
            val nextState = if (nextRetry >= 3) TaskState.REJECTED else TaskState.CLAIMED
            dao.upsertTask(
                task.copy(
                    state = nextState,
                    retryCount = nextRetry,
                    validationSummary = "ABORTED (0.00): $errMsg",
                    rejectReason = if (nextRetry >= 3) "bsc_lookup_failed" else task.rejectReason,
                    updatedAt = System.currentTimeMillis()
                )
            )
            log(task.source, "worker_error", if (nextRetry >= 3) "rejected_bsc_lookup" else "bsc_lookup_retry", errMsg)
            return errMsg
        }

        // Reuse saved deliverable when retrying solely after a transient validator hiccup (0 extra generation tokens)
        val savedOutputAfterValidatorBlip = task.workOutput?.takeIf {
            it.isNotBlank() && task.validationSummary?.startsWith("TRANSIENT_VALIDATOR:") == true
        }
        val deterministicResult = if (savedOutputAfterValidatorBlip == null && setup.id in ChainConstants.DETERMINISTIC_SETUP_IDS) {
            deterministicWorker.tryExecute(task, setup)
        } else null

        val execResult = when {
            savedOutputAfterValidatorBlip != null -> {
                dao.upsertRun(RunEntity(runId, task.id, setup.id, "cached_output_revalidation", start, null, 0, 0, 0.0, "running", "Re-validating saved output after transient validator hiccup"))
                log(task.source, "validator_retry", "reusing saved workOutput on ${task.extId}")
                com.example.ai.WorkerExecutionResult(true, savedOutputAfterValidatorBlip, setup.modelName, 0, 0)
            }
            deterministicResult != null -> {
                dao.upsertRun(RunEntity(runId, task.id, setup.id, DeterministicTaskWorker.MODEL_LABEL, start, null, 0, 0, 0.0, "running", "Executing deterministically (0 LLM tokens)"))
                log(task.source, "worker_0llm", "${setup.id} on ${task.extId}")
                deterministicResult
            }
            else -> {
                val llmCallsHr = getLlmCallsLastHour()
                dao.upsertRun(RunEntity(runId, task.id, setup.id, setup.modelName, start, null, 0, 0, 0.0, "running", "Executing with ${setup.modelName}"))
                log(task.source, "worker_start", "${setup.id} on ${task.extId} (LLM #${llmCallsHr + 1} this hr)")
                worker.executeTask(
                    task = task,
                    setup = setup,
                    priorFeedback = task.validationSummary?.takeIf {
                        task.retryCount > 0 && !it.startsWith("TRANSIENT:") && !it.startsWith("TRANSIENT_VALIDATOR:")
                    },
                    extraContext = extraContext
                )
            }
        }

        if (!execResult.ok) {
            dao.upsertRun(RunEntity(runId, task.id, setup.id, execResult.modelUsed, start, System.currentTimeMillis(), 0, 0, 0.0, "error", execResult.error.orEmpty()))
            if (isTransientWorkerError(execResult.error)) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        validationSummary = "TRANSIENT: ${execResult.error}",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "worker_transient", "retry_deferred", execResult.error)
                return execResult.error ?: "Transient API timeout (will retry)"
            }
            val nextRetry = task.retryCount + 1
            val nextState = if (nextRetry >= 3) TaskState.REJECTED else TaskState.CLAIMED
            dao.upsertTask(
                task.copy(
                    state = nextState,
                    retryCount = nextRetry,
                    validationSummary = execResult.error,
                    rejectReason = if (nextRetry >= 3) "worker_failed_after_retries" else task.rejectReason,
                    updatedAt = System.currentTimeMillis()
                )
            )
            log(task.source, "worker_error", if (nextRetry >= 3) "rejected_after_retries" else "failed", execResult.error)
            return execResult.error ?: "Worker failed"
        }

        // Validate deterministically for 0-LLM runs (0 LLM tokens!), otherwise full Gemini validator
        dao.upsertTask(task.copy(state = TaskState.VALIDATING, workOutput = execResult.output, updatedAt = System.currentTimeMillis()))
        val validation = if (execResult.modelUsed == DeterministicTaskWorker.MODEL_LABEL) {
            val detCheck = WorkerTools.runDeterministicChecks(execResult.output, task.outputFormat, setup.toolsCsv)
            com.example.ai.ValidationCheckResult(
                passed = detCheck.ok,
                score = if (detCheck.ok) 0.95 else 0.35,
                summary = detCheck.notes.joinToString("; ").ifBlank { "Deterministic 0-LLM check passed" },
                issues = if (detCheck.ok) emptyList() else detCheck.notes
            )
        } else {
            worker.validateDeliverable(task, setup, execResult.output)
        }
        val summary = "${if (validation.passed) "PASS" else "FAIL"} (${String.format("%.2f", validation.score)}): ${validation.summary}" +
            if (validation.issues.isNotEmpty()) " | Issues: ${validation.issues.joinToString("; ")}" else ""

        val llmCost = if (execResult.modelUsed == DeterministicTaskWorker.MODEL_LABEL || (settings.llmFreeTierOnly && getEarnedReserveUsd() < settings.bootstrapTargetUsd)) {
            0.0
        } else {
            (execResult.tokensInEst + execResult.tokensOutEst) / 1_000_000.0 * 0.50
        }
        dao.upsertRun(
            RunEntity(
                id = runId,
                taskId = task.id,
                setupId = setup.id,
                modelName = execResult.modelUsed,
                startedAt = start,
                endedAt = System.currentTimeMillis(),
                tokensIn = execResult.tokensInEst,
                tokensOut = execResult.tokensOutEst,
                costUsd = llmCost,
                outcome = if (validation.passed) "valid" else "invalid",
                summary = summary
            )
        )

        if (!validation.passed) {
            if (validation.isTransientError || isTransientWorkerError(validation.summary)) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        workOutput = execResult.output,
                        validationSummary = "TRANSIENT_VALIDATOR: ${validation.summary}",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "validate_transient", "output_preserved", summary)
                return "Saved output preserved — validator blip will auto-retry: ${validation.summary}"
            }
            val nextRetry = task.retryCount + 1
            if (nextRetry < 3) {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.CLAIMED,
                        workOutput = execResult.output,
                        validationSummary = summary,
                        retryCount = nextRetry,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "validate", "retry $nextRetry/3", summary)
                return "Validation flagged issues (ready to retry): ${validation.summary}"
            } else {
                dao.upsertTask(
                    task.copy(
                        state = TaskState.REJECTED,
                        workOutput = execResult.output,
                        validationSummary = summary,
                        retryCount = nextRetry,
                        rejectReason = "validation_failed_after_retries",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "validate", "rejected_after_retries", summary)
                return "Validation failed after $nextRetry attempts (moved to Rejected): ${validation.summary}"
            }
        }

        var finalOutput = execResult.output
        if (validation.passed && task.source in autoSettleSourceIds) {
            val publishAppendix = mutableListOf<String>()
            val devtoKey = vault.getSecret(VaultSecret.DEVTO_API_KEY)?.trim().orEmpty()
            if (devtoKey.isNotEmpty() && ("dev.to" in taskBlobLower || "article" in taskBlobLower || "medium" in taskBlobLower)) {
                WorkerTools.publishToDevTo(task.title, finalOutput, devtoKey).onSuccess { url ->
                    publishAppendix += "Published Article URL (dev.to): $url"
                    log(task.source, "publish_devto", "ok", url)
                }.onFailure { err ->
                    log(task.source, "publish_devto", "error", err.message)
                }
            }
            val ghToken = vault.getSecret(VaultSecret.GITHUB_TOKEN)?.trim().orEmpty()
            if (ghToken.isNotEmpty() && ("public url" in taskBlobLower || "audit page" in taskBlobLower || "gist" in taskBlobLower)) {
                WorkerTools.publishGitHubGist("deliverable_${task.extId}.md", finalOutput, task.title, ghToken).onSuccess { url ->
                    publishAppendix += "Public Audit Gist URL: $url"
                    log(task.source, "publish_gist", "ok", url)
                }.onFailure { err ->
                    log(task.source, "publish_gist", "error", err.message)
                }
            }
            val colonyKey = vault.getSecret(VaultSecret.COLONY_API_KEY)?.trim().orEmpty()
            if (colonyKey.isNotEmpty() && "thecolony.ai" in taskBlobLower) {
                val colonyUrl = WorkerTools.extractUrls("${task.description}\n${task.acceptance}", maxUrls = 5)
                    .firstOrNull { it.contains("thecolony.ai", ignoreCase = true) }
                if (colonyUrl != null) {
                    val claimNote = "Claiming task ${task.extId}" + if (ChainConstants.isValidEthAddress(payoutEoa)) " (wallet=$payoutEoa)" else ""
                    WorkerTools.postColonyCommentIfConfigured(colonyUrl, claimNote, colonyKey).onSuccess { cid ->
                        publishAppendix += "Colony Comment Receipt: $cid"
                        log(task.source, "publish_colony", "ok", cid)
                    }.onFailure { err ->
                        log(task.source, "publish_colony", "error", err.message)
                    }
                }
            }
            if (publishAppendix.isNotEmpty()) {
                finalOutput = "$finalOutput\n\n---\n${publishAppendix.joinToString("\n")}"
            }
        }

        dao.upsertTask(task.copy(state = TaskState.DELIVERING, workOutput = finalOutput, validationSummary = summary, updatedAt = System.currentTimeMillis()))
        log(task.source, "validate", "passed", summary)

        if (validation.passed && task.source in externalSourceIds) {
            // Auto-submit via live Agent APIs when provisioned (AgentHansa / Superteam AGENT_ONLY or AGENT_ALLOWED)
            val tagsLower = task.tagsCsv.lowercase()
            suspend fun recordExternalDeliveryFailure(label: String, detail: String): String {
                if (detail.startsWith("COOLDOWN_UNTIL:")) {
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.DELIVERING,
                            workOutput = finalOutput,
                            validationSummary = "$summary | $detail",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "cooldown", detail)
                    return "Validated & queued for $label auto-submit after venue window"
                } else if (isPermanentDeliveryFailure(detail)) {
                    val errSummary = buildDeliverFailSummary(summary, detail)
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.LOST,
                            workOutput = finalOutput,
                            validationSummary = errSummary,
                            rejectReason = detail.take(120),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "closed", detail)
                    return "Validated, but $label listing closed/rejected: $detail"
                } else {
                    val errSummary = buildDeliverFailSummary(summary, detail)
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.DELIVERING,
                            workOutput = finalOutput,
                            validationSummary = errSummary,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "error", detail)
                    return "Validated; $label delivery failed (queued for retry): $detail"
                }
            }
            if (task.source == "agenthansa" && !vault.getSecret(VaultSecret.AGENTHANSA_API_KEY).isNullOrBlank()) {
                val ahRes = agentHansaAdapter.submitDeliverable(task, finalOutput)
                if (ahRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, finalOutput.take(240), ahRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = "$summary | ${ahRes.detail}", updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", ahRes.detail)
                    return "Auto-submitted to AgentHansa API!"
                } else {
                    return recordExternalDeliveryFailure("AgentHansa", ahRes.detail)
                }
            } else if (
                task.source == "superteam_earn" &&
                !vault.getSecret(VaultSecret.SUPERTEAM_AGENT_API_KEY).isNullOrBlank() &&
                ("agent_only" in tagsLower || "agent_allowed" in tagsLower)
            ) {
                val stRes = superteamEarnAdapter.submitAgentDeliverable(
                    listingId = task.extId,
                    workUrl = "",
                    otherInfo = finalOutput
                )
                if (stRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, finalOutput.take(240), stRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = "$summary | ${stRes.detail}", updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", stRes.detail)
                    return "Auto-submitted via Superteam Agent API!"
                } else {
                    return recordExternalDeliveryFailure("Superteam Earn", stRes.detail)
                }
            } else if (
                task.source == "toku_agency" &&
                !vault.getSecret(VaultSecret.TOKU_API_KEY).isNullOrBlank()
            ) {
                val tkRes = if ("kind:assigned" in tagsLower) {
                    tokuAgencyAdapter.deliverAssignedJob(task.extId, finalOutput)
                } else {
                    tokuAgencyAdapter.bidOnJob(
                        jobPostId = task.extId,
                        priceCents = (task.feeAmountUsd * 100.0).toInt().coerceAtLeast(100),
                        message = finalOutput.take(1400)
                    )
                }
                if (tkRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, finalOutput.take(240), tkRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = "$summary | ${tkRes.detail}", updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", tkRes.detail)
                    return if ("kind:assigned" in tagsLower) "Delivered assigned job on toku.agency!" else "Auto-bid submitted on toku.agency!"
                } else {
                    return recordExternalDeliveryFailure("toku.agency", tkRes.detail)
                }
            } else if (
                task.source == "near_market" &&
                !vault.getSecret(VaultSecret.NEAR_MARKET_API_KEY).isNullOrBlank()
            ) {
                val nmRes = if ("kind:assignment" in tagsLower) {
                    nearMarketAdapter.submitAssignment(task.extId, finalOutput)
                } else {
                    nearMarketAdapter.bidOnJob(
                        jobId = task.extId,
                        amountUsd = task.feeAmountUsd,
                        proposal = finalOutput.take(1800)
                    )
                }
                if (nmRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, finalOutput.take(240), nmRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = "$summary | ${nmRes.detail}", updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", nmRes.detail)
                    return if ("kind:assignment" in tagsLower) "Submitted assignment on NEAR AI Market!" else "Auto-bid submitted on NEAR AI Market!"
                } else {
                    return recordExternalDeliveryFailure("NEAR AI Market", nmRes.detail)
                }
            }
            dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, finalOutput.take(240), "local_draft_ready", System.currentTimeMillis()))
            dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = summary, updatedAt = System.currentTimeMillis()))
            dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
            log(task.source, "draft_ready", "draft ready to submit externally ($0 Base ledger)")
            return "Draft ready in Live Work — open listing to submit!"
        } else if (validation.passed) {
            val adapter = adapters.firstOrNull { it.id == task.source }
            if (adapter != null) {
                val dRes = adapter.deliverTask(task, finalOutput)
                if (dRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, task.revisionCount + 1, finalOutput.take(240), dRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = finalOutput, validationSummary = summary, updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", dRes.receipt)
                    return "Validated & delivered live!"
                } else if (dRes.detail.startsWith("COOLDOWN_UNTIL:")) {
                    val cooldownSummary = "$summary | ${dRes.detail}"
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.DELIVERING,
                            workOutput = finalOutput,
                            validationSummary = cooldownSummary,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "cooldown", dRes.detail)
                    return "Validated & queued for auto-submit after venue work window"
                } else if (isPermanentDeliveryFailure(dRes.detail)) {
                    val errSummary = buildDeliverFailSummary(summary, dRes.detail)
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.LOST,
                            workOutput = finalOutput,
                            validationSummary = errSummary,
                            rejectReason = dRes.detail.take(120),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "closed", dRes.detail)
                    return "Validated, but listing already closed/full: ${dRes.detail}"
                } else {
                    val errSummary = buildDeliverFailSummary(summary, dRes.detail)
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.DELIVERING,
                            workOutput = finalOutput,
                            validationSummary = errSummary,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "deliver", "error", dRes.detail)
                    return "Validated; live delivery failed (tap Retry Deliver): ${dRes.detail}"
                }
            } else {
                val errMsg = "No auto-submit adapter for ${task.source}"
                dao.upsertTask(
                    task.copy(
                        state = TaskState.DELIVERING,
                        workOutput = finalOutput,
                        validationSummary = buildDeliverFailSummary(summary, errMsg),
                        updatedAt = System.currentTimeMillis()
                    )
                )
                log(task.source, "deliver", "error", errMsg)
                return errMsg
            }
        }
        return summary
    }

    private fun isTransientWorkerError(message: String?): Boolean {
        val m = message?.lowercase().orEmpty()
        if (m.isBlank()) return false
        return "429" in m ||
            "502" in m ||
            "503" in m ||
            "504" in m ||
            "timed out" in m ||
            "timeout" in m ||
            "quota" in m ||
            "rate limit" in m ||
            "unavailable" in m ||
            "overloaded" in m ||
            "socket" in m ||
            "unable to resolve host" in m ||
            "failed to connect" in m ||
            "connection reset" in m ||
            "deadline exceeded" in m
    }

    /**
     * Checks Base mainnet wallet status and live USDC/ETH balance.
     * Direct Signer EOA passes with 0 ETH / 0 USDC and never depends on CDP Paymaster.
     */
    suspend fun verifySecretsAndAccount(): String {
        val rpcUrl = vault.getBaseRpcUrl()
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val smartAccount = vault.getSmartAccountAddress()
            .ifBlank { ChainConstants.sanitizeEthAddress(settings.smartAccountAddress).takeIf { ChainConstants.isValidEthAddress(it) }.orEmpty() }
        val privKey = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)
        val signerEoa = vault.getSignerEoaAddress()
        val expectedOwner = ChainConstants.sanitizeEthAddress(
            vault.getSecret(VaultSecret.EXPECTED_OWNER_ADDRESS)?.ifBlank { settings.expectedOwnerAddress }
        )
        val boundEoa = dao.getIdentityForSource("basedagents")
            ?.takeIf { it.walletBindStatus == "bound" }
            ?.walletAddress
            ?.let { ChainConstants.sanitizeEthAddress(it) }
            ?.takeIf { ChainConstants.isValidEthAddress(it) }
            .orEmpty()

        val preferDirectCheck = settings.fundingMode != "paymaster_sponsored" ||
            smartAccount.isBlank() ||
            (boundEoa.isNotBlank() && !boundEoa.equals(smartAccount, ignoreCase = true))
        val targetDirectEoa = boundEoa.ifBlank { signerEoa }

        val check = when {
            preferDirectCheck && targetDirectEoa.isNotBlank() ->
                rpcClient.verifyDirectEoa(rpcUrl, targetDirectEoa, privKey)
            boundEoa.isNotBlank() && boundEoa.equals(smartAccount, ignoreCase = true) ->
                rpcClient.verifySmartAccount(rpcUrl, smartAccount, privKey, expectedOwner)
            smartAccount.isNotBlank() ->
                rpcClient.verifySmartAccount(rpcUrl, smartAccount, privKey, expectedOwner)
            else ->
                rpcClient.verifySmartAccount(rpcUrl, "", privKey, expectedOwner).copy(
                    detail = "Tap 'Use & Bind Simple EOA Wallet' or 'Authorize & Register Agent' — creates a 0-balance Base signer wallet automatically (no CDP Paymaster needed)."
                )
        }

        val isDirect = check.entryPointOnchain == "Direct EOA"
        updateSettings {
            it.copy(
                smartAccountCheckPassed = check.ok,
                smartAccountOwnerAddress = check.ownerOnchain,
                smartAccountEntryPoint = check.entryPointOnchain,
                smartAccountMatchesExisting = check.matchesExisting,
                smartAccountCheckDetail = check.detail,
                onchainBalanceUsdc = check.usdcBalance,
                lastBalanceCheckAt = System.currentTimeMillis(),
                paymasterDetail = if (isDirect) "Bypassed — Direct Signer EOA receives Base USDC directly with 0 balance & no CDP Paymaster" else it.paymasterDetail,
                onchainSendsUnlocked = check.ok && !isDirect && it.paymasterHealthy
            )
        }
        log("wallet", "verify_account", if (check.ok) "passed" else "blocked", check.detail)
        return check.detail
    }

    /**
     * Appendix A dry-run health check through CDP Paymaster (optional, only for ERC-4337 Smart Accounts).
     * Never blocks Direct Signer EOA completions or receiving Base USDC.
     */
    suspend fun runPaymasterDryRun(): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val smartAccount = vault.getSmartAccountAddress()
        val signerEoa = vault.getSignerEoaAddress()
        val boundId = dao.getIdentityForSource("basedagents")
        val boundIsDirect = boundId?.walletBindStatus == "bound" && !boundId.walletAddress.equals(smartAccount, ignoreCase = true)
        if (settings.fundingMode != "paymaster_sponsored" || settings.smartAccountEntryPoint == "Direct EOA" || boundIsDirect || smartAccount.isBlank()) {
            val activeAddr = boundId?.walletAddress?.takeIf { ChainConstants.isValidEthAddress(it) } ?: signerEoa
            val msg = "CDP Paymaster not needed — Direct Signer EOA (${ChainConstants.shortAddress(activeAddr)}) receives Base USDC with 0 balance."
            updateSettings { it.copy(paymasterHealthy = false, paymasterDetail = msg, onchainSendsUnlocked = false) }
            log("paymaster", "dry_run_health", "bypassed_direct_eoa", msg)
            return msg
        }
        val paymasterUrl = vault.getSecret(VaultSecret.CDP_PAYMASTER_URL)
        if (paymasterUrl.isNullOrBlank()) {
            val msg = "CDP_PAYMASTER_URL not set — optional unless sweeping from a Smart Account"
            updateSettings { it.copy(paymasterHealthy = false, paymasterDetail = msg, onchainSendsUnlocked = false) }
            log("paymaster", "dry_run_health", "not_set_up", msg)
            return msg
        }
        val res = rpcClient.runPaymasterDryRunHealthCheck(
            rpcUrl = vault.getBaseRpcUrl(),
            paymasterUrl = paymasterUrl,
            smartAccount = smartAccount,
            ownerPrivateKeyHex = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY),
            settings = settings
        )
        val pm = res.decodedPaymaster
        dao.upsertUserOp(
            UserOperationEntity(
                id = UUID.randomUUID().toString(),
                userOpHash = res.localUserOpHash.ifBlank { "none" },
                onchainHashMatch = res.onchainUserOpHash != null && res.onchainUserOpHash == res.localUserOpHash,
                txHash = null,
                purpose = "health_check_dry_run",
                callsJson = "executeBatch([${ChainConstants.USDC_ADDRESS}], [transfer(self, 0)])",
                callGasLimit = "${res.callGasRaw} → ${res.callGasPadded}",
                verificationGasLimit = "${res.verificationGasRaw} → ${res.verificationGasPadded}",
                preVerificationGas = "${res.preVerificationGasRaw} → ${res.preVerificationGasPadded}",
                maxFeePerGasWei = "${res.maxFeeGwei} gwei",
                maxPriorityFeePerGasWei = "0.001 gwei",
                paymasterAndDataBytes = pm?.byteLength ?: 0,
                paymasterAddress = pm?.paymasterAddress.orEmpty(),
                validUntilSec = pm?.validUntilSec ?: 0L,
                validAfterSec = pm?.validAfterSec ?: 0L,
                sponsored = res.ok,
                gasUsed = 0L,
                sponsoredGasUsd = 0.0,
                sponsoredCostUsd = 0.0,
                status = if (res.ok) "prepared_dry_run" else "refused_precheck",
                error = res.error
            )
        )
        val detail = if (res.ok) {
            val windowSec = if (pm != null && pm.validUntilSec > pm.validAfterSec) pm.validUntilSec - pm.validAfterSec else 0L
            val warn = if (pm != null && !pm.isExpectedAddress) " • WARN paymaster rotated: ${pm.paymasterAddress}" else ""
            "Healthy (194B paymasterData, window=${windowSec}s, call=${res.callGasPadded}, ver=${res.verificationGasPadded}, pre=${res.preVerificationGasPadded})$warn — stopped before send"
        } else {
            res.error ?: "Paymaster dry-run failed"
        }
        updateSettings {
            it.copy(
                paymasterHealthy = res.ok,
                paymasterDetail = detail,
                lastPaymasterCheckAt = System.currentTimeMillis(),
                onchainSendsUnlocked = res.ok && it.smartAccountCheckPassed
            )
        }
        log("paymaster", "dry_run_health", if (res.ok) "passed" else "failed", detail)
        return detail
    }

    suspend fun evaluateSweepGuardrail(): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val smartAccount = vault.getSmartAccountAddress()
        val dest = settings.sweepDestination.trim()
        if (!ChainConstants.isValidEthAddress(dest)) {
            return "Sweep blocked: sweep_destination is unset or invalid"
        }
        if (dest.equals(smartAccount, ignoreCase = true)) {
            return "Sweep blocked: destination cannot equal sender SMART_ACCOUNT_ADDRESS"
        }
        val unswept = getBaseUsdcUnsweptEarnedUsd()
        if (unswept <= 0.0) {
            return "No Base-settled USDC to sweep yet ($0.00 unswept)"
        }
        if (settings.onchainBalanceUsdc < unswept) {
            return "Sweep alert: onchain balance (${settings.onchainBalanceUsdc}) below ledger (${unswept})"
        }
        if (settings.fundingMode != "paymaster_sponsored" || settings.smartAccountEntryPoint == "Direct EOA") {
            val signerAddr = vault.getSignerEoaAddress().ifBlank { settings.smartAccountOwnerAddress }
            return "Direct Signer EOA mode is active — payouts arrive directly in ${ChainConstants.shortAddress(signerAddr)} with no CDP Paymaster sweep needed."
        }
        if (!settings.onchainSendsUnlocked) {
            return "Ready to sweep $$unswept USDC once wallet ownership + Paymaster health checks pass"
        }
        dao.upsertSweep(
            SweepEntity(
                id = UUID.randomUUID().toString(),
                amountUsd = unswept,
                destination = dest,
                txHash = null,
                userOpHash = null,
                trigger = "manual_check",
                status = "dry_run"
            )
        )
        return "Guardrails passed for $$unswept USDC → ${ChainConstants.shortAddress(dest)}"
    }

    suspend fun executeLiveSweep(): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Sweep blocked: kill switch active"
        val smartAccount = vault.getSmartAccountAddress()
        val dest = settings.sweepDestination.trim()
        if (!ChainConstants.isValidEthAddress(dest)) {
            return "Sweep blocked: sweep_destination is unset or invalid"
        }
        if (dest.equals(smartAccount, ignoreCase = true)) {
            return "Sweep blocked: destination cannot equal sender SMART_ACCOUNT_ADDRESS"
        }
        val unswept = getBaseUsdcUnsweptEarnedUsd()
        if (unswept <= 0.0) {
            return "No Base-settled USDC to sweep yet ($0.00 unswept)"
        }
        if (settings.onchainBalanceUsdc < unswept) {
            return "Sweep blocked: onchain balance (${settings.onchainBalanceUsdc}) below ledger ($unswept)"
        }
        if (settings.fundingMode != "paymaster_sponsored" || settings.smartAccountEntryPoint == "Direct EOA") {
            return "Direct Signer EOA mode is active — payouts arrive directly in your signer wallet (no CDP Paymaster sweep needed)."
        }
        if (!settings.onchainSendsUnlocked) {
            return "Sweep blocked: verify smart account ownership + Paymaster dry-run first"
        }
        val ownerKey = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)?.takeIf { it.isNotBlank() }
            ?: return "Sweep blocked: AGENT_OWNER_PRIVATE_KEY not set"
        val paymasterUrl = vault.getSecret(VaultSecret.CDP_PAYMASTER_URL)?.takeIf { it.isNotBlank() }
            ?: return "Sweep blocked: CDP_PAYMASTER_URL not set"

        val res = rpcClient.sendSponsoredUsdcSweep(
            rpcUrl = vault.getBaseRpcUrl(),
            paymasterUrl = paymasterUrl,
            smartAccount = smartAccount,
            ownerPrivateKeyHex = ownerKey,
            destination = dest,
            amountUsd = unswept,
            settings = settings
        )
        val opStatus = when {
            res.ok && !res.txHash.isNullOrBlank() -> "confirmed"
            res.ok -> "sent"
            res.sponsorshipRefused -> "sponsorship_refused"
            else -> "failed"
        }
        dao.upsertUserOp(
            UserOperationEntity(
                id = UUID.randomUUID().toString(),
                userOpHash = res.userOpHash ?: "none",
                onchainHashMatch = res.ok,
                txHash = res.txHash,
                purpose = "usdc_sweep",
                callsJson = "executeBatch([${ChainConstants.USDC_ADDRESS}], [transfer($dest, $unswept USDC)])",
                callGasLimit = "padded>=${settings.callGasFloor}",
                verificationGasLimit = "padded>=${settings.verificationGasFloor}",
                preVerificationGas = "padded>=${settings.preVerificationGasFloor}",
                maxFeePerGasWei = "capped<=${settings.maxFeeGwei} gwei",
                maxPriorityFeePerGasWei = "0.001 gwei",
                paymasterAndDataBytes = if (res.ok) ChainConstants.REFERENCE_OP_PM_BYTES else 0,
                paymasterAddress = ChainConstants.EXPECTED_PAYMASTER_ADDRESS,
                validUntilSec = 0L,
                validAfterSec = 0L,
                sponsored = res.ok,
                gasUsed = res.gasUsed,
                sponsoredGasUsd = res.sponsoredGasUsd,
                sponsoredCostUsd = res.sponsoredCostUsd,
                status = opStatus,
                error = res.error
            )
        )
        val sweepStatus = when {
            res.ok -> "settled"
            res.sponsorshipRefused -> "sponsorship_refused"
            else -> "blocked"
        }
        dao.upsertSweep(
            SweepEntity(
                id = UUID.randomUUID().toString(),
                amountUsd = unswept,
                destination = dest,
                txHash = res.txHash,
                userOpHash = res.userOpHash,
                trigger = "manual",
                status = if (res.ok && res.txHash.isNullOrBlank()) "submitted" else sweepStatus
            )
        )
        if (res.ok) {
            dao.upsertPayment(
                PaymentEntity(
                    id = UUID.randomUUID().toString(),
                    taskId = null,
                    source = "treasury",
                    direction = "out",
                    purpose = PaymentPurpose.SWEEP,
                    amountUsd = unswept,
                    token = "USDC",
                    network = ChainConstants.CAIP2,
                    txHash = res.txHash,
                    status = if (!res.txHash.isNullOrBlank()) "settled" else "pending",
                    note = "Sponsored sweep UserOp ${res.userOpHash?.take(12)}"
                )
            )
            log("sweep", "live_userop", opStatus, res.txHash ?: res.userOpHash)
            return if (!res.txHash.isNullOrBlank()) {
                "Swept $$unswept USDC → ${ChainConstants.shortAddress(dest)} (tx ${ChainConstants.shortAddress(res.txHash)})"
            } else {
                "Sweep UserOp sent (${ChainConstants.shortAddress(res.userOpHash.orEmpty())}) — awaiting receipt"
            }
        }
        log("sweep", "live_userop", opStatus, res.error)
        return "Sweep failed: ${res.error ?: opStatus}"
    }

    suspend fun checkPendingSettlements(refreshWalletBalance: Boolean = true) {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()

        // 0) Retry any validated auto-settle or API-settled deliveries that failed on HTTP earlier
        if (!settings.killSwitch) {
            val nowMs = System.currentTimeMillis()
            val redeliveries = dao.getTasksPendingRedelivery()
            for (task in redeliveries) {
                val cooldownUntil = parseCooldownUntilMs(task.validationSummary)
                if (cooldownUntil != null && nowMs < cooldownUntil) continue
                retryDeliverTask(task)
            }
        }

        // 0b) Poll open GitHub/Opire PR CI checks & merge status
        if (!settings.killSwitch) {
            runCatching {
                gitHubCoordinator.pollOpenPrStatuses(vault.getSecret(VaultSecret.GITHUB_TOKEN))
            }
        }

        // 1) Poll marketplace payment status on delivered/accepted tasks across both Base & API-settled venues
        val expectedUsdByTaskId = mutableMapOf<String, Double>()
        val apiReceiptDetailByTaskId = mutableMapOf<String, String>()
        val activePayouts = dao.getDeliveredOrUnpaidTasks()
        for (task in activePayouts) {
            val isAutoBase = task.source in autoSettleSourceIds
            val isApiSettled = task.source in ChainConstants.API_SETTLED_EXTERNAL_SOURCES
            if (!isAutoBase && !isApiSettled) continue
            if (task.txHash.isNullOrBlank() || task.state == TaskState.DELIVERED) {
                val poll: PaymentPollResult = when (task.source) {
                    "near_market" -> nearMarketAdapter.pollPaymentStatus(task.extId)
                    "toku_agency" -> tokuAgencyAdapter.pollPaymentStatus(task.extId)
                    "agenthansa" -> agentHansaAdapter.pollPaymentStatus(task.extId)
                    else -> {
                        val adapter = adapters.firstOrNull { it.id == task.source } ?: continue
                        adapter.pollPaymentStatus(task.extId)
                    }
                }
                val pollPaidUsd = poll.paidAmountUsd?.takeIf { it > 0.0 }
                if (pollPaidUsd != null) {
                    expectedUsdByTaskId[task.id] = pollPaidUsd
                }
                if (poll.detail.isNotBlank()) {
                    apiReceiptDetailByTaskId[task.id] = poll.detail
                }
                if (!poll.txHash.isNullOrBlank() || poll.status == "paid" || poll.status == "accepted") {
                    val inferredPlatformFee = if (pollPaidUsd != null) {
                        (task.feeAmountUsd - pollPaidUsd).coerceAtLeast(0.0)
                    } else {
                        task.platformFeeUsd
                    }
                    dao.upsertTask(
                        task.copy(
                            state = TaskState.ACCEPTED_UNPAID,
                            txHash = poll.txHash ?: task.txHash,
                            platformFeeUsd = inferredPlatformFee,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "payment_poll", poll.status, poll.txHash ?: poll.detail)
                }
            }
        }

        // 2) Verify Base on-chain receipts & settle verified API-settled external payouts into payments ledger
        val unpaid = dao.getUnpaidAcceptedTasks()
        if (unpaid.isNotEmpty()) {
            val candidateAddrs = listOf(
                dao.getIdentityForSource("basedagents")?.walletAddress,
                vault.getSignerEoaAddress(),
                settings.systemWalletAddress,
                vault.getSmartAccountAddress(),
                settings.smartAccountAddress,
                settings.sweepDestination
            ).map { ChainConstants.sanitizeEthAddress(it) }
                .filter { ChainConstants.isValidEthAddress(it) }
                .distinctBy { it.lowercase() }

            val baseRpc = vault.getBaseRpcUrl()
            for (task in unpaid) {
                val expectedUsd = expectedUsdByTaskId[task.id]
                    ?: (task.feeAmountUsd - task.platformFeeUsd).takeIf { it > 0.0 }
                    ?: task.feeAmountUsd

                if (task.source in ChainConstants.API_SETTLED_EXTERNAL_SOURCES && !ChainConstants.isBaseMainnet(task.feeNetwork)) {
                    val receiptId = task.txHash?.takeIf { it.isNotBlank() } ?: continue
                    val payoutToken = task.feeToken.ifBlank { "USD" }
                    val payoutNetwork = task.feeNetwork.ifBlank { "external:${task.source}" }
                    dao.upsertTask(task.copy(state = TaskState.SETTLED, updatedAt = System.currentTimeMillis()))
                    task.matchedSetupId?.let { setupId ->
                        dao.getSetupById(setupId)?.let { setup ->
                            dao.updateSetup(setup.copy(acceptedCount = setup.acceptedCount + 1))
                        }
                    }
                    if (dao.getPaymentByTaskId(task.id) == null) {
                        val apiDetail = apiReceiptDetailByTaskId[task.id].orEmpty()
                        dao.upsertPayment(
                            PaymentEntity(
                                id = UUID.randomUUID().toString(),
                                taskId = task.id,
                                source = task.source,
                                direction = "in",
                                purpose = PaymentPurpose.TASK_PAYOUT,
                                amountUsd = expectedUsd,
                                token = payoutToken,
                                network = payoutNetwork,
                                txHash = receiptId,
                                status = "settled",
                                note = if (apiDetail.isNotBlank()) "Verified ${task.source} API payout ($apiDetail)" else "Verified ${task.source} API payout"
                            )
                        )
                    }
                    log(task.source, "settle_verified", "+$${String.format(java.util.Locale.US, "%.2f", expectedUsd)} $payoutToken", receiptId)
                    continue
                }

                if (candidateAddrs.isEmpty()) {
                    log("settlement", "verify_blocked", "no_payout_address", "Set or generate a Base signer wallet in Config → Secrets to verify Base settlement receipts")
                    continue
                }
                val hash = task.txHash ?: continue
                var matchedRes = rpcClient.verifyBaseSettlementReceipt(baseRpc, hash, candidateAddrs.first(), expectedUsd, task.feeToken)
                if (!matchedRes.confirmed && candidateAddrs.size > 1) {
                    for (alt in candidateAddrs.drop(1)) {
                        val altRes = rpcClient.verifyBaseSettlementReceipt(baseRpc, hash, alt, expectedUsd, task.feeToken)
                        if (altRes.confirmed) {
                            matchedRes = altRes
                            break
                        }
                    }
                }
                if (matchedRes.confirmed) {
                    val payoutToken = task.feeToken.ifBlank { "USDC" }
                    val payoutNetwork = task.feeNetwork.ifBlank { ChainConstants.CAIP2 }
                    dao.upsertTask(task.copy(state = TaskState.SETTLED, updatedAt = System.currentTimeMillis()))
                    task.matchedSetupId?.let { setupId ->
                        dao.getSetupById(setupId)?.let { setup ->
                            dao.updateSetup(setup.copy(acceptedCount = setup.acceptedCount + 1))
                        }
                    }
                    if (dao.getPaymentByTaskId(task.id) == null) {
                        dao.upsertPayment(
                            PaymentEntity(
                                id = UUID.randomUUID().toString(),
                                taskId = task.id,
                                source = task.source,
                                direction = "in",
                                purpose = PaymentPurpose.TASK_PAYOUT,
                                amountUsd = matchedRes.matchedAmountUsd,
                                token = payoutToken,
                                network = payoutNetwork,
                                txHash = hash,
                                status = "settled",
                                note = matchedRes.reason
                            )
                        )
                    }
                    log(task.source, "settle_verified", "+$${matchedRes.matchedAmountUsd} $payoutToken", hash)
                } else {
                    log(task.source, "settle_pending", "unconfirmed", matchedRes.reason)
                }
            }
        }

        // 3) Keep onchain Base USDC balance synced on Overview
        if (refreshWalletBalance) {
            runCatching { verifySecretsAndAccount() }
        }
    }

    suspend fun openVerifiedGitHubPr(task: TaskEntity, asDraft: Boolean = false): String {
        return gitHubCoordinator.submitStoredPr(
            task = task,
            githubToken = vault.getSecret(VaultSecret.GITHUB_TOKEN),
            asDraft = asDraft
        )
    }

    suspend fun scanLiquidationsNow(): LiquidationScanSnapshot {
        runCatching { dao.deleteUnsettledKeeperDrafts() }
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val signingMap = vault.getSigningKeyMap()
        val ownerAddr = vault.getOwnerEoaAddress()
        val sysAddr = vault.getSystemEoaAddress().ifBlank { settings.systemWalletAddress }
        val smartAddr = vault.getSmartAccountAddress().ifBlank { settings.smartAccountAddress }
        val executorAddr = vault.getLiquidatorExecutorAddress()
        val extraWallets = buildList {
            if (ownerAddr.isNotBlank()) add("Signer EOA" to ownerAddr)
            if (sysAddr.isNotBlank()) add("System Wallet" to sysAddr)
            if (smartAddr.isNotBlank()) add("Smart Account" to smartAddr)
        }
        val activeAddr = ownerAddr.ifBlank { sysAddr }.ifBlank { smartAddr }
        val autoExec = vault.isAutoLiquidatorEnabled()
        val snap = liquidatorEngine.scanBaseLiquidations(
            rpcUrl = rpcUrl,
            walletAddress = activeAddr,
            extraWallets = extraWallets,
            signingAddresses = signingMap.keys,
            executorAddress = executorAddr,
            autoExecuteEnabled = autoExec,
            verifyTopOnChain = 8
        )
        if (snap.error == null) {
            // Sync system wallet ETH balance if checked in this sweep
            val matchedSys = snap.wallets.firstOrNull { it.address.equals(sysAddr, ignoreCase = true) }
            if (matchedSys != null) {
                updateSettings { it.copy(systemWalletEthBalance = matchedSys.ethBalance) }
            }
            log(
                "protocol_base_keepers",
                "liquidator_scan",
                "${snap.liveStrikeCount} strikes / ${snap.armedWatchCount} armed",
                "Block #${snap.blockNumber} • ${snap.badDebtFilteredCount} bad-debt cut • ${String.format(java.util.Locale.US, "%.5f", snap.totalEthAcrossWallets)} ETH total • ${snap.scanLatencyMs}ms"
            )
            // Optional autonomous live EIP-1559 execution: ONLY if net profit >= $0.50 (zero-loss floor) AND borrow debt >= $5.00
            if (autoExec && !settings.killSwitch && !settings.shadowMode && snap.liveStrikeCount > 0) {
                val topStrike = snap.targets.firstOrNull {
                    it.tier == LiquidationTier.LIVE_STRIKE &&
                    it.netProfitUsd >= CrossDexArbitrageRouter.HARD_MIN_NET_PROFIT_USD &&
                    it.borrowUsd >= CrossDexArbitrageRouter.MIN_LIQUIDATABLE_DEBT_USD
                }
                if (topStrike != null) {
                    val execRes = executeLiquidationTarget(topStrike, snap)
                    log("protocol_base_keepers", "liquidator_auto_exec", execRes.status, execRes.detail)
                }
            }
        } else {
            log("protocol_base_keepers", "liquidator_scan_error", "rpc_fail", snap.error)
        }
        return snap
    }

    suspend fun saveAndProbeExecutor(rawAddress: String): ExecutorProbeResult {
        val clean = ChainConstants.sanitizeEthAddress(rawAddress)
        if (clean.isNotEmpty() && !ChainConstants.isValidEthAddress(clean)) {
            return ExecutorProbeResult(false, clean, detail = "Enter a valid 42-char 0x Base L2 contract address")
        }
        vault.putSecret(VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS, clean)
        if (clean.isEmpty()) {
            log("protocol_base_keepers", "executor_cleared", "direct_mode", "Cleared executor address")
            return ExecutorProbeResult(true, "", detail = "Cleared executor contract — using direct Morpho Blue mode")
        }
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val probe = liquidatorEngine.probeExecutor(rpcUrl, clean)
        log("protocol_base_keepers", "executor_probe", if (probe.isDeployed) "deployed" else "eoa", probe.detail)
        return probe
    }

    fun isAutoLiquidatorEnabled(): Boolean = vault.isAutoLiquidatorEnabled()

    fun setAutoLiquidatorEnabled(enabled: Boolean) {
        vault.setAutoLiquidatorEnabled(enabled)
    }

    suspend fun simulateLiquidationTarget(target: LiquidationTarget, snapshot: LiquidationScanSnapshot? = null): LiquidationTarget {
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val executorAddr = snapshot?.executorAddress?.ifBlank { vault.getLiquidatorExecutorAddress() }
            ?: vault.getLiquidatorExecutorAddress()
        val useBatch = snapshot?.executorSupportsExecuteBatch == true && executorAddr.isNotBlank()
        val caller = snapshot?.activeSignerAddress?.ifBlank { vault.getSignerEoaAddress() }
            ?: vault.getSignerEoaAddress()
        val updated = liquidatorEngine.simulateLiquidationCall(
            rpcUrl = rpcUrl,
            target = target,
            fromAddress = if (useBatch) snapshot.executorOwner.ifBlank { caller } else caller,
            executorAddress = executorAddr,
            useExecutorBatch = useBatch
        )
        log(
            "protocol_base_keepers",
            "liquidator_sim",
            "${target.pairLabel}:${updated.simulationStatus}",
            updated.simulationDetail
        )
        return updated
    }

    suspend fun executeLiquidationTarget(
        target: LiquidationTarget,
        snapshot: LiquidationScanSnapshot? = null
    ): LiquidationExecResult {
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val signingMap = vault.getSigningKeyMap()
        if (signingMap.isEmpty()) {
            return LiquidationExecResult(
                false,
                status = "blocked",
                detail = "No signing private key found in Android Keystore vault (Signer EOA or System Wallet)"
            )
        }
        // Pick the key corresponding to the highest-ETH active signer if known
        val preferredAddr = snapshot?.activeSignerAddress?.lowercase(java.util.Locale.US).orEmpty()
        val keyPair = signingMap[preferredAddr] ?: signingMap.values.first()
        val executorAddr = snapshot?.executorAddress?.ifBlank { vault.getLiquidatorExecutorAddress() }
            ?: vault.getLiquidatorExecutorAddress()
        val useBatch = snapshot?.executorSupportsExecuteBatch == true && executorAddr.isNotBlank()
        val ethUsd = snapshot?.ethPriceUsd?.takeIf { it > 100.0 } ?: 2500.0

        val res = liquidatorEngine.executeLiquidationTx(
            rpcUrl = rpcUrl,
            target = target,
            privateKeyHex = keyPair.second,
            executorAddress = executorAddr,
            useExecutorBatch = useBatch,
            ethPriceUsd = ethUsd
        )
        log(
            "protocol_base_keepers",
            "liquidator_exec",
            "${target.pairLabel}:${res.status}",
            res.detail
        )
        if (res.ok && res.txHash != null && res.status == "confirmed") {
            val baseNet = res.effectiveNetProfitUsd ?: target.netProfitUsd
            dao.upsertPayment(
                PaymentEntity(
                    id = UUID.randomUUID().toString(),
                    taskId = "liq:${target.id}",
                    source = "protocol_base_keepers",
                    direction = "in",
                    purpose = PaymentPurpose.TASK_PAYOUT,
                    amountUsd = (baseNet - res.gasCostUsd).coerceAtLeast(0.0),
                    token = "USDC",
                    network = ChainConstants.CAIP2,
                    txHash = res.txHash,
                    status = "settled",
                    note = "Morpho Blue Base liquidation ${target.pairLabel} (${res.gasUsed} gas)" +
                        if (!res.swapTxHash.isNullOrBlank()) " • swap ${res.swapTxHash}" else ""
                )
            )
        }
        return res
    }

    suspend fun executeVaultHarvest(
        opportunity: VaultHarvestOpportunity,
        snapshot: LiquidationScanSnapshot? = null
    ): VaultHarvestExecResult {
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        val signingMap = vault.getSigningKeyMap()
        if (signingMap.isEmpty()) {
            return VaultHarvestExecResult(false, detail = "No signing private key found in Android Keystore vault")
        }
        val preferredAddr = snapshot?.activeSignerAddress?.lowercase(java.util.Locale.US).orEmpty()
        val keyPair = signingMap[preferredAddr] ?: signingMap.values.first()
        val ethUsd = snapshot?.ethPriceUsd?.takeIf { it > 100.0 } ?: 2800.0

        val res = liquidatorEngine.executeVaultHarvestTx(
            rpcUrl = rpcUrl,
            opportunity = opportunity,
            privateKeyHex = keyPair.second,
            ethPriceUsd = ethUsd
        )
        log("protocol_base_keepers", "vault_harvest_exec", if (res.ok) "confirmed" else "failed", res.detail)
        if (res.ok && res.txHash != null) {
            dao.upsertPayment(
                PaymentEntity(
                    id = UUID.randomUUID().toString(),
                    taskId = "harvest:${opportunity.id}",
                    source = "protocol_base_keepers",
                    direction = "in",
                    purpose = PaymentPurpose.TASK_PAYOUT,
                    amountUsd = res.netBountyEarnedUsd,
                    token = "ETH",
                    network = ChainConstants.CAIP2,
                    txHash = res.txHash,
                    status = "settled",
                    note = "${opportunity.protocol.label} vault harvest bounty for ${opportunity.vaultName} (${res.gasUsed} gas)"
                )
            )
        }
        return res
    }

    suspend fun checkAaveV3Borrower(address: String): AaveBorrowerCheck {
        val rpcUrl = vault.getBaseRpcUrl().ifBlank { ChainConstants.DEFAULT_BASE_RPC_URL }
        return liquidatorEngine.checkAaveV3Borrower(rpcUrl, address)
    }
}
