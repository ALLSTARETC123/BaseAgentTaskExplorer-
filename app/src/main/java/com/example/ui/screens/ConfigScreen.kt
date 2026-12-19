package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.VaultSecret
import com.example.data.SetupEntity
import com.example.data.SourceConfigEntity
import com.example.ui.AgentUiState
import com.example.ui.components.KeyValueRow
import com.example.ui.components.ObsidianCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.theme.JetBrainsMonoFamily

@Composable
fun ConfigScreen(
    state: AgentUiState,
    onSaveSecret: (VaultSecret, String) -> Unit,
    onGenerateEd25519: () -> Unit,
    onGenerateSystemWallet: () -> Unit,
    onRefreshSystemWalletBalance: () -> Unit,
    onSetFundingMode: (String) -> Unit,
    onBackupVault: (String) -> Unit,
    onRestoreVault: (String) -> Unit,
    onSyncConfigNow: () -> Unit,
    onSignOut: () -> Unit,
    onRegisterBasedAgents: () -> Unit,
    onBindBasedAgentsWallet: () -> Unit,
    onRegisterClawlancer: () -> Unit,
    onVerifyWallet: () -> Unit,
    onRunPaymasterDryRun: () -> Unit,
    onToggleSource: (SourceConfigEntity, Boolean) -> Unit,
    onToggleSetup: (SetupEntity, Boolean) -> Unit,
    onSaveSetup: (SetupEntity) -> Unit,
    onSaveWalletAddresses: (smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) -> Unit,
    onUpdateAgentCard: (name: String, desc: String, provider: String, cardUrl: String, agentId: String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var editingSecret by remember { mutableStateOf<VaultSecret?>(null) }
    var editingSetup by remember { mutableStateOf<SetupEntity?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("Config & Vault", style = MaterialTheme.typography.headlineLarge)
            Text(
                "Google cloud sync, passphrase vault, system gas wallet & setups",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Secrets", "Sources", "Setups", "Card").forEachIndexed { idx, label ->
                    val active = selectedTab == idx
                    Surface(
                        onClick = { selectedTab = idx },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("config_tab_$idx"),
                        shape = MaterialTheme.shapes.small,
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        when (selectedTab) {
            0 -> SecretsTab(
                state = state,
                onEditSecret = { editingSecret = it },
                onGenerateEd25519 = onGenerateEd25519,
                onGenerateSystemWallet = onGenerateSystemWallet,
                onRefreshSystemWalletBalance = onRefreshSystemWalletBalance,
                onSetFundingMode = onSetFundingMode,
                onBackupVault = onBackupVault,
                onRestoreVault = onRestoreVault,
                onSyncConfigNow = onSyncConfigNow,
                onSignOut = onSignOut,
                onRegisterBasedAgents = onRegisterBasedAgents,
                onBindBasedAgentsWallet = onBindBasedAgentsWallet,
                onRegisterClawlancer = onRegisterClawlancer,
                onVerifyWallet = onVerifyWallet,
                onRunPaymasterDryRun = onRunPaymasterDryRun,
                onSaveWalletAddresses = onSaveWalletAddresses
            )
            1 -> SourcesTab(state.sources, onToggleSource)
            2 -> SetupsTab(state.setups, onToggleSetup) { editingSetup = it }
            else -> AgentCardTab(state, onUpdateAgentCard)
        }
    }

    editingSecret?.let { secret ->
        SecretEditDialog(
            secret = secret,
            isCurrentlySet = state.secretStatuses[secret] == true,
            onDismiss = { editingSecret = null },
            onSave = { value ->
                onSaveSecret(secret, value)
                editingSecret = null
            }
        )
    }

    editingSetup?.let { setup ->
        SetupEditDialog(
            setup = setup,
            onDismiss = { editingSetup = null },
            onSave = {
                onSaveSetup(it)
                editingSetup = null
            }
        )
    }
}

@Composable
private fun SecretsTab(
    state: AgentUiState,
    onEditSecret: (VaultSecret) -> Unit,
    onGenerateEd25519: () -> Unit,
    onGenerateSystemWallet: () -> Unit,
    onRefreshSystemWalletBalance: () -> Unit,
    onSetFundingMode: (String) -> Unit,
    onBackupVault: (String) -> Unit,
    onRestoreVault: (String) -> Unit,
    onSyncConfigNow: () -> Unit,
    onSignOut: () -> Unit,
    onRegisterBasedAgents: () -> Unit,
    onBindBasedAgentsWallet: () -> Unit,
    onRegisterClawlancer: () -> Unit,
    onVerifyWallet: () -> Unit,
    onRunPaymasterDryRun: () -> Unit,
    onSaveWalletAddresses: (smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) -> Unit
) {
    val context = LocalContext.current
    var smartAccount by remember(state.settings.smartAccountAddress, state.smartAccountAddress) {
        mutableStateOf(state.settings.smartAccountAddress.ifBlank { state.smartAccountAddress })
    }
    var sweepDest by remember(state.settings.sweepDestination) { mutableStateOf(state.settings.sweepDestination) }
    var expectedOwner by remember(state.settings.expectedOwnerAddress) { mutableStateOf(state.settings.expectedOwnerAddress) }
    var gasCredits by remember(state.settings.gasCreditUsd) { mutableStateOf(state.settings.gasCreditUsd.toString()) }
    var passphrase by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Google Account & Passphrase-Encrypted Cloud Vault
        item {
            ObsidianCard(
                borderColor = if (state.cloudSync.needsPassphraseRestore) {
                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Google Account & Cloud Vault", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.secondary)
                        Text(
                            state.cloudSync.signedInEmail.ifBlank { "Signed in" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    TextButton(
                        onClick = onSignOut,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("sign_out_button")
                    ) {
                        Text("Sign Out")
                    }
                }
                Text(
                    state.cloudSync.lastSyncStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("Vault Backup Passphrase (6+ chars)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("vault_passphrase_input")
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Keys are encrypted client-side (PBKDF2 + AES-256-GCM) with this passphrase before upload. Re-enter it after signing in on a new device to restore your keys.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onBackupVault(passphrase) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("backup_vault_button")
                    ) {
                        Text("Backup Keys", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { onRestoreVault(passphrase) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("restore_vault_button")
                    ) {
                        Text("Restore Keys", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onSyncConfigNow,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sync_config_button")
                ) {
                    Text("Sync Addresses & Settings Now")
                }
            }
        }

        // 2. System Gas Wallet (Optional Self-Funded Funding Mode)
        item {
            val sysAddr = state.settings.systemWalletAddress
            val isSelfFunded = state.settings.fundingMode == "system_wallet_self_funded"
            ObsidianCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)) {
                Text("System Gas Wallet & Funding Mode", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Generate a dedicated Base EOA for gas and fees. Use CDP Paymaster sponsorship OR select System Wallet self-funded mode after sending Base ETH to this address.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "paymaster_sponsored" to "Paymaster Sponsored",
                        "system_wallet_self_funded" to "System Wallet (ETH)"
                    ).forEach { (modeKey, modeLabel) ->
                        val active = state.settings.fundingMode == modeKey
                        Surface(
                            onClick = { onSetFundingMode(modeKey) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("funding_mode_$modeKey"),
                            shape = MaterialTheme.shapes.small,
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(
                                1.dp,
                                if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
                                Text(
                                    modeLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                KeyValueRow("Active mode", if (isSelfFunded) "Self-Funded System Wallet" else "CDP Paymaster Sponsored")
                KeyValueRow(
                    "System address",
                    sysAddr.ifBlank { "Not generated yet" }
                )
                KeyValueRow(
                    "Base ETH balance",
                    "${String.format(java.util.Locale.US, "%.6f", state.settings.systemWalletEthBalance)} ETH"
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onGenerateSystemWallet,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("generate_system_wallet_button")
                    ) {
                        Text(if (sysAddr.isBlank()) "Generate Wallet" else "Rotate Wallet", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onRefreshSystemWalletBalance,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("check_system_wallet_balance_button")
                    ) {
                        Text("Check ETH", maxLines = 1)
                    }
                }
                if (sysAddr.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("BaseAgent System Gas Wallet", sysAddr))
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("copy_system_wallet_button")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy system wallet address")
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy System Wallet Address")
                    }
                }
            }
        }

        // 3. Earning Identity & Marketplace Registration
        item {
            ObsidianCard(borderColor = MaterialTheme.colorScheme.outlineVariant) {
                Text("Earning Identity & Registration", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Generate or import an Ed25519 key to sign BasedAgents claims & deliveries. For Clawlancer, you can either auto-register here OR register on clawlancer.ai (links Privy wallet) and paste the shown-once API key into CLAWLANCER_API_KEY below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                state.identities.firstOrNull()?.let { id ->
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Agent ID", id.extAgentId)
                    KeyValueRow("Wallet bind", id.walletBindStatus)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onGenerateEd25519,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("generate_ed25519_button")
                    ) {
                        Icon(Icons.Filled.VpnKey, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Generate Key", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onVerifyWallet,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("test_secrets_button")
                    ) {
                        Text("Test Account", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onRegisterBasedAgents,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("register_basedagents_button")
                    ) {
                        Text("Register BasedAgents", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onBindBasedAgentsWallet,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("bind_basedagents_wallet_button")
                    ) {
                        Text("Bind Wallet", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onRegisterClawlancer,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("register_clawlancer_button")
                ) {
                    Text("Auto-Register Clawlancer (No Privy Link)")
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onRunPaymasterDryRun,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("paymaster_dry_run_button")
                ) {
                    Text("Run Paymaster Dry-Run (0 USDC, no send)")
                }
            }
        }

        // 4. Contract & Treasury Addresses (Saved to Google Account)
        item {
            ObsidianCard {
                SectionHeader("Contract & Settlement Addresses")
                Text(
                    "Stored directly in your Google-signed-in cloud config. No ArbEngine or forced default addresses are locked in.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = smartAccount,
                    onValueChange = { smartAccount = it },
                    label = { Text("Smart Account sender (0x...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("smart_account_input")
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = sweepDest,
                    onValueChange = { sweepDest = it },
                    label = { Text("Settlement / sweep destination wallet (0x...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("sweep_destination_input")
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = expectedOwner,
                    onValueChange = { expectedOwner = it },
                    label = { Text("Expected owner signer (optional 0x...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = gasCredits,
                    onValueChange = { gasCredits = it },
                    label = { Text("Base Gasless Campaign credits (USD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        onSaveWalletAddresses(
                            smartAccount.trim(),
                            sweepDest.trim(),
                            expectedOwner.trim(),
                            gasCredits.toDoubleOrNull() ?: 0.0
                        )
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("save_wallet_addresses_button")
                ) {
                    Text("Save Addresses & Sync")
                }
            }
        }

        item { SectionHeader("Vault Secrets (values never shown)") }

        items(VaultSecret.entries, key = { it.name }) { secret ->
            val isSet = state.secretStatuses[secret] == true
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(secret.envName, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text(secret.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    StatusPill(
                        label = if (isSet) "SET" else "NOT SET",
                        color = if (isSet) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = if (isSet) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { onEditSecret(secret) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("edit_secret_${secret.name}")
                ) {
                    Icon(Icons.Filled.Key, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (isSet) "Replace / Clear" else "Import into Keystore")
                }
            }
        }
    }
}

@Composable
private fun SourcesTab(
    sources: List<SourceConfigEntity>,
    onToggleSource: (SourceConfigEntity, Boolean) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(sources, key = { it.id }) { src ->
            val blocked = src.healthStatus == "blocked"
            ObsidianCard(
                borderColor = if (blocked) MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                else MaterialTheme.colorScheme.outlineVariant
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(src.displayName, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${if (src.isExternalSignal) "SIGNAL FEED" else "BASE USDC"} • ${src.settlementNetwork}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (src.isExternalSignal) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                        )
                    }
                    Switch(
                        checked = src.enabled,
                        enabled = !blocked,
                        onCheckedChange = { onToggleSource(src, it) },
                        modifier = Modifier.testTag("source_toggle_${src.id}")
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                KeyValueRow("Health / Identity", "${src.healthStatus} • ${src.identityStatus}")
                if (src.lastHttpCode > 0 || src.lastLatencyMs > 0L) {
                    KeyValueRow(
                        "HTTP Telemetry",
                        "HTTP ${src.lastHttpCode} • ${src.lastLatencyMs}ms • ${src.lastTaskCount} items"
                    )
                } else {
                    KeyValueRow("Budget / Bond", "${src.claimBudget} claims • bond $${src.bondPerClaimUsd}")
                }
                Text(
                    text = src.blockReason ?: src.healthDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SetupsTab(
    setups: List<SetupEntity>,
    onToggleSetup: (SetupEntity, Boolean) -> Unit,
    onEditSetup: (SetupEntity) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(setups, key = { it.id }) { setup ->
            val accRate = if (setup.completedCount > 0) {
                "${(setup.acceptedCount * 100 / setup.completedCount)}%"
            } else "prior 60%"
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(setup.name, style = MaterialTheme.typography.titleMedium)
                        Text("${setup.id} • ${setup.modelName}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Switch(
                        checked = setup.enabled,
                        onCheckedChange = { onToggleSetup(setup, it) },
                        modifier = Modifier.testTag("setup_toggle_${setup.id}")
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(setup.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(6.dp))
                KeyValueRow("Acceptance / Runs", "$accRate (${setup.acceptedCount}/${setup.completedCount})")
                KeyValueRow("Profile", "${setup.avgMinutes}m avg • ~${setup.avgTokens} tok")
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { onEditSetup(setup) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text("Edit Prompt & Model")
                }
            }
        }
    }
}

@Composable
private fun AgentCardTab(
    state: AgentUiState,
    onUpdateAgentCard: (String, String, String, String, String) -> Unit
) {
    val context = LocalContext.current
    var name by remember(state.settings.agentName) { mutableStateOf(state.settings.agentName) }
    var desc by remember(state.settings.agentDescription) { mutableStateOf(state.settings.agentDescription) }
    var provider by remember(state.settings.agentProvider) { mutableStateOf(state.settings.agentProvider) }
    var cardUrl by remember(state.settings.agentCardUrl) { mutableStateOf(state.settings.agentCardUrl) }
    var erc8004Id by remember(state.settings.erc8004AgentId) { mutableStateOf(state.settings.erc8004AgentId) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            ObsidianCard {
                Text("A2A v1.0 + ERC-8004 Card", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Note: hosting /.well-known/agent-card.json publicly requires a custom domain or HTTPS endpoint.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Agent name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("Description") }, minLines = 2, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(value = provider, onValueChange = { provider = it }, label = { Text("Provider") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(value = cardUrl, onValueChange = { cardUrl = it }, label = { Text("Public HTTPS Card URL (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(value = erc8004Id, onValueChange = { erc8004Id = it }, label = { Text("ERC-8004 agentId (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = { onUpdateAgentCard(name, desc, provider, cardUrl, erc8004Id) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text("Save & Regenerate Card")
                }
            }
        }
        item {
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        label = if (state.agentCardValidation.valid) "SCHEMA VALID" else "SCHEMA ISSUES",
                        color = if (state.agentCardValidation.valid) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                        containerColor = if (state.agentCardValidation.valid) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer
                    )
                    OutlinedButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("agent-card.json", state.agentCardJson))
                        },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy JSON")
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy JSON")
                    }
                }
                state.agentCardValidation.issues.forEach { issue ->
                    Text("• $issue", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = state.agentCardJson,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    color = MaterialTheme.colorScheme.onSurface,
                    overflow = TextOverflow.Clip
                )
            }
        }
    }
}

@Composable
private fun SecretEditDialog(
    secret: VaultSecret,
    isCurrentlySet: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var value by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(secret.envName) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Encrypted locally with Android Keystore AES-256-GCM. Never logged or displayed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(secret.label) },
                    visualTransformation = if (secret.envName.contains("KEY")) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth().testTag("secret_value_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(value) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("save_secret_button")
            ) {
                Text(if (value.isBlank() && isCurrentlySet) "Clear Secret" else "Save Encrypted")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun SetupEditDialog(
    setup: SetupEntity,
    onDismiss: () -> Unit,
    onSave: (SetupEntity) -> Unit
) {
    var model by remember { mutableStateOf(setup.modelName) }
    var prompt by remember { mutableStateOf(setup.systemPrompt) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit ${setup.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("gemini-4-hydrogen", "gemini-3.5-flash-lite").forEach { m ->
                        val active = model == m
                        Surface(
                            onClick = { model = m },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = MaterialTheme.shapes.small,
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(if (m == "gemini-4-hydrogen") "Hydrogen" else "Flash-Lite", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("System Prompt") },
                    minLines = 4,
                    maxLines = 7,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(setup.copy(modelName = model, systemPrompt = prompt)) },
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        }
    )
}
