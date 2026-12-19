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
import com.example.domain.AgentCardBuilder
import com.example.domain.AgentCardValidation
import com.example.domain.AgentRepository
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
    val earnedReserveUsd: Double = 0.0,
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
    val cloudSync: CloudSyncUiState = CloudSyncUiState()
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
    private val _financials = MutableStateFlow(listOf(0.0, 0.0, 0.0, 0.0)) // earned, today, monthGas, unswept
    private val _cloudSync = MutableStateFlow(CloudSyncUiState(signedInEmail = userEmail))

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
        _cloudSync
    ) { refusedCount, tickSummary, cloud ->
        Triple(refusedCount, tickSummary, cloud)
    }

    val uiState: StateFlow<AgentUiState> = combine(
        coreDataFlow,
        opsDataFlow,
        metaFlow,
        syncPairFlow
    ) { core, ops, meta, syncPair ->
        val (refusedCount, tickSummary, cloud) = syncPair
        val smartAddr = vault.getSmartAccountAddress().ifBlank { core.settings.smartAccountAddress }
        val cardJson = AgentCardBuilder.buildJson(core.settings, core.setups, smartAddr)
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
            earnedReserveUsd = meta.fins.getOrElse(0) { 0.0 },
            todaySettledUsd = meta.fins.getOrElse(1) { 0.0 },
            monthSponsoredUsd = meta.fins.getOrElse(2) { 0.0 },
            unsweptEarnedUsd = meta.fins.getOrElse(3) { 0.0 },
            scannerRunning = meta.running,
            lastTickSummary = tickSummary,
            busyAction = meta.busy,
            statusMessage = meta.msg,
            llmCallsLastHour = llmLastHour,
            activePollIntervalSec = activePollSec,
            agentCardJson = cardJson,
            agentCardValidation = validation,
            cloudSync = cloud
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AgentUiState(
            secretStatuses = vault.allStatuses(),
            smartAccountAddress = vault.getSmartAccountAddress(),
            cloudSync = CloudSyncUiState(signedInEmail = userEmail)
        )
    )

    init {
        viewModelScope.launch {
            repository.ensureSeeded()
            refreshFinancials()
            hydrateFromCloud()
        }
    }

    private suspend fun hydrateFromCloud() {
        val cfgResult = cloudSyncRepo.loadConfig(userId)
        val backupCount = cloudSyncRepo.countEncryptedSecrets(userId).getOrDefault(0)
        cfgResult.onSuccess { doc ->
            if (doc != null) {
                repository.updateSettings { cur ->
                    cur.copy(
                        smartAccountAddress = doc.smartAccountAddress.ifBlank { cur.smartAccountAddress },
                        sweepDestination = doc.sweepDestination.ifBlank { cur.sweepDestination },
                        expectedOwnerAddress = doc.expectedOwnerAddress.ifBlank { cur.expectedOwnerAddress },
                        systemWalletAddress = doc.systemWalletAddress.ifBlank { cur.systemWalletAddress },
                        fundingMode = doc.fundingMode.ifBlank { cur.fundingMode },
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
                if (doc.smartAccountAddress.isNotBlank() && !vault.isSet(VaultSecret.SMART_ACCOUNT_ADDRESS)) {
                    vault.putSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, doc.smartAccountAddress)
                }
                if (doc.expectedOwnerAddress.isNotBlank() && !vault.isSet(VaultSecret.EXPECTED_OWNER_ADDRESS)) {
                    vault.putSecret(VaultSecret.EXPECTED_OWNER_ADDRESS, doc.expectedOwnerAddress)
                }
                if (doc.baseRpcUrl.isNotBlank() && !vault.isSet(VaultSecret.BASE_RPC_URL)) {
                    vault.putSecret(VaultSecret.BASE_RPC_URL, doc.baseRpcUrl)
                }
                _secretStatuses.value = vault.allStatuses()
                val needsRestore = backupCount > 0 && !vault.isSet(VaultSecret.AGENT_OWNER_PRIVATE_KEY) &&
                    !vault.isSet(VaultSecret.SYSTEM_WALLET_PRIVATE_KEY)
                _cloudSync.value = CloudSyncUiState(
                    signedInEmail = userEmail,
                    cloudBackupCount = backupCount,
                    lastSyncStatus = if (needsRestore) {
                        "Config restored • $backupCount encrypted secrets ready (enter passphrase to unlock)"
                    } else {
                        "Synced • $backupCount encrypted secrets stored in Google account"
                    },
                    needsPassphraseRestore = needsRestore
                )
            } else {
                _cloudSync.value = CloudSyncUiState(
                    signedInEmail = userEmail,
                    cloudBackupCount = backupCount,
                    lastSyncStatus = "No cloud config saved yet — edits will sync automatically",
                    needsPassphraseRestore = backupCount > 0
                )
            }
        }.onFailure { err ->
            _cloudSync.value = CloudSyncUiState(
                signedInEmail = userEmail,
                cloudBackupCount = backupCount,
                lastSyncStatus = "Cloud sync error: ${err.localizedMessage ?: "offline"}",
                needsPassphraseRestore = false
            )
        }
    }

    private suspend fun pushConfigToCloud(backupCountOverride: Int? = null) {
        val current = db.agentDao().getSettings() ?: DefaultSeedData.defaultSettings()
        val count = backupCountOverride ?: _cloudSync.value.cloudBackupCount
        val res = cloudSyncRepo.saveConfig(
            settings = current,
            baseRpcUrl = vault.getBaseRpcUrl(),
            hasVaultBackup = count > 0,
            uidOverride = userId
        )
        res.onSuccess {
            _cloudSync.value = _cloudSync.value.copy(
                cloudBackupCount = count,
                lastSyncStatus = "Synced to Google account ($count encrypted secrets)"
            )
        }.onFailure { err ->
            _cloudSync.value = _cloudSync.value.copy(
                lastSyncStatus = "Cloud save failed: ${err.localizedMessage ?: "retry"}"
            )
        }
    }

    fun syncConfigNow() = launchAction("Syncing config to Google account…") {
        pushConfigToCloud()
        _cloudSync.value.lastSyncStatus
    }

    fun backupVaultWithPassphrase(passphrase: String) = launchAction("Encrypting & backing up keys to cloud…") {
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
                    lastSyncStatus = "Backed up $count passphrase-encrypted secrets"
                )
                "Encrypted & synced $count secrets to your Google account"
            },
            onFailure = { "Backup failed: ${it.localizedMessage}" }
        )
    }

    fun restoreVaultWithPassphrase(passphrase: String) = launchAction("Decrypting cloud vault…") {
        val res = cloudSyncRepo.restoreSecretsEncrypted(passphrase, userId)
        res.fold(
            onSuccess = { map ->
                if (map.isEmpty()) return@fold "No encrypted secrets found in your Google account"
                val restored = repository.restoreVaultSecrets(map)
                _secretStatuses.value = vault.allStatuses()
                _cloudSync.value = _cloudSync.value.copy(
                    cloudBackupCount = restored,
                    needsPassphraseRestore = false,
                    lastSyncStatus = "Restored $restored secrets into device Keystore"
                )
                "Restored & unlocked $restored secrets from cloud backup"
            },
            onFailure = { "Restore failed: ${it.localizedMessage}" }
        )
    }

    fun generateSystemGasWallet() = launchAction("Generating System Gas Wallet…") {
        val res = repository.generateSystemGasWallet()
        _secretStatuses.value = vault.allStatuses()
        res.fold(
            onSuccess = { addr ->
                pushConfigToCloud()
                "Generated System Gas Wallet $addr — back up with your passphrase to sync"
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

    fun setFundingMode(fundingMode: String) = launchAction("Updating gas funding mode…") {
        repository.updateSettings { it.copy(fundingMode = fundingMode) }
        pushConfigToCloud()
        if (fundingMode == "system_wallet_self_funded") {
            "Funding mode: System Gas Wallet (self-funded ETH on Base)"
        } else {
            "Funding mode: CDP Paymaster Sponsored"
        }
    }

    fun saveWalletAddresses(smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) =
        launchAction("Saving wallet addresses & syncing…") {
            val cleanSa = smartAccount.trim()
            val cleanSweep = sweepDest.trim()
            val cleanOwner = expectedOwner.trim()
            if (cleanSa.isNotEmpty()) {
                repository.saveSecret(VaultSecret.SMART_ACCOUNT_ADDRESS, cleanSa)
            }
            if (cleanOwner.isNotEmpty()) {
                repository.saveSecret(VaultSecret.EXPECTED_OWNER_ADDRESS, cleanOwner)
            }
            repository.updateSettings {
                it.copy(
                    smartAccountAddress = cleanSa,
                    sweepDestination = cleanSweep,
                    expectedOwnerAddress = cleanOwner,
                    gasCreditUsd = gasCredits
                )
            }
            _secretStatuses.value = vault.allStatuses()
            pushConfigToCloud()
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
            repository.getUnsweptEarnedUsd()
        )
    }

    fun setMode(mode: String) = launchAction("Updating mode…") {
        repository.updateSettings { it.copy(mode = mode) }
        repository.log("settings", "mode_change", mode)
        pushConfigToCloud()
        "Mode set to $mode"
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

    fun runDiscoveryTickNow() = launchAction("Polling Base USDC marketplaces…") {
        val summary = repository.runDiscoveryTick()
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
        msg
    }

    fun bindBasedAgentsWallet() = launchAction("Binding payout wallet on BasedAgents…") {
        repository.bindBasedAgentsWallet()
    }

    fun registerClawlancer() = launchAction("Registering on Clawlancer…") {
        val msg = repository.registerOnClawlancer()
        _secretStatuses.value = vault.allStatuses()
        msg
    }

    fun saveSecret(secret: VaultSecret, value: String) = launchAction("Encrypting into Keystore…") {
        val ok = repository.saveSecret(secret, value)
        _secretStatuses.value = vault.allStatuses()
        if (ok) {
            pushConfigToCloud()
            if (value.isBlank()) "${secret.envName} cleared" else "${secret.envName} stored in Android Keystore"
        } else {
            "Failed to store ${secret.envName}"
        }
    }

    fun generateEd25519Key() = launchAction("Generating Ed25519 identity key…") {
        val result = repository.generateEd25519Identity()
        _secretStatuses.value = vault.allStatuses()
        result.fold(
            onSuccess = { "Created identity $it in Android Keystore" },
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

    fun updateSettings(transform: (SettingsEntity) -> SettingsEntity) {
        viewModelScope.launch {
            repository.updateSettings(transform)
            pushConfigToCloud()
        }
    }

    fun submitManualTask(
        title: String,
        description: String,
        acceptance: String,
        category: String,
        outputFormat: String
    ) = launchAction("Curating task…") {
        val res = repository.submitManualTask(title, description, acceptance, category, outputFormat)
        if (res.accepted) "Queued → matched setup: ${res.matchedSetupId}" else "Rejected: ${res.rejectReason}"
    }

    fun claimTask(task: TaskEntity) = launchAction("Claiming task…") {
        repository.attemptClaim(task)
    }

    fun runWorker(task: TaskEntity) = launchAction("Running Gemini worker & validator…") {
        val msg = repository.runGeminiWorkerOnTask(task)
        refreshFinancials()
        msg
    }

    fun checkSettlements() = launchAction("Verifying Base USDC receipts…") {
        repository.checkPendingSettlements()
        refreshFinancials()
        "Settlement check complete"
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
