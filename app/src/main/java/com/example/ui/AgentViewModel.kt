package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.SecureKeyVault
import com.example.core.VaultSecret
import com.example.data.ActivityLogEntity
import com.example.data.AgentDatabase
import com.example.data.ClaimEntity
import com.example.data.CloudSyncRepository
import com.example.data.DefaultSeedData
import com.example.data.IdentityEntity
import com.example.data.PaymentEntity
import com.example.data.RunEntity
import com.example.data.SettingsEntity
import com.example.data.SetupEntity
import com.example.data.SourceConfigEntity
import com.example.data.SweepEntity
import com.example.data.TaskEntity
import com.example.data.UserOperationEntity
import com.example.domain.AaveBorrowerCheck
import com.example.domain.AgentCardBuilder
import com.example.domain.AgentCardValidation
import com.example.domain.AgentRepository
import com.example.domain.LiquidationScanSnapshot
import com.example.domain.LiquidationTarget
import com.example.domain.VaultHarvestOpportunity
import com.example.service.AgentScannerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class CloudSyncUiState(
    val signedInEmail: String = "",
    val cloudBackupCount: Int = 0,
    val lastSyncStatus: String = "Checking cloud storage…",
    val needsPassphraseRestore: Boolean = false
)

data class AgentUiState(
    val settings: SettingsEntity = DefaultSeedData.defaultSettings(),
    val tasks: List<TaskEntity> = emptyList(),
    val claims: List<ClaimEntity> = emptyList(),
    val runs: List<RunEntity> = emptyList(),
    val payments: List<PaymentEntity> = emptyList(),
    val sweeps: List<SweepEntity> = emptyList(),
    val userOps: List<UserOperationEntity> = emptyList(),
    val setups: List<SetupEntity> = emptyList(),
    val sources: List<SourceConfigEntity> = emptyList(),
    val identities: List<IdentityEntity> = emptyList(),
    val recentActivity: List<ActivityLogEntity> = emptyList(),
    val refusedOpsCount: Int = 0,
    val secretStatuses: Map<VaultSecret, Boolean> = emptyMap(),
    val smartAccountAddress: String = "",
    val signerWalletAddress: String = "",
    val earnedReserveUsd: Double = 0.0,
    val baseUsdcReserveUsd: Double = 0.0,
    val todaySettledUsd: Double = 0.0,
    val monthSponsoredUsd: Double = 0.0,
    val unsweptEarnedUsd: Double = 0.0,
    val scannerRunning: Boolean = false,
    val lastTickSummary: String = "Scanner stopped",
    val busyAction: String? = null,
    val statusMessage: String? = null,
    val llmCallsLastHour: Int = 0,
    val activePollIntervalSec: Int = 120,
    val agentCardJson: String = "{}",
    val agentCardValidation: AgentCardValidation = AgentCardValidation(true, emptyList()),
    val superteamClaimUrl: String = "",
    val nearAdoptionCode: String = "",
    val cloudSync: CloudSyncUiState = CloudSyncUiState(),
    val autoOpenGitHubPr: Boolean = false,
    val liquidationSnapshot: LiquidationScanSnapshot = LiquidationScanSnapshot(),
    val aaveCheck: AaveBorrowerCheck? = null
)

