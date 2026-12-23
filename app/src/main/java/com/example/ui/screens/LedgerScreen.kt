package com.example.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.GasMeter
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.ChainConstants
import com.example.ui.AgentUiState
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.KeyValueRow
import com.example.ui.components.MetricTile
import com.example.ui.components.ObsidianCard
import com.example.ui.components.StatusPill
import com.example.ui.components.formatTimestamp
import com.example.ui.components.formatUsd

@Composable
fun LedgerScreen(
    state: AgentUiState,
    onCheckSweepGuardrail: () -> Unit,
    onExecuteLiveSweep: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val totalIn = remember(state.payments) {
        state.payments.filter { it.direction == "in" && it.status == "settled" }.sumOf { it.amountUsd }
    }
    val totalOut = remember(state.payments) {
        state.payments.filter { it.direction == "out" && it.purpose != "sweep" }.sumOf { it.amountUsd }
    }
    val totalGasBilled = remember(state.userOps) {
        state.userOps.sumOf { it.sponsoredCostUsd }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("Ledger & Gas", style = MaterialTheme.typography.headlineLarge)
            Text(
                "Base USDC, ETH/multi-token & verified API payouts, purpose-tagged spend & gas",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricTile("Settled In", formatUsd(totalIn), MaterialTheme.colorScheme.secondary, modifier = Modifier.weight(1f))
                MetricTile("Spent Out", formatUsd(totalOut), MaterialTheme.colorScheme.tertiary, modifier = Modifier.weight(1f))
                MetricTile("Gas ×1.07", formatUsd(totalGasBilled, 3), MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Payments", "UserOps", "Sweeps").forEachIndexed { idx, label ->
                    val active = selectedTab == idx
                    Surface(
                        onClick = { selectedTab = idx },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("ledger_tab_$idx"),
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
                                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (selectedTab) {
                0 -> {
                    if (state.payments.isEmpty()) {
                        item {
                            EmptyStateBlock(
                                icon = Icons.Filled.ReceiptLong,
                                title = "No payments recorded yet",
                                subtitle = "Balance starts at $0.00. Settled payouts only enter the ledger after live Base Transfer log or verified marketplace payout receipt."
                            )
                        }
                    } else {
                        items(state.payments, key = { it.id }) { p ->
                            val isIn = p.direction == "in"
                            ObsidianCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(p.purpose, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    StatusPill(
                                        label = "${if (isIn) "+" else "-"}${formatUsd(p.amountUsd)} ${p.token}",
                                        color = if (isIn) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                        containerColor = if (isIn) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                KeyValueRow("Source / Network", "${p.source} • ${p.network}")
                                KeyValueRow("Status", p.status)
                                if (!p.txHash.isNullOrBlank()) {
                                    KeyValueRow("Tx", ChainConstants.shortAddress(p.txHash))
                                }
                            }
                        }
                    }
                }
                1 -> {
                    // Appendix A Reference Op side-by-side card
                    item {
                        ObsidianCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)) {
                            Text("Reference Operation (Appendix A)", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            Spacer(modifier = Modifier.height(6.dp))
                            KeyValueRow("Selector", "${ChainConstants.SELECTOR_EXECUTE_BATCH} (executeBatch)")
                            KeyValueRow("Gas ceilings", "call ${ChainConstants.REFERENCE_OP_CALL_GAS} • ver ${ChainConstants.REFERENCE_OP_VERIFICATION_GAS}")
                            KeyValueRow("PreVerGas / Fee", "${ChainConstants.REFERENCE_OP_PRE_VERIFICATION_GAS} • ${ChainConstants.REFERENCE_OP_MAX_FEE_GWEI} gwei")
                            KeyValueRow("paymasterAndData", "${ChainConstants.REFERENCE_OP_PM_BYTES} bytes • VerifyingPaymaster")
                        }
                    }
                    if (state.userOps.isEmpty()) {
                        item {
                            EmptyStateBlock(
                                icon = Icons.Filled.GasMeter,
                                title = "No UserOperations logged yet",
                                subtitle = "Run the Paymaster Dry-Run Health Check in Config → Secrets to inspect a prepared 0-USDC v0.6 UserOperation side by side."
                            )
                        }
                    } else {
                        items(state.userOps, key = { it.id }) { op ->
                            ObsidianCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(op.purpose, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    StatusPill(
                                        label = op.status.uppercase(),
                                        color = if (op.sponsored) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                                        containerColor = if (op.sponsored) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                KeyValueRow("Call gas", op.callGasLimit)
                                KeyValueRow("Ver gas", op.verificationGasLimit)
                                KeyValueRow("PreVer gas", op.preVerificationGas)
                                KeyValueRow("Paymaster bytes", "${op.paymasterAndDataBytes}B (${ChainConstants.shortAddress(op.paymasterAddress)})")
                                KeyValueRow("Time", formatTimestamp(op.createdAt))
                                if (!op.error.isNullOrBlank()) {
                                    Text(
                                        op.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
                else -> {
                    item {
                        val isDirectMode = state.settings.fundingMode != "paymaster_sponsored" || state.settings.smartAccountEntryPoint == "Direct EOA"
                        val boundEoa = state.identities.firstOrNull { it.source == "basedagents" && it.walletBindStatus == "bound" }
                            ?.walletAddress
                            ?.let { ChainConstants.sanitizeEthAddress(it) }
                            ?.takeIf { ChainConstants.isValidEthAddress(it) }
                        val directWallet = boundEoa ?: state.signerWalletAddress.ifBlank { state.settings.smartAccountOwnerAddress }
                        ObsidianCard {
                            KeyValueRow("Unswept Base USDC", "${formatUsd(state.unsweptEarnedUsd)} USDC")
                            KeyValueRow("Base USDC reserve", "${formatUsd(state.baseUsdcReserveUsd)} USDC (sweeps Base-settled USDC only)")
                            KeyValueRow(
                                "Receiving wallet",
                                if (isDirectMode) "${ChainConstants.shortAddress(directWallet)} (Direct EOA — no CDP sweep needed)"
                                else ChainConstants.shortAddress(state.settings.sweepDestination.ifBlank { "unset" })
                            )
                            KeyValueRow("Threshold / Interval", "${formatUsd(state.settings.sweepThresholdUsd)} / ${state.settings.sweepIntervalHours}h")
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = onCheckSweepGuardrail,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("check_sweep_button")
                                ) {
                                    Text("Check Guardrails", maxLines = 1)
                                }
                                Button(
                                    onClick = onExecuteLiveSweep,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("send_live_sweep_button")
                                ) {
                                    Text("Send Live Sweep", maxLines = 1)
                                }
                            }
                        }
                    }
                    if (state.sweeps.isEmpty()) {
                        item {
                            EmptyStateBlock(
                                icon = Icons.Filled.AccountBalanceWallet,
                                title = "No sweeps yet",
                                subtitle = "Sweeps move only ledger-earned USDC above float—never touching arb engine funds or ETH."
                            )
                        }
                    } else {
                        items(state.sweeps, key = { it.id }) { sw ->
                            ObsidianCard {
                                KeyValueRow("Amount", "${formatUsd(sw.amountUsd)} USDC")
                                KeyValueRow("Destination", ChainConstants.shortAddress(sw.destination))
                                KeyValueRow("Trigger / Status", "${sw.trigger} • ${sw.status}")
                            }
                        }
                    }
                }
            }
        }
    }
}
