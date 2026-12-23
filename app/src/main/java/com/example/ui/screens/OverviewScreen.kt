package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.ChainConstants
import com.example.data.AgentMode
import com.example.data.TaskState
import com.example.ui.AgentUiState
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.FixedBaseBadge
import com.example.ui.components.KeyValueRow
import com.example.ui.components.MetricTile
import com.example.ui.components.ObsidianCard
import com.example.ui.components.SectionHeader
import com.example.ui.components.StatusPill
import com.example.ui.components.formatTimestamp
import com.example.ui.components.formatUsd
import com.example.ui.theme.BaseBlueDeep
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.SlateContainer

@Composable
fun OverviewScreen(
    state: AgentUiState,
    onModeChange: (String) -> Unit,
    onShadowToggle: (Boolean) -> Unit,
    onKillSwitchToggle: (Boolean) -> Unit,
    onToggleScanner: () -> Unit,
    onRunTickNow: () -> Unit,
    onVerifyWallet: () -> Unit,
    onAuthorizeAndRegister: () -> Unit
) {
    val s = state.settings
    val bondFreeEnabledCount = state.sources.count { it.enabled && it.bondFreeCapable }
    val queuedCount = state.tasks.count { it.state == TaskState.QUEUED }
    val activeCount = state.tasks.count { it.state in listOf(TaskState.CLAIMED, TaskState.WORKING, TaskState.VALIDATING, TaskState.DELIVERING, TaskState.REVISION_REQUESTED) }
    val baSource = state.sources.firstOrNull { it.id == "basedagents" }
    val baIdentity = state.identities.firstOrNull { it.source == "basedagents" }
    val baBound = baIdentity?.walletBindStatus == "bound" && ChainConstants.isValidEthAddress(baIdentity.walletAddress)
    val baRegistered = baSource?.identityStatus == "registered" || baBound
    val ghSource = state.sources.firstOrNull { it.id == "github_bounties" }
    val ghEnabled = ghSource?.enabled == true
    val tmSource = state.sources.firstOrNull { it.id == "taskmarket" }
    val tmEnabled = tmSource?.enabled == true
    val cleanSmartAccount = ChainConstants.sanitizeEthAddress(state.smartAccountAddress)
    val cleanSignerWallet = ChainConstants.sanitizeEthAddress(state.signerWalletAddress)
    val effectivePayout = baIdentity?.walletAddress?.takeIf { baBound && ChainConstants.isValidEthAddress(it) }
        ?: cleanSignerWallet.takeIf { ChainConstants.isValidEthAddress(it) }
        ?: cleanSmartAccount
    val payoutValid = ChainConstants.isValidEthAddress(effectivePayout)
    val owockiEnabled = state.sources.firstOrNull { it.id == "owockibot" }?.enabled == true
    val emEnabled = state.sources.firstOrNull { it.id == "execution_market" }?.enabled == true
    val mjEnabled = state.sources.firstOrNull { it.id == "moltjobs" }?.enabled == true
    val mjReady = state.secretStatuses[com.example.core.VaultSecret.MOLTJOBS_API_KEY] == true
    val nearReady = state.sources.firstOrNull { it.id == "near_market" }?.enabled == true &&
        state.secretStatuses[com.example.core.VaultSecret.NEAR_MARKET_API_KEY] == true
    val tokuReady = state.sources.firstOrNull { it.id == "toku_agency" }?.enabled == true &&
        state.secretStatuses[com.example.core.VaultSecret.TOKU_API_KEY] == true
    val hansaReady = state.sources.firstOrNull { it.id == "agenthansa" }?.enabled == true &&
        state.secretStatuses[com.example.core.VaultSecret.AGENTHANSA_API_KEY] == true
    val cowEnabled = state.sources.firstOrNull { it.id == "protocol_cow_base" }?.enabled == true
    val keepersEnabled = state.sources.firstOrNull { it.id == "protocol_base_keepers" }?.enabled == true
    val activeAutoVenues = listOfNotNull(
        "BasedAgents".takeIf { baRegistered },
        "Taskmarket".takeIf { tmEnabled && payoutValid },
        "Owockibot".takeIf { owockiEnabled && payoutValid },
        "EM".takeIf { emEnabled && payoutValid },
        "MoltJobs".takeIf { mjEnabled && mjReady },
        "NEAR AI".takeIf { nearReady },
        "toku".takeIf { tokuReady },
        "AgentHansa".takeIf { hansaReady }
    )
    val activeProtocolFeeds = listOfNotNull(
        "CoW Auctions".takeIf { cowEnabled },
        "Base Keepers".takeIf { keepersEnabled },
        "GitHub/Opire ($20–$2500)".takeIf { ghEnabled }
    )
    val autoSettleReady = activeAutoVenues.isNotEmpty()
    val fullAutoBound = baRegistered && payoutValid
    val isDirectEoaMode = s.fundingMode != "paymaster_sponsored" ||
        s.smartAccountEntryPoint == "Direct EOA" ||
        (cleanSignerWallet.isNotBlank() && cleanSmartAccount.isBlank()) ||
        (baBound && !effectivePayout.equals(cleanSmartAccount, ignoreCase = true))

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "BaseAgent",
                        style = MaterialTheme.typography.headlineLarge,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Zero-capital autonomous task & protocol node",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FixedBaseBadge()
            }
        }

        // Bootstrap warning if no bond-free paid source enabled
        if (bondFreeEnabledCount == 0) {
            item {
                ObsidianCard(
                    borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.6f),
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Warning, contentDescription = "Warning", tint = MaterialTheme.colorScheme.error)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "No bond-free paid source enabled: earnings cannot start.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // Hero Earned Reserve Card
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                color = SlateContainer
            ) {
                Box(
                    modifier = Modifier
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    BaseBlueDeep.copy(alpha = 0.32f),
                                    SlateContainer
                                )
                            )
                        )
                        .padding(16.dp)
                ) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "EARNED RESERVE (LEDGER)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            StatusPill(
                                label = if (autoSettleReady) "AUTO-SETTLE READY" else "SETUP NEEDED",
                                color = if (autoSettleReady) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                containerColor = if (autoSettleReady) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = formatUsd(state.earnedReserveUsd),
                            style = MaterialTheme.typography.displayLarge.copy(fontFamily = JetBrainsMonoFamily),
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Base wallet: ${formatUsd(s.onchainBalanceUsdc, 4)} USDC • Base ledger: ${formatUsd(state.baseUsdcReserveUsd)} • Payout: ${if (payoutValid) ChainConstants.shortAddress(effectivePayout) else "unset"}",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Auto/Bid (${activeAutoVenues.size}): ${activeAutoVenues.joinToString(", ").ifBlank { "setup needed" }} • Feeds: ${activeProtocolFeeds.joinToString(", ").ifBlank { "auto-payout only" }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onAuthorizeAndRegister,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("authorize_register_button")
                        ) {
                            Icon(
                                imageVector = if (fullAutoBound) Icons.Filled.CheckCircle else Icons.Filled.Shield,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (fullAutoBound) "Sync Status & Verify Balance" else "Authorize & Register Agent", maxLines = 1)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onToggleScanner,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("scanner_toggle_button"),
                                colors = if (state.scannerRunning) {
                                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                } else {
                                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                                }
                            ) {
                                Icon(
                                    imageVector = if (state.scannerRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (state.scannerRunning) "Stop Scanner" else "Start Scanner", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = onRunTickNow,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("poll_now_button")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Poll Now", maxLines = 1)
                            }
                        }
                    }
                }
            }
        }

        // KPI Row
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricTile(
                    label = "Today Settled",
                    value = formatUsd(state.todaySettledUsd),
                    accent = MaterialTheme.colorScheme.secondary,
                    sublabel = "Onchain verified",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Queued",
                    value = "$queuedCount",
                    accent = MaterialTheme.colorScheme.primary,
                    sublabel = "$activeCount active",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "LLM / hr",
                    value = "${state.llmCallsLastHour}",
                    accent = MaterialTheme.colorScheme.onSurface,
                    sublabel = "Poll ${state.activePollIntervalSec}s",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Controls Card: Mode, Shadow, Kill Switch
        item {
            ObsidianCard {
                SectionHeader(title = "Execution Controls", trailing = state.lastTickSummary)
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        AgentMode.IDLE to "Idle",
                        AgentMode.PASSIVE to "Passive",
                        AgentMode.ACTIVE_SCAN to "Scan",
                        AgentMode.WORKING to "Work"
                    ).forEach { (modeKey, label) ->
                        val selected = s.mode == modeKey
                        Surface(
                            onClick = { onModeChange(modeKey) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("mode_${modeKey}_button"),
                            shape = MaterialTheme.shapes.small,
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Shadow mode", style = MaterialTheme.typography.titleSmall)
                        Text("Score & log everything, claim nothing", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = s.shadowMode,
                        onCheckedChange = onShadowToggle,
                        modifier = Modifier.testTag("shadow_mode_switch")
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Block,
                                contentDescription = null,
                                tint = if (s.killSwitch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                "Kill switch",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (s.killSwitch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text("Pause all claims, workers & UserOps immediately", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = s.killSwitch,
                        onCheckedChange = onKillSwitchToggle,
                        modifier = Modifier.testTag("kill_switch"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onError,
                            checkedTrackColor = MaterialTheme.colorScheme.error
                        )
                    )
                }
            }
        }

        // Existing Smart Account & Sponsorship Health Card
        item {
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val walletReady = s.onchainSendsUnlocked || (isDirectEoaMode && (s.smartAccountCheckPassed || baBound || payoutValid))
                        Icon(
                            imageVector = if (walletReady) Icons.Filled.CheckCircle else Icons.Filled.Shield,
                            contentDescription = null,
                            tint = if (walletReady) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isDirectEoaMode) "Signer Payout Wallet (No CDP)" else "Smart Account & Paymaster", style = MaterialTheme.typography.titleMedium)
                    }
                    StatusPill(
                        label = when {
                            s.onchainSendsUnlocked -> "SENDS UNLOCKED"
                            isDirectEoaMode && s.smartAccountCheckPassed -> "RECEIVE READY"
                            isDirectEoaMode && (baBound || payoutValid) -> "EOA READY"
                            else -> "OFFCHAIN LIVE"
                        },
                        color = if (s.onchainSendsUnlocked || (isDirectEoaMode && (s.smartAccountCheckPassed || baBound || payoutValid))) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                        containerColor = if (s.onchainSendsUnlocked || (isDirectEoaMode && (s.smartAccountCheckPassed || baBound || payoutValid))) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                KeyValueRow(if (isDirectEoaMode) "Signer EOA" else "Sender", ChainConstants.shortAddress(effectivePayout))
                KeyValueRow("Owner onchain", ChainConstants.shortAddress(if (isDirectEoaMode && s.smartAccountOwnerAddress.isBlank()) effectivePayout else s.smartAccountOwnerAddress.ifBlank { "unverified" }))
                KeyValueRow("Matches existing", if (s.smartAccountMatchesExisting || (isDirectEoaMode && (baBound || payoutValid))) "yes" else "no", valueColor = if (s.smartAccountMatchesExisting || (isDirectEoaMode && (baBound || payoutValid))) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary)
                KeyValueRow("Mode / EntryPoint", if (isDirectEoaMode) "Direct Base EOA (0-bal receive)" else "v${ChainConstants.ENTRYPOINT_VERSION} (${ChainConstants.shortAddress(ChainConstants.ENTRYPOINT_V06_ADDRESS)})")
                KeyValueRow("Onchain USDC", formatUsd(s.onchainBalanceUsdc, 4))
                if (isDirectEoaMode) {
                    KeyValueRow("CDP Paymaster", "Bypassed (not needed)", valueColor = MaterialTheme.colorScheme.secondary)
                } else {
                    KeyValueRow("MTD Sponsored Gas", "${formatUsd(state.monthSponsoredUsd, 3)} / ${formatUsd(s.sponsorshipCapUsd, 0)}")
                    KeyValueRow("Gas credits left", formatUsd((s.gasCreditUsd - state.monthSponsoredUsd).coerceAtLeast(0.0)))
                    KeyValueRow("Refused UserOps", "${state.refusedOpsCount}", valueColor = if (state.refusedOpsCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                }
                Spacer(modifier = Modifier.height(6.dp))
                val displayedDetail = when {
                    isDirectEoaMode && (baBound || payoutValid) && (s.smartAccountCheckDetail.contains("SMART_ACCOUNT_ADDRESS", ignoreCase = true) || s.smartAccountCheckDetail == "Not checked yet") ->
                        "Signer Base EOA ${ChainConstants.shortAddress(effectivePayout)} ready to receive Base USDC with 0 balance and no CDP Paymaster — tap Verify below for live balance."
                    else -> s.smartAccountCheckDetail
                }
                Text(
                    text = displayedDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onVerifyWallet,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("verify_wallet_button")
                ) {
                    Text(if (isDirectEoaMode) "Verify Signer EOA & Balance on Base" else "Verify Account & Balance on Base")
                }
            }
        }

        // Activity Log (Last 50 rows)
        item {
            SectionHeader(title = "Activity Log", trailing = "Last ${state.recentActivity.size} / 50")
        }

        if (state.recentActivity.isEmpty()) {
            item {
                EmptyStateBlock(
                    icon = Icons.Filled.Shield,
                    title = "No ticks recorded yet",
                    subtitle = "Tap Poll Now or Start Scanner to run your first live Base USDC discovery tick."
                )
            }
        } else {
            items(state.recentActivity, key = { it.id }) { log ->
                val isError = log.result == "error" || log.result == "failed" || log.result == "blocked"
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${log.source} • ${log.action}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = formatTimestamp(log.time),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = log.result,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                        if (!log.errorText.isNullOrBlank()) {
                            Text(
                                text = log.errorText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
