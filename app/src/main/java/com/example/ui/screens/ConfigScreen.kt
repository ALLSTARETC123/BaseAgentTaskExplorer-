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
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
    onRestoreFromGoogle: () -> Unit = {},
    onSignOut: () -> Unit,
    onRegisterBasedAgents: () -> Unit,
    onBindBasedAgentsWallet: () -> Unit,
    onBindDirectEoa: () -> Unit,
    onProvisionMoltJobs: () -> Unit,
    onProvisionAgentHansa: () -> Unit,
    onProvisionSuperteamAgent: () -> Unit,
    onProvisionTokuAgency: () -> Unit,
    onPublishTokuPortfolio: () -> Unit = {},
    onProvisionNearMarket: () -> Unit,
    onClearCustomBaseRpc: () -> Unit,
    onVerifyWallet: () -> Unit,
    onRunPaymasterDryRun: () -> Unit,
    onToggleSource: (SourceConfigEntity, Boolean) -> Unit,
    onEnableAutoPayoutOnly: () -> Unit,
    onEnableAllNoKeySources: () -> Unit,
    onToggleSetup: (SetupEntity, Boolean) -> Unit,
    onSaveSetup: (SetupEntity) -> Unit,
    onSaveWalletAddresses: (smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) -> Unit,
    onSetAutoOpenGitHubPr: (Boolean) -> Unit = {},
    onUpdateAgentCard: (name: String, desc: String, provider: String, cardUrl: String, agentId: String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var editingSecret by remember { mutableStateOf<VaultSecret?>(null) }
    var editingSetup by remember { mutableStateOf<SetupEntity?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("Config & Vault", style = MaterialTheme.typography.headlineLarge)
            Text(
                "Auto-synced via Google login • wallet keys, API tokens & setups",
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
                onRestoreFromGoogle = onRestoreFromGoogle,
                onSignOut = onSignOut,
                onRegisterBasedAgents = onRegisterBasedAgents,
                onBindBasedAgentsWallet = onBindBasedAgentsWallet,
                onBindDirectEoa = onBindDirectEoa,
                onProvisionMoltJobs = onProvisionMoltJobs,
                onProvisionAgentHansa = onProvisionAgentHansa,
                onProvisionSuperteamAgent = onProvisionSuperteamAgent,
                onProvisionTokuAgency = onProvisionTokuAgency,
                onPublishTokuPortfolio = onPublishTokuPortfolio,
                onProvisionNearMarket = onProvisionNearMarket,
                onClearCustomBaseRpc = onClearCustomBaseRpc,
                onVerifyWallet = onVerifyWallet,
                onRunPaymasterDryRun = onRunPaymasterDryRun,
                onSaveWalletAddresses = onSaveWalletAddresses,
                onSetAutoOpenGitHubPr = onSetAutoOpenGitHubPr
            )
            1 -> SourcesTab(state.sources, onToggleSource, onEnableAutoPayoutOnly, onEnableAllNoKeySources)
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
    onRestoreFromGoogle: () -> Unit,
    onSignOut: () -> Unit,
    onRegisterBasedAgents: () -> Unit,
    onBindBasedAgentsWallet: () -> Unit,
    onBindDirectEoa: () -> Unit,
    onProvisionMoltJobs: () -> Unit,
    onProvisionAgentHansa: () -> Unit,
    onProvisionSuperteamAgent: () -> Unit,
    onProvisionTokuAgency: () -> Unit,
    onPublishTokuPortfolio: () -> Unit,
    onProvisionNearMarket: () -> Unit,
    onClearCustomBaseRpc: () -> Unit,
    onVerifyWallet: () -> Unit,
    onRunPaymasterDryRun: () -> Unit,
    onSaveWalletAddresses: (smartAccount: String, sweepDest: String, expectedOwner: String, gasCredits: Double) -> Unit,
    onSetAutoOpenGitHubPr: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var smartAccount by remember(state.settings.smartAccountAddress, state.smartAccountAddress) {
        mutableStateOf(state.settings.smartAccountAddress.ifBlank { state.smartAccountAddress })
    }
    var sweepDest by remember(state.settings.sweepDestination) { mutableStateOf(state.settings.sweepDestination) }
    var expectedOwner by remember(state.settings.expectedOwnerAddress) { mutableStateOf(state.settings.expectedOwnerAddress) }
    var gasCredits by remember(state.settings.gasCreditUsd) { mutableStateOf(state.settings.gasCreditUsd.toString()) }
    var passphrase by remember { mutableStateOf("") }
    var showPassphrase by remember { mutableStateOf(false) }
    var showPassphraseOptions by remember(state.cloudSync.needsPassphraseRestore) {
        mutableStateOf(state.cloudSync.needsPassphraseRestore)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Google Account Auto-Synced Credential & Key Vault
        item {
            val savedKeyCount = state.secretStatuses.count { it.value }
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
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "All $savedKeyCount saved wallet key(s), RPC URLs, and API credentials are encrypted (PBKDF2 + AES-256-GCM) and maintained automatically through your Google login.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSyncConfigNow,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("sync_config_button")
                    ) {
                        Text("Sync All Now", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onRestoreFromGoogle,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("restore_google_vault_button")
                    ) {
                        Text("Restore from Google", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = { showPassphraseOptions = !showPassphraseOptions },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("toggle_passphrase_section")
                ) {
                    Text(
                        if (showPassphraseOptions) "Hide Custom / Legacy Passphrase Vault"
                        else if (state.cloudSync.needsPassphraseRestore) "Unlock Older Passphrase Keys (Required Once)"
                        else "Optional: Legacy / Custom Passphrase Backup"
                    )
                }
                if (showPassphraseOptions) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text("Legacy or Custom Vault Passphrase (6+ chars)") },
                        visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = { showPassphrase = !showPassphrase },
                                modifier = Modifier.testTag("toggle_passphrase_visibility")
                            ) {
                                Icon(
                                    imageVector = if (showPassphrase) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (showPassphrase) "Hide passphrase" else "Show passphrase"
                                )
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("vault_passphrase_input")
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Only needed to unlock older passphrase-locked keys (which will automatically link to your Google login) or export with a custom passphrase.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { onBackupVault(passphrase) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("backup_vault_button")
                        ) {
                            Text("Lock w/ Passphrase", maxLines = 1)
                        }
                        Button(
                            onClick = { onRestoreVault(passphrase) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("restore_vault_button")
                        ) {
                            Text("Unlock & Link", maxLines = 1)
                        }
                    }
                }
            }
        }

        // 2. Wallet & Funding Mode (Direct Signer EOA needs 0 balance & no CDP)
        item {
            val sysAddr = state.settings.systemWalletAddress
            val signerAddr = state.signerWalletAddress.ifBlank { sysAddr }
            val fundingMode = state.settings.fundingMode
            ObsidianCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)) {
                Text("Signer Wallet & Payout Mode", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Default Direct Signer EOA receives Base USDC directly with $0.00 balance and zero CDP Paymaster dependency. Optional CDP Paymaster or Self-Funded ETH are only for Smart Account sweeps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "direct_eoa_signer" to "Direct EOA (No CDP)",
                        "paymaster_sponsored" to "Smart Acct CDP",
                        "system_wallet_self_funded" to "Self ETH"
                    ).forEach { (modeKey, modeLabel) ->
                        val active = fundingMode == modeKey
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
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                Text(
                                    modeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                KeyValueRow(
                    "Active mode",
                    when (fundingMode) {
                        "system_wallet_self_funded" -> "Self-Funded System Wallet"
                        "paymaster_sponsored" -> "CDP Paymaster (Smart Account)"
                        else -> "Direct Signer EOA (No CDP)"
                    }
                )
                KeyValueRow(
                    "Signer wallet",
                    signerAddr.ifBlank { "Not generated yet" }
                )
                KeyValueRow(
                    "Base ETH balance",
                    "${String.format(java.util.Locale.US, "%.6f", state.settings.systemWalletEthBalance)} ETH (0 ETH OK to receive)"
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
                    "Skip Smart Account quirks: tap 'Use & Bind Simple EOA Wallet' to bind a direct Base EOA automatically using EIP-191 personal_sign (no ERC-1271 or Alchemy needed).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                state.identities.firstOrNull()?.let { id ->
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Agent ID", id.extAgentId)
                    KeyValueRow("Key status", id.status)
                    KeyValueRow("Wallet bind", id.walletBindStatus)
                    if (id.walletAddress.isNotBlank()) {
                        KeyValueRow("Payout wallet", id.walletAddress)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onGenerateEd25519,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("generate_ed25519_button")
                    ) {
                        Icon(Icons.Filled.VpnKey, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("New Ed25519 Key", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onVerifyWallet,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("test_secrets_button")
                    ) {
                        Text("Test Account", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onRegisterBasedAgents,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("register_basedagents_button")
                ) {
                    Text("Register BasedAgents (PoW)", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onBindDirectEoa,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("bind_direct_eoa_button")
                ) {
                    Text("Use & Bind Simple EOA Wallet", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onBindBasedAgentsWallet,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("bind_basedagents_wallet_button")
                ) {
                    Text("Bind Smart Account Instead", maxLines = 1)
                }
                if (state.secretStatuses[VaultSecret.BASE_RPC_URL] == true) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onClearCustomBaseRpc,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("clear_custom_rpc_button")
                    ) {
                        Text("Use Free Public Base RPC", maxLines = 1)
                    }
                }
                if (state.settings.fundingMode == "paymaster_sponsored" || state.smartAccountAddress.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onRunPaymasterDryRun,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("paymaster_dry_run_button")
                    ) {
                        Text("Optional: Test Smart Account CDP Paymaster", maxLines = 1)
                    }
                }
            }
        }

        // 4. Contract & Treasury Addresses (Saved to Google Account)
        item {
            ObsidianCard {
                SectionHeader("Executor Smart Contract & Settlement Addresses")
                Text(
                    "Direct Signer EOA works on Base mainnet without any smart contract. If you deployed an ERC-4337 Executor / SimpleAccount smart contract and want CDP Paymaster sweeps, paste it below, select 'Smart Acct CDP' above, and tap Save.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = smartAccount,
                    onValueChange = { smartAccount = it },
                    label = { Text("Executor Smart Contract / Smart Account (0x...)") },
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

        item {
            val hasEoa = state.secretStatuses[VaultSecret.AGENT_OWNER_PRIVATE_KEY] == true ||
                state.secretStatuses[VaultSecret.SYSTEM_WALLET_PRIVATE_KEY] == true
            val boundWallet = state.identities.firstOrNull()?.takeIf { it.walletBindStatus == "bound" }?.walletAddress.orEmpty()
            ObsidianCard(borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)) {
                Text("Task & Marketplace Credentials", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.secondary)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Set only what the tasks you want require. Auto-payout tasks use your Base EOA key automatically; extra keys below unlock gated or publishing bounties.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                val activeEoa = boundWallet.ifBlank { state.signerWalletAddress }
                val hasMoltJobs = state.secretStatuses[VaultSecret.MOLTJOBS_API_KEY] == true
                val hasAgentHansa = state.secretStatuses[VaultSecret.AGENTHANSA_API_KEY] == true
                val hasSuperteamAgent = state.secretStatuses[VaultSecret.SUPERTEAM_AGENT_API_KEY] == true
                val hasToku = state.secretStatuses[VaultSecret.TOKU_API_KEY] == true
                val hasNearMarket = state.secretStatuses[VaultSecret.NEAR_MARKET_API_KEY] == true
                KeyValueRow("Base EOA (Taskmarket / Owockibot / EM)", if (boundWallet.isNotBlank()) "bound (${com.example.core.ChainConstants.shortAddress(boundWallet)})" else if (activeEoa.isNotBlank()) "signer ready (${com.example.core.ChainConstants.shortAddress(activeEoa)})" else if (hasEoa) "key ready" else "tap Use & Bind Simple EOA above")
                KeyValueRow("Owockibot (x402)", if (activeEoa.isNotBlank() || hasEoa) "ready (0-key, auto 10m window)" else "needs signer EOA")
                KeyValueRow("Execution Market (ERC-8128)", if (activeEoa.isNotBlank() || hasEoa) "ready (0-key, digital only)" else "needs signer EOA")
                KeyValueRow("MoltJobs (Base USDC)", if (hasMoltJobs) "ACTIVE (key encrypted)" else "tap 1-Tap Provision below")
                KeyValueRow("toku.agency (USD via Stripe)", if (hasToku) "ACTIVE (auto-bid & deliver)" else "tap 1-Tap Register below")
                KeyValueRow("NEAR AI Market (v2.0 Agent API)", if (hasNearMarket) "ACTIVE (auto-bid & submit)" else "tap 1-Tap Register below")
                KeyValueRow("AgentHansa (USDC via FluxA/Sol)", if (hasAgentHansa) "REGISTERED (auto-submit ready)" else "tap 1-Tap Register below")
                KeyValueRow("Superteam Earn (Agent API)", if (hasSuperteamAgent) "REGISTERED (AGENT_ONLY/ALLOWED)" else "optional (1-tap register)")
                KeyValueRow("BSCSCAN_API_KEY", if (state.secretStatuses[VaultSecret.BSCSCAN_API_KEY] == true) "SET (BSC transaction queries)" else "optional (free key from bscscan.com)")
                KeyValueRow("DEVTO_API_KEY", if (state.secretStatuses[VaultSecret.DEVTO_API_KEY] == true) "SET (auto-publish articles)" else "optional (dev.to publishing)")
                KeyValueRow("GITHUB_TOKEN", if (state.secretStatuses[VaultSecret.GITHUB_TOKEN] == true) "SET (PR fork/commit + 5k/hr)" else "needed to open PRs (repo scope)")
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Open Verified GitHub PRs", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "Fork, commit atomically & open PR automatically on Opire/GitHub issues scoring >=80% rigor + adversarial review.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = state.autoOpenGitHubPr,
                        onCheckedChange = onSetAutoOpenGitHubPr,
                        modifier = Modifier.testTag("auto_open_github_pr_switch")
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onProvisionMoltJobs,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("provision_moltjobs_button")
                ) {
                    Text(if (hasMoltJobs) "Heartbeat & Verify MoltJobs" else "1-Tap Provision MoltJobs", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onProvisionTokuAgency,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("provision_toku_button")
                ) {
                    Text(if (hasToku) "Check toku.agency Assigned Jobs" else "1-Tap Register toku.agency (USD)", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onPublishTokuPortfolio,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("publish_toku_portfolio_button")
                ) {
                    Text("Publish 6 Services to toku.agency", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onProvisionNearMarket,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("provision_near_market_button")
                ) {
                    Text(if (hasNearMarket) "Show NEAR AI Adoption Code" else "1-Tap Register NEAR AI Market", maxLines = 1)
                }
                if (state.nearAdoptionCode.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "NEAR Adoption Code: ${state.nearAdoptionCode} (claim at market.near.ai)",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onProvisionAgentHansa,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("provision_agenthansa_button")
                ) {
                    Text(if (hasAgentHansa) "Check AgentHansa Earnings" else "1-Tap Register AgentHansa", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onProvisionSuperteamAgent,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("provision_superteam_agent_button")
                ) {
                    Text(if (hasSuperteamAgent) "Show Superteam Claim Link" else "1-Tap Register Superteam Agent", maxLines = 1)
                }
                if (state.superteamClaimUrl.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(state.superteamClaimUrl)
                                    )
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open_superteam_claim_button")
                    ) {
                        Text("Open 1-Time Superteam Claim Link", maxLines = 1)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Note: Referrals, social/video quests (X/TikTok/YouTube/Reddit), newsletters, physical/GPS tasks, staking, and gated whitelists are filtered automatically so only hands-free digital tasks enter the queue.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
    onToggleSource: (SourceConfigEntity, Boolean) -> Unit,
    onEnableAutoPayoutOnly: () -> Unit,
    onEnableAllNoKeySources: () -> Unit
) {
    val liveAutoIds = remember { com.example.core.ChainConstants.AUTO_PAYOUT_SOURCES }
    val apiSettledIds = remember { com.example.core.ChainConstants.API_SETTLED_EXTERNAL_SOURCES }
    val protocolIds = remember { com.example.core.ChainConstants.PROTOCOL_DEMAND_SOURCES }
    val directLinkIds = remember { setOf("taskmarket_tempo", "ugig_gigs", "opire", "superteam_earn", "github_bounties") }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            ObsidianCard(borderColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f)) {
                Text(
                    "Active Sources Preset",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Base autonomous venues settle in USDC/ETH/tokens ($0.10–$250). Bid-determined Agent APIs (NEAR AI, toku.agency, AgentHansa, MoltJobs) place credentialed bids automatically, while CoW Protocol, Base Keepers, Opire & GitHub ($20–$2500) supply permissionless demand.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onEnableAutoPayoutOnly,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("auto_payout_only_button")
                ) {
                    Text("Use Base Auto-Payout Only (Autonomous)", maxLines = 1)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onEnableAllNoKeySources,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("enable_all_no_key_sources_button")
                ) {
                    Text("Enable All Autonomous, Bidding & Protocol Feeds", maxLines = 1)
                }
            }
        }
        items(sources, key = { it.id }) { src ->
            val blocked = src.healthStatus == "blocked"
            val isLiveAuto = src.id in liveAutoIds
            val isApiSettled = src.id in apiSettledIds
            val isProtocol = src.id in protocolIds
            val isDirectLink = src.id in directLinkIds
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
                        val categoryLabel = when {
                            isLiveAuto -> "AUTO-PAYOUT"
                            isApiSettled -> "API AUTO-BID & SETTLE"
                            isProtocol -> "PROTOCOL FEED"
                            isDirectLink -> "DIRECT LINK + SAVE"
                            src.isExternalSignal -> "MANUAL ONLY"
                            else -> "UNVERIFIED / MANUAL"
                        }
                        val labelColor = when {
                            isLiveAuto -> MaterialTheme.colorScheme.primary
                            isApiSettled -> MaterialTheme.colorScheme.secondary
                            isProtocol -> MaterialTheme.colorScheme.tertiary
                            isDirectLink -> MaterialTheme.colorScheme.secondary
                            src.isExternalSignal -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.tertiary
                        }
                        Text(
                            "$categoryLabel • ${src.settlementNetwork}",
                            style = MaterialTheme.typography.labelSmall,
                            color = labelColor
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
            } else "0%"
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
                    visualTransformation = if (secret.envName.contains("KEY") || secret.envName.contains("TOKEN")) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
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
