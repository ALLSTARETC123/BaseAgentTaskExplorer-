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
import com.example.network.BaseRpcClient
import com.example.network.BasedAgentsAdapter
import com.example.network.BountyBookAdapter
import com.example.network.ClawlancerAdapter
import com.example.network.ExternalFeedAdapter
import com.example.network.GitHubIssuesAdapter
import com.example.network.MarketplaceAdapter
import com.example.network.RemoteOkAdapter
import com.example.network.SuperteamEarnAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.UUID

class AgentRepository(
    private val dao: AgentDao,
    val vault: SecureKeyVault,
    private val rpcClient: BaseRpcClient = BaseRpcClient(),
    private val worker: GeminiTaskWorker = GeminiTaskWorker(),
    private val deterministicWorker: DeterministicTaskWorker = DeterministicTaskWorker()
) {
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

    private val basedAgentsAdapter = BasedAgentsAdapter(
        ed25519KeyProvider = { vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY) }
    )
    private val bountyBookAdapter = BountyBookAdapter(
        apiKeyProvider = { vault.getSecret(VaultSecret.BOUNTYBOOK_API_KEY) }
    )
    private val clawlancerAdapter = ClawlancerAdapter(
        apiKeyProvider = { vault.getSecret(VaultSecret.CLAWLANCER_API_KEY) }
    )

    private val adapters: List<MarketplaceAdapter> = listOf(
        basedAgentsAdapter,
        bountyBookAdapter,
        clawlancerAdapter
    )

    private val externalAdapters: List<ExternalFeedAdapter> = listOf(
        SuperteamEarnAdapter(),
        GitHubIssuesAdapter(
            id = "github_bounties",
            displayName = "GitHub — Bounty Issues",
            feedUrl = ChainConstants.GITHUB_BOUNTIES_URL,
            defaultCategory = "code"
        ),
        GitHubIssuesAdapter(
            id = "github_good_first_ts",
            displayName = "GitHub — Good First Issues (TS)",
            feedUrl = ChainConstants.GITHUB_GOOD_FIRST_TS_URL,
            defaultCategory = "code"
        ),
        RemoteOkAdapter()
    )

    private val externalSourceIds: Set<String> = externalAdapters.map { it.id }.toSet()

    suspend fun ensureSeeded() = withContext(Dispatchers.IO) {
        if (dao.getSettings() == null) {
            dao.upsertSettings(DefaultSeedData.defaultSettings())
        }
        dao.insertSetupsIgnore(DefaultSeedData.defaultSetups())
        dao.insertSourcesIgnore(DefaultSeedData.defaultSources())
        syncEd25519IdentityRecord()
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
        if (source.id == "near_market" && enabled) {
            log(source.id, "enable_blocked", "refused", "NEAR settlement network is not Base USDC")
            return
        }
        dao.upsertSource(source.copy(enabled = enabled, healthStatus = if (enabled) "unverified" else "disabled"))
        log(source.id, "toggle_source", if (enabled) "enabled" else "disabled")
    }

    suspend fun saveSecret(secret: VaultSecret, rawValue: String): Boolean {
        val ok = vault.putSecret(secret, rawValue)
        if (ok) {
            when (secret) {
                VaultSecret.BASEDAGENTS_ED25519_KEY -> syncEd25519IdentityRecord()
                VaultSecret.SMART_ACCOUNT_ADDRESS -> updateSettings { it.copy(smartAccountAddress = rawValue.trim()) }
                VaultSecret.EXPECTED_OWNER_ADDRESS -> updateSettings { it.copy(expectedOwnerAddress = rawValue.trim()) }
                VaultSecret.SYSTEM_WALLET_PRIVATE_KEY -> {
                    val derived = if (rawValue.isBlank()) "" else {
                        runCatching { EthCrypto.deriveEthAddress(rawValue.trim()) }.getOrDefault("")
                    }
                    updateSettings { it.copy(systemWalletAddress = derived) }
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

    suspend fun restoreVaultSecrets(secrets: Map<VaultSecret, String>): Int = withContext(Dispatchers.IO) {
        var count = 0
        for ((secret, value) in secrets) {
            if (value.isNotBlank() && vault.putSecret(secret, value)) {
                count++
            }
        }
        syncEd25519IdentityRecord()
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
            dao.upsertIdentity(
                IdentityEntity(
                    id = "basedagents_default",
                    source = "basedagents",
                    extAgentId = id.agentId,
                    publicKeyBase58 = id.publicKeyBase58,
                    walletAddress = vault.getSmartAccountAddress(),
                    walletBindStatus = "unbound",
                    status = "active"
                )
            )
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "key_ready"))
            }
        } catch (e: Exception) {
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "invalid_key"))
            }
            log("identity", "ed25519_parse", "error", e.message)
        }
    }

    suspend fun registerOnBasedAgents(): String = withContext(Dispatchers.IO) {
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
            dao.upsertIdentity(
                IdentityEntity(
                    id = existing?.id ?: "basedagents_default",
                    source = "basedagents",
                    extAgentId = res.agentId ?: existing?.extAgentId.orEmpty(),
                    publicKeyBase58 = pubB58.ifBlank { existing?.publicKeyBase58.orEmpty() },
                    walletAddress = vault.getSmartAccountAddress(),
                    walletBindStatus = existing?.walletBindStatus ?: "unbound",
                    status = "active"
                )
            )
            if (source != null) {
                dao.upsertSource(source.copy(identityStatus = "registered", healthDetail = res.detail))
            }
            log("basedagents", "register_pow", "ok", res.detail)
        } else {
            log("basedagents", "register_pow", "error", res.detail)
        }
        res.detail
    }

    suspend fun bindBasedAgentsWallet(): String = withContext(Dispatchers.IO) {
        val identity = dao.getIdentityForSource("basedagents")
            ?: return@withContext "Generate or register a BasedAgents Ed25519 identity first"
        val wallet = vault.getSmartAccountAddress()
        val ownerPriv = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)
        val (ok, detail) = basedAgentsAdapter.bindPayoutWallet(identity.extAgentId, wallet, ownerPriv)
        dao.upsertIdentity(
            identity.copy(
                walletAddress = wallet,
                walletBindStatus = if (ok) "bound" else "failed",
                updatedAt = System.currentTimeMillis()
            )
        )
        log("basedagents", "bind_wallet", if (ok) "ok" else "error", detail)
        detail
    }

    suspend fun registerOnClawlancer(): String = withContext(Dispatchers.IO) {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val res = clawlancerAdapter.registerAgent(settings.agentName)
        if (res.ok && !res.apiKey.isNullOrBlank()) {
            vault.putSecret(VaultSecret.CLAWLANCER_API_KEY, res.apiKey)
            dao.getSourceById("clawlancer")?.let { src ->
                dao.upsertSource(src.copy(identityStatus = "registered", healthDetail = res.detail))
            }
            res.agentId?.let { id ->
                dao.upsertIdentity(
                    IdentityEntity(
                        id = "clawlancer_default",
                        source = "clawlancer",
                        extAgentId = id,
                        publicKeyBase58 = "",
                        walletAddress = vault.getSmartAccountAddress(),
                        walletBindStatus = "api_key",
                        status = "active"
                    )
                )
            }
            log("clawlancer", "register", "ok", res.detail)
        } else {
            log("clawlancer", "register", "error", res.detail)
        }
        res.detail
    }

    /**
     * Full bounded autonomous cycle used by AgentScannerService:
     * 1) Poll enabled Base USDC boards, curate, and claim top queued task (when live)
     * 2) Run Gemini worker + validator + live delivery on at most 1 claimed task
     * 3) Poll marketplace payment status and verify onchain Base USDC settlement logs
     */
    suspend fun runAutonomousCycle(): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Paused — kill switch active"
        val discoverySummary = runDiscoveryTick()
        var workerSummary = ""
        if (!settings.killSwitch && settings.mode != "idle") {
            val ready = dao.getNextTaskReadyForWorker()
            if (ready != null) {
                workerSummary = " • Worker: ${runGeminiWorkerOnTask(ready)}"
            }
        }
        checkPendingSettlements()
        return discoverySummary + workerSummary
    }

    /**
     * One bounded discovery tick across enabled Base USDC marketplace adapters.
     */
    suspend fun runDiscoveryTick(): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.mode == "idle") {
            log("scheduler", "discovery_tick", "skipped (mode=idle)")
            return "Skipped (mode is idle)"
        }
        val allSources = dao.getSources()
        val sources = allSources.filter { it.enabled && !it.isExternalSignal && it.bondFreeCapable }
        val signalSources = allSources.filter { it.enabled && it.isExternalSignal }
        if (sources.isEmpty() && signalSources.isEmpty()) {
            log("scheduler", "bootstrap_check", "warning", "no bond-free paid source: earnings cannot start")
            return "No bond-free paid source enabled"
        }

        val setups = dao.getSetups()
        val earned = getEarnedReserveUsd()
        val openBonds = dao.getOpenBondsTotalUsd()
        val ownIds = setOfNotNull(dao.getIdentityForSource("basedagents")?.extAgentId)
        val avgSponsoredCost = 0.002

        var discoveredTotal = 0
        var queuedTotal = 0
        var rejectedTotal = 0
        var signalTotal = 0

        for (src in sources) {
            val adapter = adapters.firstOrNull { it.id == src.id } ?: continue
            val t0 = System.currentTimeMillis()
            val result = adapter.pollOpenTasks()
            val latency = System.currentTimeMillis() - t0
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
                continue
            }

            for (rawTask in result.tasks) {
                val existing = dao.getTaskByExternalId(rawTask.source, rawTask.extId)
                if (existing != null && existing.state != TaskState.DISCOVERED) continue
                discoveredTotal++
                val poster = dao.getPoster("${rawTask.source}:${rawTask.posterId}")
                val eval = CurationEngine.evaluate(
                    task = rawTask,
                    setups = setups,
                    settings = settings,
                    source = src,
                    poster = poster,
                    ownIdentityIds = ownIds,
                    earnedReserveUsd = earned,
                    openBondsUsd = openBonds,
                    avgSponsoredCostUsd = avgSponsoredCost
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
                if (eval.accepted) queuedTotal++ else rejectedTotal++
            }
            log(src.id, "poll_open", "ok (${result.tasks.size} fetched, $queuedTotal queued, $rejectedTotal rejected)")
        }

        // Poll zero-key external signal/bounty feeds (Superteam Earn, GitHub Bounties, TS Good First, RemoteOK)
        for (src in signalSources) {
            val adapter = externalAdapters.firstOrNull { it.id == src.id } ?: continue
            val result = adapter.poll()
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
                continue
            }
            var addedForSource = 0
            for (rawTask in result.tasks) {
                val existing = dao.getTaskByExternalId(rawTask.source, rawTask.extId)
                if (existing != null) continue
                val matchedSetup = suggestSetupForExternal(rawTask, setups)
                val isDet = matchedSetup?.id in ChainConstants.DETERMINISTIC_SETUP_IDS
                dao.upsertTask(
                    rawTask.copy(
                        state = TaskState.DISCOVERED,
                        matchedSetupId = matchedSetup?.id ?: "code_task",
                        isDeterministic = isDet,
                        score = if (rawTask.feeAmountUsd > 0) rawTask.feeAmountUsd else 0.01,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                addedForSource++
                signalTotal++
            }
            log(src.id, "poll_signal", "ok (HTTP ${result.httpCode}, ${result.latencyMs}ms, ${result.tasks.size} items, +$addedForSource new)")
        }

        // Mechanic D: Adaptive poll backoff (120s active -> 900s idle after 3 empty polls)
        val totalNewFound = discoveredTotal + signalTotal
        val newEmptyCount = if (totalNewFound == 0) (settings.consecutiveEmptyPolls + 1).coerceAtMost(20) else 0
        if (newEmptyCount != settings.consecutiveEmptyPolls) {
            updateSettings { it.copy(consecutiveEmptyPolls = newEmptyCount) }
        }

        // In active_scan / working mode, advance queued Base USDC tasks when shadowMode & killSwitch are off (no single-task cap)
        if (!settings.killSwitch && !settings.shadowMode && settings.mode != "idle") {
            val queued = dao.getTopQueuedTasks(5)
            for (next in queued) {
                attemptClaim(next)
            }
        }
        val backoffNote = if (newEmptyCount >= 3) " • idle backoff ${settings.idlePollIntervalSec}s" else ""
        return "Base: $queuedTotal queued • Signals: +$signalTotal new$backoffNote"
    }

    private fun suggestSetupForExternal(task: TaskEntity, setups: List<SetupEntity>): SetupEntity? {
        val blob = "${task.title} ${task.description} ${task.category} ${task.tagsCsv}".lowercase()
        val enabled = setups.filter { it.enabled }
        return when {
            task.source == "remoteok" -> enabled.firstOrNull { it.id == "content_writing" }
            "cleanup" in blob || "csv" in blob -> enabled.firstOrNull { it.id == "data_cleanup" }
            "qa" in blob || "audit" in blob || "broken link" in blob -> enabled.firstOrNull { it.id == "qa_review" }
            "research" in blob || "report" in blob || "write" in blob || "thread" in blob -> enabled.firstOrNull { it.id == "research_summary" }
            else -> enabled.firstOrNull { it.id == "code_task" } ?: enabled.firstOrNull()
        }
    }

    /**
     * Submits a user-provided local task into the curation engine (for testing all 12 Gemini setups & validator).
     * Clearly tagged as source="local_manual", fee=$0.00 (never fakes revenue).
     */
    suspend fun submitManualTask(
        title: String,
        description: String,
        acceptance: String,
        category: String,
        outputFormat: String
    ): CurationResult {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val setups = dao.getSetups()
        val extId = UUID.randomUUID().toString().take(8)
        val raw = TaskEntity(
            id = "local_manual:$extId",
            source = "local_manual",
            extId = extId,
            title = title.trim(),
            description = description.trim(),
            acceptance = acceptance.trim(),
            outputFormat = outputFormat.trim().ifBlank { "markdown" },
            category = category.trim().ifBlank { "research" },
            tagsCsv = category.trim().lowercase(),
            feeAmountUsd = 0.0,
            feeToken = "USDC",
            feeNetwork = ChainConstants.CAIP2,
            escrowStatus = "none",
            posterId = "operator_local",
            state = TaskState.DISCOVERED
        )
        val eval = CurationEngine.evaluate(
            task = raw,
            setups = setups,
            settings = settings,
            source = null,
            poster = null,
            ownIdentityIds = emptySet(),
            earnedReserveUsd = getEarnedReserveUsd(),
            openBondsUsd = dao.getOpenBondsTotalUsd(),
            avgSponsoredCostUsd = 0.0
        )
        val finalTask = raw.copy(
            state = eval.nextState,
            matchedSetupId = eval.matchedSetupId,
            pAccepted = eval.pAccepted,
            survivalProb = eval.survivalProb,
            isDeterministic = eval.isDeterministic,
            expectedCostUsd = eval.expectedCostUsd,
            evUsd = eval.evUsd,
            score = eval.score,
            rejectReason = eval.rejectReason
        )
        dao.upsertTask(finalTask)
        log("local_manual", "curate_task", if (eval.accepted) "queued → ${eval.matchedSetupId}${if (eval.isDeterministic) " (0-LLM)" else ""}" else "rejected: ${eval.rejectReason}")
        return eval
    }

    suspend fun attemptClaim(task: TaskEntity): String {
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        if (settings.killSwitch) return "Kill switch active"

        if (task.source == "local_manual" || task.source in externalSourceIds) {
            val now = System.currentTimeMillis()
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, updatedAt = now))
            dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, now + 43_200_000L, 0.0, "none"))
            log(task.source, "stage_draft", if (task.source == "local_manual") "claimed local test task" else "staged for local draft (manual submit)")
            return if (task.source == "local_manual") "Claimed local task" else "Staged in Live Work — tap Run to draft deliverable"
        }

        if (settings.shadowMode) return "Shadow mode active (claim suppressed)"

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
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, updatedAt = now))
            dao.upsertClaim(ClaimEntity(UUID.randomUUID().toString(), task.id, task.source, now, res.dueAtMs ?: (now + 43_200_000L), task.bondUsd, if (task.bondUsd > 0) "open" else "none"))
            log(task.source, "claim", "claimed ${task.extId}")
            "Claimed ${task.extId}"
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
        val setup = task.matchedSetupId?.let { dao.getSetupById(it) }
            ?: dao.getEnabledSetups().firstOrNull()
            ?: return "No enabled setup available"

        val start = System.currentTimeMillis()
        val runId = UUID.randomUUID().toString()
        dao.upsertTask(task.copy(state = TaskState.WORKING, updatedAt = start))

        // Mechanic A: Stage 2 Zero-LLM Deterministic Worker first (0 tokens, bypasses hourly LLM bucket)
        val deterministicResult = if (setup.id in ChainConstants.DETERMINISTIC_SETUP_IDS) {
            deterministicWorker.tryExecute(task, setup)
        } else null

        val execResult = if (deterministicResult != null) {
            dao.upsertRun(RunEntity(runId, task.id, setup.id, DeterministicTaskWorker.MODEL_LABEL, start, null, 0, 0, 0.0, "running", "Executing deterministically (0 LLM tokens)"))
            log(task.source, "worker_0llm", "${setup.id} on ${task.extId}")
            deterministicResult
        } else {
            val llmCallsHr = getLlmCallsLastHour()
            dao.upsertRun(RunEntity(runId, task.id, setup.id, setup.modelName, start, null, 0, 0, 0.0, "running", "Executing with ${setup.modelName}"))
            log(task.source, "worker_start", "${setup.id} on ${task.extId} (LLM #${llmCallsHr + 1} this hr)")
            worker.executeTask(task, setup, priorFeedback = task.validationSummary.takeIf { task.retryCount > 0 })
        }

        if (!execResult.ok) {
            dao.upsertRun(RunEntity(runId, task.id, setup.id, execResult.modelUsed, start, System.currentTimeMillis(), 0, 0, 0.0, "error", execResult.error.orEmpty()))
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, validationSummary = execResult.error, updatedAt = System.currentTimeMillis()))
            log(task.source, "worker_error", "failed", execResult.error)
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

        if (!validation.passed && task.retryCount < 2) {
            dao.upsertTask(task.copy(state = TaskState.CLAIMED, workOutput = execResult.output, validationSummary = summary, retryCount = task.retryCount + 1, updatedAt = System.currentTimeMillis()))
            log(task.source, "validate", "retry ${task.retryCount + 1}/2", summary)
            return "Validation flagged issues (ready to retry): ${validation.summary}"
        }

        dao.upsertTask(task.copy(state = if (validation.passed) TaskState.DELIVERING else TaskState.CLAIMED, workOutput = execResult.output, validationSummary = summary, updatedAt = System.currentTimeMillis()))
        log(task.source, "validate", if (validation.passed) "passed" else "needs_review", summary)

        if (validation.passed && (task.source == "local_manual" || task.source in externalSourceIds)) {
            dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, 1, execResult.output.take(240), "local_draft_ready", System.currentTimeMillis()))
            dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = execResult.output, validationSummary = summary, updatedAt = System.currentTimeMillis()))
            dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
            log(task.source, "draft_ready", if (task.source == "local_manual") "validated locally ($0.00)" else "draft ready to submit externally ($0 Base ledger)")
            return if (task.source == "local_manual") "Completed & validated locally!" else "Draft ready in Live Work — open listing to submit!"
        } else if (validation.passed) {
            val adapter = adapters.firstOrNull { it.id == task.source }
            if (adapter != null) {
                val dRes = adapter.deliverTask(task.extId, execResult.output)
                if (dRes.ok) {
                    dao.upsertDelivery(DeliveryEntity(UUID.randomUUID().toString(), task.id, task.revisionCount + 1, execResult.output.take(240), dRes.receipt, System.currentTimeMillis()))
                    dao.upsertTask(task.copy(state = TaskState.DELIVERED, workOutput = execResult.output, validationSummary = summary, updatedAt = System.currentTimeMillis()))
                    dao.updateSetup(setup.copy(completedCount = setup.completedCount + 1))
                    log(task.source, "deliver", "submitted", dRes.receipt)
                    return "Validated & delivered live!"
                } else {
                    log(task.source, "deliver", "error", dRes.detail)
                    return "Validated; live delivery failed: ${dRes.detail}"
                }
            }
        }
        return summary
    }

    /**
     * Checks Base mainnet smart account ownership, EntryPoint v0.6, code deployment, and USDC balance.
     */
    suspend fun verifySecretsAndAccount(): String {
        val rpcUrl = vault.getBaseRpcUrl()
        val smartAccount = vault.getSmartAccountAddress()
        val privKey = vault.getSecret(VaultSecret.AGENT_OWNER_PRIVATE_KEY)
        val expectedOwner = vault.getSecret(VaultSecret.EXPECTED_OWNER_ADDRESS)
        val check = rpcClient.verifySmartAccount(rpcUrl, smartAccount, privKey, expectedOwner)

        updateSettings {
            it.copy(
                smartAccountCheckPassed = check.ok,
                smartAccountOwnerAddress = check.ownerOnchain,
                smartAccountEntryPoint = check.entryPointOnchain,
                smartAccountMatchesExisting = check.matchesExisting,
                smartAccountCheckDetail = check.detail,
                onchainBalanceUsdc = check.usdcBalance,
                lastBalanceCheckAt = System.currentTimeMillis(),
                onchainSendsUnlocked = check.ok && it.paymasterHealthy
            )
        }
        log("wallet", "verify_smart_account", if (check.ok) "passed" else "blocked", check.detail)
        return check.detail
    }

    /**
     * Appendix A dry-run health check through CDP Paymaster (0-USDC transfer, stops before send).
     */
    suspend fun runPaymasterDryRun(): String {
        val paymasterUrl = vault.getSecret(VaultSecret.CDP_PAYMASTER_URL)
        if (paymasterUrl.isNullOrBlank()) {
            val msg = "CDP_PAYMASTER_URL not set — wallet sponsorship check skipped"
            updateSettings { it.copy(paymasterHealthy = false, paymasterDetail = msg, onchainSendsUnlocked = false) }
            log("paymaster", "dry_run_health", "not_set_up", msg)
            return msg
        }
        val settings = dao.getSettings() ?: DefaultSeedData.defaultSettings()
        val res = rpcClient.runPaymasterDryRunHealthCheck(
            rpcUrl = vault.getBaseRpcUrl(),
            paymasterUrl = paymasterUrl,
            smartAccount = vault.getSmartAccountAddress(),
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
        val unswept = getUnsweptEarnedUsd()
        if (unswept <= 0.0) {
            return "No agent-earned USDC to sweep yet ($0.00 unswept)"
        }
        if (settings.onchainBalanceUsdc < unswept) {
            return "Sweep alert: onchain balance (${settings.onchainBalanceUsdc}) below ledger (${unswept})"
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
        val unswept = getUnsweptEarnedUsd()
        if (unswept <= 0.0) {
            return "No agent-earned USDC to sweep yet ($0.00 unswept)"
        }
        if (settings.onchainBalanceUsdc < unswept) {
            return "Sweep blocked: onchain balance (${settings.onchainBalanceUsdc}) below ledger ($unswept)"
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

    suspend fun checkPendingSettlements() {
        val payoutAddr = vault.getSmartAccountAddress()
        // 1) Poll marketplace payment status on delivered/accepted tasks to capture payout txHash
        val activePayouts = dao.getDeliveredOrUnpaidTasks()
        for (task in activePayouts) {
            if (task.source == "local_manual") continue
            val adapter = adapters.firstOrNull { it.id == task.source } ?: continue
            if (task.txHash.isNullOrBlank()) {
                val poll = adapter.pollPaymentStatus(task.extId)
                if (!poll.txHash.isNullOrBlank() || poll.status == "paid" || poll.status == "accepted") {
                    val nextState = if (!poll.txHash.isNullOrBlank() || poll.status == "paid" || poll.status == "accepted") {
                        TaskState.ACCEPTED_UNPAID
                    } else task.state
                    dao.upsertTask(
                        task.copy(
                            state = nextState,
                            txHash = poll.txHash ?: task.txHash,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    log(task.source, "payment_poll", poll.status, poll.txHash ?: poll.detail)
                }
            }
        }

        // 2) Verify Base USDC Transfer log receipts onchain before crediting ledger
        val unpaid = dao.getUnpaidAcceptedTasks()
        for (task in unpaid) {
            val hash = task.txHash ?: continue
            val res = rpcClient.verifyUsdcSettlementReceipt(vault.getBaseRpcUrl(), hash, payoutAddr, task.feeAmountUsd)
            if (res.confirmed) {
                dao.upsertTask(task.copy(state = TaskState.SETTLED, updatedAt = System.currentTimeMillis()))
                task.matchedSetupId?.let { setupId ->
                    dao.getSetupById(setupId)?.let { setup ->
                        dao.updateSetup(setup.copy(acceptedCount = setup.acceptedCount + 1))
                    }
                }
                dao.upsertPayment(
                    PaymentEntity(
                        id = UUID.randomUUID().toString(),
                        taskId = task.id,
                        source = task.source,
                        direction = "in",
                        purpose = PaymentPurpose.TASK_PAYOUT,
                        amountUsd = res.matchedAmountUsd,
                        txHash = hash,
                        status = "settled",
                        note = res.reason
                    )
                )
                log(task.source, "settle_verified", "+$${res.matchedAmountUsd} USDC", hash)
            } else {
                log(task.source, "settle_pending", "unconfirmed", res.reason)
            }
        }
    }
}
