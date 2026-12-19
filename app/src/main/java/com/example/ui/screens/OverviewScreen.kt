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
    onVerifyWallet: () -> Unit
) {
    val s = state.settings
    val inBootstrap = state.earnedReserveUsd < s.bootstrapTargetUsd
    val bootstrapProgress = (state.earnedReserveUsd / s.bootstrapTargetUsd.coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f)
    val bondFreeEnabledCount = state.sources.count { it.enabled && it.bondFreeCapable }
    val queuedCount = state.tasks.count { it.state == TaskState.QUEUED }
    val activeCount = state.tasks.count { it.state in listOf(TaskState.CLAIMED, TaskState.WORKING, TaskState.VALIDATING, TaskState.REVISION_REQUESTED) }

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
                        text = "Zero-capital autonomous task node",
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
                                label = if (inBootstrap) "BOOTSTRAP • $0 UPFRONT" else "FUNDED RESERVE",
                                color = if (inBootstrap) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
                                containerColor = if (inBootstrap) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "${formatUsd(state.earnedReserveUsd)} USDC",
                            style = MaterialTheme.typography.displayLarge.copy(fontFamily = JetBrainsMonoFamily),
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "1 USDC bond unlock at ${formatUsd(s.bootstrapTargetUsd)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${(bootstrapProgress * 100).toInt()}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { bootstrapProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(50)),
                            color = if (inBootstrap) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary,
                            trackColor = MaterialTheme.colorScheme.outlineVariant
                        )
                        Spacer(modifier = Modifier.height(12.dp))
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
                    value = "${state.llmCallsLastHour}/${s.maxLlmCallsPerHour}",
                    accent = if (state.llmCallsLastHour >= s.maxLlmCallsPerHour) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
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
                        Icon(
                            imageVector = if (s.onchainSendsUnlocked) Icons.Filled.CheckCircle else Icons.Filled.Shield,
                            contentDescription = null,
                            tint = if (s.onchainSendsUnlocked) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Smart Account & Paymaster", style = MaterialTheme.typography.titleMedium)
                    }
                    StatusPill(
                        label = if (s.onchainSendsUnlocked) "SENDS UNLOCKED" else "OFFCHAIN LIVE",
                        color = if (s.onchainSendsUnlocked) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                        containerColor = if (s.onchainSendsUnlocked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                KeyValueRow("Sender", ChainConstants.shortAddress(state.smartAccountAddress))
                KeyValueRow("Owner onchain", ChainConstants.shortAddress(s.smartAccountOwnerAddress.ifBlank { "unverified" }))
                KeyValueRow("Matches existing", if (s.smartAccountMatchesExisting) "yes" else "no", valueColor = if (s.smartAccountMatchesExisting) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary)
                KeyValueRow("EntryPoint", "v${ChainConstants.ENTRYPOINT_VERSION} (${ChainConstants.shortAddress(ChainConstants.ENTRYPOINT_V06_ADDRESS)})")
                KeyValueRow("Onchain USDC", formatUsd(s.onchainBalanceUsdc, 4))
                KeyValueRow("MTD Sponsored Gas", "${formatUsd(state.monthSponsoredUsd, 3)} / ${formatUsd(s.sponsorshipCapUsd, 0)}")
                KeyValueRow("Gas credits left", formatUsd((s.gasCreditUsd - state.monthSponsoredUsd).coerceAtLeast(0.0)))
                KeyValueRow("Refused UserOps", "${state.refusedOpsCount}", valueColor = if (state.refusedOpsCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = s.smartAccountCheckDetail,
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
                    Text("Verify Account & Balance on Base")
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