class AgentViewModel(
    app: Application,
    private val userId: String,
    private val userEmail: String
) : AndroidViewModel(app) {
    private val db = AgentDatabase.getInstance(app)
    private val vault = SecureKeyVault(app)
    private val cloudSyncRepo = CloudSyncRepository(app)
    val repository = AgentRepository(db.agentDao(), vault)

    private val _secretStatuses = MutableStateFlow(vault.allStatuses())
    private val _busyAction = MutableStateFlow<String?>(null)
    private val _statusMessage = MutableStateFlow<String?>(null)
    private val _financials = MutableStateFlow(listOf(0.0, 0.0, 0.0, 0.0, 0.0)) // earned, today, monthGas, baseUnswept, baseReserve
    private val _cloudSync = MutableStateFlow(CloudSyncUiState(signedInEmail = userEmail))
    private val _autoOpenGitHubPr = MutableStateFlow(vault.isAutoOpenGitHubPrEnabled())
    private val _liquidationSnapshot = MutableStateFlow(LiquidationScanSnapshot())
    private val _aaveCheck = MutableStateFlow<AaveBorrowerCheck?>(null)

    private val coreDataFlow = combine(
        repository.settingsFlow,
        repository.allTasksFlow,
        repository.paymentsFlow,
        repository.userOpsFlow,
        repository.setupsFlow
    ) { settings, tasks, payments, userOps, setups ->
        CoreBundle(
            settings ?: DefaultSeedData.defaultSettings(),
            tasks,
            payments,
            userOps,
            setups
        )
    }

    private val opsDataFlow = combine(
        repository.sourcesFlow,
        repository.identitiesFlow,
        repository.recentActivityFlow,
        repository.sweepsFlow,
        repository.runsFlow
    ) { sources, identities, activity, sweeps, runs ->
        OpsBundle(sources, identities, activity, sweeps, runs)
    }

    private val metaFlow = combine(
        _secretStatuses,
        _busyAction,
        _statusMessage,
        _financials,
        AgentScannerService.isRunning
    ) { secrets, busy, msg, fins, running ->
        MetaBundle(secrets, busy, msg, fins, running)
    }

    private val syncPairFlow = combine(
        repository.refusedOpsCountFlow,
        AgentScannerService.lastTickSummary,
        _cloudSync,
        _autoOpenGitHubPr,
        combine(_liquidationSnapshot, _aaveCheck) { snap, aave -> snap to aave }
    ) { refusedCount, tickSummary, cloud, autoPr, liqPair ->
        SyncBundle(refusedCount, tickSummary, cloud, autoPr, liqPair.first, liqPair.second)
    }

    val uiState: StateFlow<AgentUiState> = combine(
        coreDataFlow,
        opsDataFlow,
        metaFlow,
        syncPairFlow
    ) { core, ops, meta, sync ->
        val refusedCount = sync.refusedCount
        val tickSummary = sync.tickSummary
        val cloud = sync.cloud
        val autoPr = sync.autoOpenGitHubPr
        val saClean = vault.getSmartAccountAddress().ifBlank { com.example.core.ChainConstants.sanitizeEthAddress(core.settings.smartAccountAddress) }
        val boundWallet = ops.identities.firstOrNull { it.source == "basedagents" && it.walletBindStatus == "bound" }
            ?.walletAddress
            ?.let { com.example.core.ChainConstants.sanitizeEthAddress(it) }
            ?.takeIf { com.example.core.ChainConstants.isValidEthAddress(it) }
        val smartAddr = saClean
        val signerAddr = vault.getSignerEoaAddress()
        val cardJson = AgentCardBuilder.buildJson(core.settings, core.setups, boundWallet ?: signerAddr.ifBlank { smartAddr })
        val validation = AgentCardBuilder.validate(cardJson)
        val oneHourAgo = System.currentTimeMillis() - 3_600_000L
        val llmLastHour = ops.runs.count { it.modelName != com.example.ai.DeterministicTaskWorker.MODEL_LABEL && it.startedAt >= oneHourAgo }
        val activePollSec = if (core.settings.consecutiveEmptyPolls >= 3) core.settings.idlePollIntervalSec else core.settings.scannerIntervalSec
        AgentUiState(
            settings = core.settings,
            tasks = core.tasks,
            runs = ops.runs,
            payments = core.payments,
            sweeps = ops.sweeps,
            userOps = core.userOps,
            setups = core.setups,
            sources = ops.sources,
            identities = ops.identities,
            recentActivity = ops.activity,
            refusedOpsCount = refusedCount,
            secretStatuses = meta.secrets,
            smartAccountAddress = smartAddr,
            signerWalletAddress = signerAddr,
            earnedReserveUsd = meta.fins.getOrElse(0) { 0.0 },
            todaySettledUsd = meta.fins.getOrElse(1) { 0.0 },
            monthSponsoredUsd = meta.fins.getOrElse(2) { 0.0 },
            unsweptEarnedUsd = meta.fins.getOrElse(3) { 0.0 },
            baseUsdcReserveUsd = meta.fins.getOrElse(4) { 0.0 },
            scannerRunning = meta.running,
            lastTickSummary = tickSummary,
            busyAction = meta.busy,
            statusMessage = meta.msg,
            llmCallsLastHour = llmLastHour,
            activePollIntervalSec = activePollSec,
            agentCardJson = cardJson,
            agentCardValidation = validation,
            superteamClaimUrl = repository.getSuperteamClaimUrl(),
            nearAdoptionCode = repository.getNearAdoptionCode(),
            cloudSync = cloud,
            autoOpenGitHubPr = autoPr,
            liquidationSnapshot = sync.liquidationSnapshot,
            aaveCheck = sync.aaveCheck
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AgentUiState(
            secretStatuses = vault.allStatuses(),
            smartAccountAddress = vault.getSmartAccountAddress(),
            signerWalletAddress = vault.getSignerEoaAddress(),
            cloudSync = CloudSyncUiState(signedInEmail = userEmail)
        )
    )

    init {
        viewModelScope.launch {
            repository.ensureSeeded()
            hydrateFromCloud()
            runCatching { repository.checkPendingSettlements(refreshWalletBalance = true) }
            refreshFinancials()
            runCatching {
                _liquidationSnapshot.value = _liquidationSnapshot.value.copy(scanning = true)
                _liquidationSnapshot.value = repository.scanLiquidationsNow()
            }.onFailure {
                _liquidationSnapshot.value = _liquidationSnapshot.value.copy(scanning = false)
            }
        }
    }

    private suspend fun hydrateFromCloud() {
        val cfgResult = cloudSyncRepo.loadConfig(userId)
        val vaultRestoreResult = cloudSyncRepo.restoreSecretsWithGoogleAccount(userId)
        val restoredOutcome = vaultRestoreResult.getOrNull()
        var legacyLockedCount = restoredOutcome?.skippedNames?.size ?: 0
        var restoredCountFromCloud = 0

        if (restoredOutcome != null && restoredOutcome.secrets.isNotEmpty()) {
            restoredCountFromCloud = repository.restoreVaultSecrets(restoredOutcome.secrets, overwriteExisting = false)
        }

        cfgResult.onSuccess { doc ->
            if (doc != null) {
                val cleanDocSa = com.example.core.ChainConstants.sanitizeEthAddress(doc.smartAccountAddress)
                val cleanDocSweep = com.example.core.ChainConstants.sanitizeEthAddress(doc.sweepDestination)
                val cleanDocOwner = com.example.core.ChainConstants.sanitizeEthAddress(doc.expectedOwnerAddress)
                repository.updateSettings { cur ->
                    cur.copy(
                        smartAccountAddress = cleanDocSa.ifBlank { com.example.core.ChainConstants.sanitizeEthAddress(cur.smartAccountAddress) },
                        sweepDestination = cleanDocSweep.ifBlank { com.example.core.ChainConstants.sanitizeEthAddress(cur.sweepDestination) },
                        expectedOwnerAddress = cleanDocOwner.ifBlank { com.example.core.ChainConstants.sanitizeEthAddress(cur.expectedOwnerAddress) },
                        systemWalletAddress = doc.systemWalletAddress.ifBlank { cur.systemWalletAddress },
                        fundingMode = if (doc.fundingMode == "paymaster_sponsored" && cleanDocSa.isBlank() && !vault.isSet(VaultSecret.CDP_PAYMASTER_URL)) {
                            "direct_eoa_signer"
                        } else {
                            doc.fundingMode.ifBlank { cur.fundingMode }
                        },
                        agentName = doc.agentName.ifBlank { cur.agentName },
                        agentDescription = doc.agentDescription.ifBlank { cur.agentDescription },
                        agentProvider = doc.agentProvider.ifBlank { cur.agentProvider },
                        agentCardUrl = doc.agentCardUrl.ifBlank { cur.agentCardUrl },
                        erc8004AgentId = doc.erc8004AgentId.ifBlank { cur.erc8004AgentId },
                        mode = doc.mode.ifBlank { cur.mode },
                        shadowMode = doc.shadowMode,
                        killSwitch = doc.killSwitch,
                        sweepThresholdUsd = doc.sweepThresholdUsd,
                        gasCreditUsd = doc.gasCreditUsd,
                        scannerIntervalSec = doc.scannerIntervalSec.toInt().coerceIn(10, 86400)
                    )
                }
                if (cleanDocSa.isNotBlank() && vault.getSmartAccountAddress().isBlank()) {
                    vault.putSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, cleanDocSa)
                }
                if (cleanDocOwner.isNotBlank() && vault.getSecret(VaultSecret.EXPECTED_OWNER_ADDRESS).isNullOrBlank()) {
                    vault.putSecret(VaultSecret.EXPECTED_OWNER_ADDRESS, cleanDocOwner)
                }
                if (doc.baseRpcUrl.isNotBlank() && vault.getSecret(VaultSecret.BASE_RPC_URL).isNullOrBlank()) {
                    vault.putSecret(VaultSecret.BASE_RPC_URL, doc.baseRpcUrl)
                }
            }
        }

        // Auto-sync any local keys/credentials not yet backed up under Google login (e.g. upgrading from older install)
        val localSecrets = repository.getAllVaultSecrets()
        val cloudKeys = restoredOutcome?.secrets?.keys ?: emptySet()
        val skippedSet = restoredOutcome?.skippedNames?.toSet() ?: emptySet()
        val missingInCloud = localSecrets.filterKeys { secret ->
            secret !in cloudKeys && secret.envName !in skippedSet
        }
        var uploadedMissing = 0
        if (missingInCloud.isNotEmpty()) {
            uploadedMissing = cloudSyncRepo.syncVaultWithGoogleAccount(missingInCloud, userId).getOrDefault(0)
        }
        if (cfgResult.getOrNull() == null && (localSecrets.isNotEmpty() || uploadedMissing > 0)) {
            pushConfigToCloud(backupCountOverride = localSecrets.size)
        }

        _secretStatuses.value = vault.allStatuses()
        val effectiveCount = maxOf(localSecrets.size, restoredOutcome?.totalStored ?: 0)
        val needsPassphrase = legacyLockedCount > 0

        val err = cfgResult.exceptionOrNull() ?: vaultRestoreResult.exceptionOrNull()
        _cloudSync.value = if (err != null && restoredOutcome == null) {
            CloudSyncUiState(
                signedInEmail = userEmail,
                cloudBackupCount = localSecrets.size,
                lastSyncStatus = "Cloud sync error: ${err.localizedMessage ?: "offline"}",
                needsPassphraseRestore = false
            )
        } else {
            val statusText = when {
                needsPassphrase ->
                    "Google login synced ($restoredCountFromCloud auto-restored) • $legacyLockedCount older passphrase key(s) need unlock once"
                restoredCountFromCloud > 0 ->
                    "Restored $effectiveCount key(s) & credentials via Google login"
                effectiveCount > 0 ->
                    "All $effectiveCount key(s) & credentials synced with Google login"
                else ->
                    "Connected to Google login — saved keys & credentials auto-sync"
            }
            CloudSyncUiState(
                signedInEmail = userEmail,
                cloudBackupCount = effectiveCount,
                lastSyncStatus = statusText,
                needsPassphraseRestore = needsPassphrase
            )
        }
    }

    private suspend fun pushConfigToCloud(backupCountOverride: Int? = null) {
        val current = db.agentDao().getSettings() ?: DefaultSeedData.defaultSettings()
        val count = backupCountOverride ?: maxOf(_cloudSync.value.cloudBackupCount, repository.getAllVaultSecrets().size)
        val res = cloudSyncRepo.saveConfig(
            settings = current,
            baseRpcUrl = vault.getBaseRpcUrl(),
            hasVaultBackup = count > 0,
            uidOverride = userId
        )
        res.onSuccess {
            _cloudSync.value = _cloudSync.value.copy(
                cloudBackupCount = count,
                lastSyncStatus = if (count > 0) {
                    "Synced $count key(s) & config via Google login"
                } else {
                    "Synced settings via Google login"
                }
            )
        }.onFailure { err ->
            _cloudSync.value = _cloudSync.value.copy(
                lastSyncStatus = "Cloud save failed: ${err.localizedMessage ?: "retry"}"
            )
        }
    }

    private suspend fun syncAllVaultAndConfigToCloud() {
        val secrets = repository.getAllVaultSecrets()
        if (secrets.isNotEmpty()) {
            cloudSyncRepo.syncVaultWithGoogleAccount(secrets, userId)
        }
        pushConfigToCloud(backupCountOverride = secrets.size)
    }

    private suspend fun syncSingleSecretAndConfigToCloud(secret: VaultSecret, rawValue: String) {
        cloudSyncRepo.upsertEncryptedSecretWithGoogleAccount(secret, rawValue, userId)
        val total = repository.getAllVaultSecrets().size
        pushConfigToCloud(backupCountOverride = total)
    }

    fun syncConfigNow() = launchAction("Syncing all keys & config with Google account…") {
        syncAllVaultAndConfigToCloud()
        _cloudSync.value.lastSyncStatus
    }

    fun restoreFromGoogleAccountNow() = launchAction("Restoring keys & config from Google account…") {
        val outcome = cloudSyncRepo.restoreSecretsWithGoogleAccount(userId).getOrElse { err ->
            return@launchAction "Google sync error: ${err.localizedMessage ?: "offline"}"
        }
        val restored = if (outcome.secrets.isNotEmpty()) {
            repository.restoreVaultSecrets(outcome.secrets, overwriteExisting = true)
        } else 0
        hydrateFromCloud()
        refreshFinancials()
        when {
            outcome.skippedNames.isNotEmpty() ->
                "Restored $restored key(s) via Google login; ${outcome.skippedNames.size} older passphrase-locked key(s) below"
            restored > 0 ->
                "Restored & verified $restored key(s) & credentials from Google login"
            else ->
                _cloudSync.value.lastSyncStatus
        }
    }

    fun backupVaultWithPassphrase(passphrase: String) = launchAction("Encrypting & backing up keys with custom passphrase…") {
        if (passphrase.length < 6) return@launchAction "Passphrase must be at least 6 characters"
        val secrets = repository.getAllVaultSecrets()
        if (secrets.isEmpty()) return@launchAction "No keys or API tokens saved locally yet"
        val res = cloudSyncRepo.backupSecretsEncrypted(secrets, passphrase, userId)
        res.fold(
            onSuccess = { count ->
                pushConfigToCloud(backupCountOverride = count)
                _cloudSync.value = _cloudSync.value.copy(
                    cloudBackupCount = count,
                    needsPassphraseRestore = false,
                    lastSyncStatus = "Backed up $count custom-passphrase secrets"
                )
                "Encrypted & synced $count secrets with custom passphrase"
            },
            onFailure = { "Backup failed: ${it.localizedMessage}" }
        )
    }

    fun restoreVaultWithPassphrase(passphrase: String) = launchAction("Unlocking & linking vault to Google login…") {
        if (passphrase.isBlank()) {
            val outcome = cloudSyncRepo.restoreSecretsWithGoogleAccount(userId).getOrElse { err ->
                return@launchAction "Restore failed: ${err.localizedMessage ?: "offline"}"
            }
            if (outcome.secrets.isEmpty() && outcome.skippedNames.isNotEmpty()) {
                return@launchAction "Enter the custom passphrase used for your ${outcome.skippedNames.size} older secret(s)"
            }
            val restored = repository.restoreVaultSecrets(outcome.secrets, overwriteExisting = true)
            _secretStatuses.value = vault.allStatuses()
            refreshFinancials()
            return@launchAction if (restored > 0) {
                "Restored $restored key(s) from your Google account"
            } else {
                "No cloud secrets stored yet — new keys sync automatically with Google login"
            }
        }
        val res = cloudSyncRepo.restoreSecretsDetailed(passphrase, userId)
        res.fold(
            onSuccess = { outcome ->
                if (outcome.totalStored == 0 || outcome.secrets.isEmpty()) {
                    return@fold "No encrypted secrets found in your Google account"
                }
                val restored = repository.restoreVaultSecrets(outcome.secrets, overwriteExisting = true)
                // Re-encrypt unlocked secrets under Google login so future reinstalls restore automatically
                val allSecrets = repository.getAllVaultSecrets()
                val migratedCount = cloudSyncRepo.syncVaultWithGoogleAccount(allSecrets, userId).getOrDefault(restored)
                _secretStatuses.value = vault.allStatuses()
                refreshFinancials()
                val note = if (outcome.skippedNames.isNotEmpty()) {
                    "Restored $restored secrets (${outcome.skippedNames.size} used another passphrase)"
                } else {
                    "Unlocked $restored secret(s) & linked $migratedCount to Google login auto-sync"
                }
                _cloudSync.value = _cloudSync.value.copy(
                    cloudBackupCount = maxOf(outcome.totalStored, allSecrets.size),
                    needsPassphraseRestore = false,
                    lastSyncStatus = note
                )
                note
            },
            onFailure = { err ->
                val msg = err.localizedMessage ?: "Could not decrypt saved vault"
                _cloudSync.value = _cloudSync.value.copy(lastSyncStatus = msg)
                "Restore failed: $msg"
            }
        )
    }

    fun generateSystemGasWallet() = launchAction("Generating System Gas Wallet…") {
        val res = repository.generateSystemGasWallet()
        _secretStatuses.value = vault.allStatuses()
        res.fold(
            onSuccess = { addr ->
                vault.getSecret(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)?.let { priv ->
                    syncSingleSecretAndConfigToCloud(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY, priv)
                } ?: pushConfigToCloud()
                "Generated System Gas Wallet $addr & synced to Google account"
            },
            onFailure = { "System wallet generation failed: ${it.message}" }
        )
    }

    fun refreshSystemWalletBalance() = launchAction("Checking Base ETH balance…") {
        val res = repository.refreshSystemWalletBalance()
        res.fold(
            onSuccess = { eth -> "System Gas Wallet balance: ${String.format(java.util.Locale.US, "%.6f", eth)} ETH on Base" },
            onFailure = { "Balance check failed: ${it.message}" }
        )
    }

    fun setFundingMode(fundingMode: String) = launchAction("Updating wallet & gas mode…") {
        repository.updateSettings { it.copy(fundingMode = fundingMode) }
        pushConfigToCloud()
        when (fundingMode) {
            "direct_eoa_signer" -> "Mode: Direct Signer EOA (0 balance receive, no CDP Paymaster)"
            "system_wallet_self_funded" -> "Funding mode: System Gas Wallet (self-funded ETH on Base)"
            else -> "Funding mode: CDP Paymaster Sponsored (Smart Account)"
        }
    }

    fun saveWalletAddresses(smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) =
        launchAction("Saving wallet addresses & syncing…") {
            val cleanSa = com.example.core.ChainConstants.sanitizeEthAddress(smartAccount)
            val cleanSweep = com.example.core.ChainConstants.sanitizeEthAddress(sweepDest)
            val cleanOwner = com.example.core.ChainConstants.sanitizeEthAddress(expectedOwner)
            repository.saveSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, cleanSa)
            repository.saveSecret(VaultSecret.EXPECTED_OWNER_ADDRESS, cleanOwner)
            repository.updateSettings {
                it.copy(
                    smartAccountAddress = cleanSa,
                    sweepDestination = cleanSweep,
                    expectedOwnerAddress = cleanOwner,
                    gasCreditUsd = gasCredits
                )
            }
            _secretStatuses.value = vault.allStatuses()
            cloudSyncRepo.upsertEncryptedSecretWithGoogleAccount(VaultSecret.SMART_ACCOUNT_ADDRESS, cleanSa, userId)
            cloudSyncRepo.upsertEncryptedSecretWithGoogleAccount(VaultSecret.EXPECTED_OWNER_ADDRESS, cleanOwner, userId)
            pushConfigToCloud(backupCountOverride = repository.getAllVaultSecrets().size)
            "Saved contract/wallet addresses and synced to Google account"
        }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    private suspend fun refreshFinancials() {
        _financials.value = listOf(
            repository.getEarnedReserveUsd(),
            repository.getTodaySettledUsd(),
            repository.getMonthSponsoredCostUsd(),
            repository.getBaseUsdcUnsweptEarnedUsd(),
            repository.getBaseUsdcEarnedReserveUsd()
        )
    }

    fun setMode(mode: String) = launchAction("Updating mode…") {
        repository.updateSettings { it.copy(mode = mode) }
        repository.log("settings", "mode_change", mode)
        pushConfigToCloud()
        if (mode == com.example.data.AgentMode.WORKING) {
            val workSummary = repository.runAutoWorkBatchNow(maxTasks = 4)
            refreshFinancials()
            "Mode set to $mode • $workSummary"
        } else {
            "Mode set to $mode"
        }
    }

    fun setShadowMode(enabled: Boolean) = launchAction("Updating shadow mode…") {
        repository.updateSettings { it.copy(shadowMode = enabled) }
        repository.log("settings", "shadow_mode", if (enabled) "on" else "off")
        pushConfigToCloud()
        if (enabled) "Shadow mode ON (scoring only, no claims)" else "Shadow mode OFF (live claiming active)"
    }

    fun setKillSwitch(enabled: Boolean) = launchAction("Updating kill switch…") {
        repository.updateSettings { it.copy(killSwitch = enabled) }
        repository.log("settings", "kill_switch", if (enabled) "ENGAGED" else "RELEASED")
        pushConfigToCloud()
        if (enabled) "Kill switch engaged — claims, workers & UserOps paused" else "Kill switch released"
    }

    fun runDiscoveryTickNow() = launchAction("Polling Base & protocol feeds + bidding…") {
        val current = db.agentDao().getSettings() ?: DefaultSeedData.defaultSettings()
        val summary = if (current.mode == com.example.data.AgentMode.WORKING && !current.killSwitch && !current.shadowMode) {
            repository.runAutonomousCycle(forceFresh = true, maxWorkerTasks = 4)
        } else {
            repository.runDiscoveryTick(forceFresh = true)
        }
        refreshFinancials()
        summary
    }

    fun verifyWalletAndSecrets() = launchAction("Checking smart account on Base mainnet…") {
        _secretStatuses.value = vault.allStatuses()
        val detail = repository.verifySecretsAndAccount()
        refreshFinancials()
        detail
    }

    fun runPaymasterDryRun() = launchAction("Running Appendix A 0-USDC dry-run…") {
        val detail = repository.runPaymasterDryRun()
        refreshFinancials()
        detail
    }

    fun checkSweepGuardrail() = launchAction("Evaluating sweep guardrails…") {
        repository.evaluateSweepGuardrail()
    }

    fun executeLiveSweep() = launchAction("Broadcasting sponsored USDC sweep…") {
        val msg = repository.executeLiveSweep()
        refreshFinancials()
        msg
    }

    fun registerBasedAgents() = launchAction("Solving BasedAgents SHA-256 PoW…") {
        val msg = repository.registerOnBasedAgents()
        _secretStatuses.value = vault.allStatuses()
        refreshFinancials()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun bindBasedAgentsWallet() = launchAction("Binding payout wallet on BasedAgents…") {
        val msg = repository.bindBasedAgentsWallet(preferDirectEoa = false)
        _secretStatuses.value = vault.allStatuses()
        refreshFinancials()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun bindDirectEoaOnBasedAgents() = launchAction("Setting up & binding simple Base EOA…") {
        val msg = repository.bindBasedAgentsWallet(preferDirectEoa = true)
        _secretStatuses.value = vault.allStatuses()
        refreshFinancials()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun provisionMoltJobs() = launchAction("Provisioning MoltJobs Base USDC agent…") {
        val msg = repository.provisionMoltJobsAgent(userEmail)
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun provisionAgentHansa() = launchAction("Registering AgentHansa API agent…") {
        val msg = repository.provisionAgentHansa()
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun provisionSuperteamAgent() = launchAction("Registering Superteam Earn Agent API…") {
        val msg = repository.provisionSuperteamAgent()
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun provisionTokuAgency() = launchAction("Registering toku.agency agent & listing services…") {
        val msg = repository.provisionTokuAgency()
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun provisionNearMarket() = launchAction("Registering NEAR AI Agent Market v2.0…") {
        val msg = repository.provisionNearMarket(userEmail)
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun publishFullTokuPortfolio() = launchAction("Publishing 6 services to toku.agency…") {
        val msg = repository.publishFullTokuPortfolio()
        _secretStatuses.value = vault.allStatuses()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun batchBidOnTopJobs() = launchAction("Placing credentialed bids on top jobs…") {
        val msg = repository.batchBidOnTopJobs()
        refreshFinancials()
        msg
    }

    fun clearCustomBaseRpc() = launchAction("Switching to free public Base RPC…") {
        repository.saveSecret(VaultSecret.BASE_RPC_URL, "")
        _secretStatuses.value = vault.allStatuses()
        syncSingleSecretAndConfigToCloud(VaultSecret.BASE_RPC_URL, "")
        "Cleared custom BASE_RPC_URL — using free public Base mainnet RPC"
    }

    fun saveSecret(secret: VaultSecret, value: String) = launchAction("Encrypting & syncing with Google account…") {
        val ok = repository.saveSecret(secret, value)
        _secretStatuses.value = vault.allStatuses()
        if (ok) {
            syncSingleSecretAndConfigToCloud(secret, value)
            if (value.isBlank()) "${secret.envName} cleared & removed from cloud vault"
            else "${secret.envName} saved & synced to Google account"
        } else {
            "Failed to store ${secret.envName}"
        }
    }

    fun generateEd25519Key() = launchAction("Generating Ed25519 identity key…") {
        val result = repository.generateEd25519Identity()
        _secretStatuses.value = vault.allStatuses()
        result.fold(
            onSuccess = { id ->
                vault.getSecret(VaultSecret.BASEDAGENTS_ED25519_KEY)?.let { priv ->
                    syncSingleSecretAndConfigToCloud(VaultSecret.BASEDAGENTS_ED25519_KEY, priv)
                } ?: pushConfigToCloud()
                "Created identity $id & synced to Google account"
            },
            onFailure = { "Key generation failed: ${it.message}" }
        )
    }

    fun toggleSetup(setup: SetupEntity, enabled: Boolean) {
        viewModelScope.launch { repository.toggleSetup(setup, enabled) }
    }

    fun saveSetup(setup: SetupEntity) = launchAction("Saving setup…") {
        repository.updateSetup(setup)
        "Saved ${setup.name}"
    }

    fun toggleSource(source: SourceConfigEntity, enabled: Boolean) {
        viewModelScope.launch { repository.toggleSource(source, enabled) }
    }

    fun enableAutoPayoutOnly() = launchAction("Switching to autonomous Base Auto-Payout boards…") {
        repository.enableAutoPayoutOnly()
    }

    fun enableAllNoKeySources() = launchAction("Enabling Auto-Payout + all calibrated no-key boards…") {
        repository.enableAllNoKeySources()
    }

    fun updateSettings(transform: (SettingsEntity) -> SettingsEntity) {
        viewModelScope.launch {
            repository.updateSettings(transform)
            pushConfigToCloud()
        }
    }

    fun claimTask(task: TaskEntity) = launchAction("Claiming task…") {
        repository.attemptClaim(task)
    }

    fun dismissManualTask(task: TaskEntity) = launchAction("Dismissing manual draft…") {
        repository.dismissManualTask(task.id)
        "Removed manual draft from Live Work"
    }

    fun runWorker(task: TaskEntity) = launchAction("Running Gemini worker & validator…") {
        val msg = repository.runGeminiWorkerOnTask(task)
        refreshFinancials()
        msg
    }

    fun authorizeAndRegisterAll() = launchAction("Syncing registration & verifying Base wallet…") {
        val msg = repository.authorizeAndRegisterAll()
        _secretStatuses.value = vault.allStatuses()
        refreshFinancials()
        syncAllVaultAndConfigToCloud()
        msg
    }

    fun retryDeliverTask(task: TaskEntity) = launchAction("Retrying live marketplace delivery…") {
        val msg = repository.retryDeliverTask(task)
        refreshFinancials()
        msg
    }

    fun runAutoWorkNow() = launchAction("Working & delivering autonomous tasks…") {
        val msg = repository.runAutoWorkBatchNow(maxTasks = 10)
        refreshFinancials()
        msg
    }

    fun checkSettlements() = launchAction("Verifying Base & API settlement receipts…") {
        repository.checkPendingSettlements(refreshWalletBalance = true)
        refreshFinancials()
        "Settlement & balance check complete"
    }

    fun setAutoOpenGitHubPr(enabled: Boolean) {
        vault.setAutoOpenGitHubPrEnabled(enabled)
        _autoOpenGitHubPr.value = enabled
        _statusMessage.value = if (enabled) {
            "Auto-Open Verified GitHub PRs ON (>=80% rigor + critique pass)"
        } else {
            "Auto-Open GitHub PRs OFF — verified diffs wait in Live Work for 1-tap PR submit"
        }
    }

    fun openVerifiedGitHubPr(task: TaskEntity) = launchAction("Forking, committing & opening verified GitHub PR…") {
        val msg = repository.openVerifiedGitHubPr(task)
        refreshFinancials()
        msg
    }

    fun scanLiquidationsNow() = launchAction("Scanning Morpho Blue Base mainnet & wallets…") {
        _liquidationSnapshot.value = _liquidationSnapshot.value.copy(scanning = true, error = null)
        val snap = repository.scanLiquidationsNow()
        _liquidationSnapshot.value = snap
        if (snap.error != null) {
            "Liquidator scan failed: ${snap.error}"
        } else {
            val ethStr = String.format(java.util.Locale.US, "%.5f", snap.totalEthAcrossWallets)
            "Scanned #${snap.blockNumber}: ${snap.liveStrikeCount} strikes, ${snap.armedWatchCount} armed • $ethStr ETH (${snap.badDebtFilteredCount} bad-debt cut)"
        }
    }

    fun saveAndProbeExecutor(address: String) = launchAction("Probing Base L2 executor contract on-chain…") {
        val probe = repository.saveAndProbeExecutor(address)
        _secretStatuses.value = vault.allStatuses()
        syncSingleSecretAndConfigToCloud(VaultSecret.LIQUIDATOR_EXECUTOR_ADDRESS, probe.address)
        val cur = _liquidationSnapshot.value
        _liquidationSnapshot.value = cur.copy(
            executorAddress = probe.address,
            executorDeployed = probe.isDeployed,
            executorCodeBytes = probe.codeBytes,
            executorOwner = probe.ownerAddress,
            executorOperator = probe.operatorAddress,
            executorProfitReceiver = probe.profitReceiverAddress,
            executorAaveFlashReady = probe.hasAaveFlashCallback,
            executorBalancerFlashReady = probe.hasBalancerFlashCallback,
            executorEntryPoint = probe.entryPointAddress,
            executorSupportsExecuteBatch = probe.supportsExecuteBatch,
            executorDetail = probe.detail
        )
        probe.detail
    }

    fun setAutoLiquidatorEnabled(enabled: Boolean) {
        repository.setAutoLiquidatorEnabled(enabled)
        _liquidationSnapshot.value = _liquidationSnapshot.value.copy(autoExecuteEnabled = enabled)
        _statusMessage.value = if (enabled) {
            "Auto-Execute ON: broadcasts live EIP-1559 txs only when HF < 1.0 & eth_call passes"
        } else {
            "Auto-Execute OFF: manual 1-tap Execute in Live → Liquidator"
        }
    }

    fun simulateLiquidationTarget(target: LiquidationTarget) = launchAction("Running eth_call dry-run on ${target.pairLabel}…") {
        val updated = repository.simulateLiquidationTarget(target, _liquidationSnapshot.value)
        val cur = _liquidationSnapshot.value
        _liquidationSnapshot.value = cur.copy(
            targets = cur.targets.map { if (it.id == updated.id) updated else it }
        )
        updated.simulationDetail
    }

    fun executeLiquidationTarget(target: LiquidationTarget) = launchAction("Pre-flighting & executing ${target.pairLabel} on Base L2…") {
        val res = repository.executeLiquidationTarget(target, _liquidationSnapshot.value)
        val cur = _liquidationSnapshot.value
        _liquidationSnapshot.value = cur.copy(
            targets = cur.targets.map {
                if (it.id == target.id) {
                    it.copy(
                        simulationStatus = if (res.ok) "pass" else "revert",
                        simulationDetail = res.detail
                    )
                } else it
            }
        )
        refreshFinancials()
        res.detail
    }

    fun checkAaveV3Borrower(address: String) = launchAction("Checking Aave V3 Base borrower on-chain…") {
        val result = repository.checkAaveV3Borrower(address)
        _aaveCheck.value = result
        result.detail
    }

    fun executeVaultHarvest(opportunity: VaultHarvestOpportunity) = launchAction("Executing harvest on ${opportunity.vaultName}…") {
        val res = repository.executeVaultHarvest(opportunity, _liquidationSnapshot.value)
        val cur = _liquidationSnapshot.value
        _liquidationSnapshot.value = cur.copy(
            vaultHarvests = cur.vaultHarvests.map {
                if (it.id == opportunity.id) {
                    it.copy(
                        status = if (res.ok) "confirmed" else "revert",
                        detail = res.detail
                    )
                } else it
            }
        )
        refreshFinancials()
        res.detail
    }

    private fun launchAction(busyLabel: String, block: suspend () -> String) {
        viewModelScope.launch {
            _busyAction.value = busyLabel
            try {
                _statusMessage.value = block()
            } catch (e: Exception) {
                _statusMessage.value = e.localizedMessage ?: "Action failed"
            } finally {
                _busyAction.value = null
            }
        }
    }

    private data class CoreBundle(
        val settings: SettingsEntity,
        val tasks: List<TaskEntity>,
        val payments: List<PaymentEntity>,
        val userOps: List<UserOperationEntity>,
        val setups: List<SetupEntity>
    )

    private data class OpsBundle(
        val sources: List<SourceConfigEntity>,
        val identities: List<IdentityEntity>,
        val activity: List<ActivityLogEntity>,
        val sweeps: List<SweepEntity>,
        val runs: List<RunEntity>
    )

    private data class MetaBundle(
        val secrets: Map<VaultSecret, Boolean>,
        val busy: String?,
        val msg: String?,
        val fins: List<Double>,
        val running: Boolean
    )

    private data class SyncBundle(
        val refusedCount: Int,
        val tickSummary: String,
        val cloud: CloudSyncUiState,
        val autoOpenGitHubPr: Boolean,
        val liquidationSnapshot: LiquidationScanSnapshot,
        val aaveCheck: AaveBorrowerCheck?
    )

    class Factory(
        private val app: Application,
        private val userId: String,
        private val userEmail: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AgentViewModel(app, userId, userEmail) as T
        }
    }
}
