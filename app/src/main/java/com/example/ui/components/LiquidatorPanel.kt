package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.ChainConstants
import com.example.domain.AaveBorrowerCheck
import com.example.domain.LiquidationScanSnapshot
import com.example.domain.LiquidationTarget
import com.example.domain.LiquidationTier
import com.example.domain.VaultHarvestOpportunity
import com.example.ui.theme.JetBrainsMonoFamily
import java.util.Locale

@Composable
fun LiquidatorHeaderCard(
    snapshot: LiquidationScanSnapshot,
    isBusy: Boolean,
    onScanNow: () -> Unit,
    onSaveExecutor: (String) -> Unit,
    onToggleAutoExecute: (Boolean) -> Unit,
    onCheckAaveBorrower: (String) -> Unit,
    aaveCheck: AaveBorrowerCheck?
) {
    var aaveInput by remember { mutableStateOf("") }
    var executorInput by remember { mutableStateOf(snapshot.executorAddress) }
    var showAdvanced by remember { mutableStateOf(false) }

    LaunchedEffect(snapshot.executorAddress) {
        executorInput = snapshot.executorAddress
    }

    val hasAnyEth = snapshot.totalEthAcrossWallets > 0.0 || snapshot.walletEthBalance > 0.0

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ObsidianCard(
            borderColor = when {
                snapshot.liveStrikeCount > 0 -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.8f)
                snapshot.executorDeployed && hasAnyEth -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
            }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Base L2 Liquidator",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (snapshot.blockNumber > 0L) {
                                "Morpho Blue + Aave V3 • #${snapshot.blockNumber} • ${String.format(Locale.US, "%.4f", snapshot.gasPriceGwei)} gwei • ETH ${formatUsd(snapshot.ethPriceUsd)}"
                            } else {
                                "Morpho Blue + Aave V3 (Base 8453) • EIP-1559 live executor"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    StatusPill(
                        label = when {
                            snapshot.liveStrikeCount > 0 -> "${snapshot.liveStrikeCount} STRIKE"
                            snapshot.executorDeployed -> "EXECUTOR LIVE"
                            hasAnyEth -> "GAS READY"
                            else -> "ARMED"
                        },
                        color = if (snapshot.liveStrikeCount > 0 || snapshot.executorDeployed || hasAnyEth) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        containerColor = if (snapshot.liveStrikeCount > 0 || snapshot.executorDeployed || hasAnyEth) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricTile(
                        label = "Live Strikes",
                        value = snapshot.liveStrikeCount.toString(),
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Armed Watch",
                        value = snapshot.armedWatchCount.toString(),
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Vault Harvests",
                        value = snapshot.vaultHarvestCount.toString(),
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricTile(
                        label = "Est. Net Bonus",
                        value = formatUsd(snapshot.totalBonusPotentialUsd),
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        label = "Total Base ETH",
                        value = "${String.format(Locale.US, "%.5f", snapshot.totalEthAcrossWallets)} ETH",
                        modifier = Modifier.weight(1f)
                    )
                }

                if (snapshot.wallets.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Text(
                        text = "Detected Base Wallets",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    snapshot.wallets.forEach { w ->
                        val roleTag = buildString {
                            if (w.address.equals(snapshot.activeSignerAddress, ignoreCase = true) && w.canSignLocally) append("ACTIVE ")
                            if (w.isContract) append("CONTRACT") else if (w.canSignLocally) append("EOA SIGNER") else append("WATCH")
                        }
                        KeyValueRow(
                            "${w.label} (${ChainConstants.shortAddress(w.address)})",
                            "${String.format(Locale.US, "%.5f", w.ethBalance)} ETH • ${formatUsd(w.usdcBalance)} • $roleTag"
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-Execute LIVE Strikes",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Signs & broadcasts EIP-1559 tx only if HF < 1.0, debt >= $5.00, pre-flight swap net EV >= $0.50 (Zero-Loss Guard) & eth_call passes",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = snapshot.autoExecuteEnabled,
                        onCheckedChange = onToggleAutoExecute,
                        modifier = Modifier.testTag("auto_execute_liquidator_switch")
                    )
                }

                if (!snapshot.error.isNullOrBlank()) {
                    Text(
                        text = snapshot.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (!snapshot.scanning && snapshot.blockNumber > 0L && snapshot.liveStrikeCount == 0) {
                    Text(
                        text = "Live-only mode: 0 active HF < 1.0 strikes above $1.00 at #${snapshot.blockNumber}. Showing ${snapshot.armedWatchCount} armed Base positions closest to threshold.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = onScanNow,
                    enabled = !isBusy && !snapshot.scanning,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("scan_liquidations_button")
                ) {
                    Icon(Icons.Filled.Radar, contentDescription = null)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (snapshot.scanning) "Scanning Base Mainnet…" else "Scan Morpho Blue Base Now", maxLines = 1)
                }
            }
        }

        // Collapsible Advanced Tools (optional Flash-Loan Executor & Aave Borrower Check)
        ObsidianCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Advanced: Flash-Loan Executor & Aave Check",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (snapshot.executorAddress.isBlank()) {
                                "Direct Signer EOA active (no contract setup needed)"
                            } else {
                                "Custom contract: ${ChainConstants.shortAddress(snapshot.executorAddress)}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = { showAdvanced = !showAdvanced },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("toggle_advanced_liquidator")
                    ) {
                        Text(if (showAdvanced) "Hide" else "Show")
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = if (showAdvanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (showAdvanced) "Hide advanced tools" else "Show advanced tools"
                        )
                    }
                }

                if (showAdvanced) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Base L2 Executor Contract (Optional)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (snapshot.executorAddress.isNotBlank()) {
                            StatusPill(
                                label = when {
                                    snapshot.executorAaveFlashReady && snapshot.executorBalancerFlashReady -> "AAVE + BALANCER"
                                    snapshot.executorDeployed && snapshot.executorSupportsExecuteBatch -> "BATCH READY"
                                    snapshot.executorDeployed -> "CONTRACT LIVE"
                                    else -> "NO CODE"
                                },
                                color = if (snapshot.executorDeployed) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                containerColor = if (snapshot.executorDeployed) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                            )
                        }
                    }
                    if (snapshot.executorDeployed) {
                        KeyValueRow(
                            "Owner",
                            ChainConstants.shortAddress(snapshot.executorOwner)
                        )
                        KeyValueRow(
                            "Flash Operator",
                            if (snapshot.executorOperator.isBlank()) {
                                "Not initialized (optional — Direct EOA used)"
                            } else {
                                ChainConstants.shortAddress(snapshot.executorOperator)
                            }
                        )
                        if (snapshot.executorProfitReceiver.isNotBlank()) {
                            KeyValueRow(
                                "Profit Receiver",
                                ChainConstants.shortAddress(snapshot.executorProfitReceiver)
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = executorInput,
                            onValueChange = { executorInput = it.trim() },
                            label = { Text("Optional executor 0x address") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("executor_address_input")
                        )
                        OutlinedButton(
                            onClick = { onSaveExecutor(executorInput) },
                            enabled = !isBusy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("save_probe_executor_button")
                        ) {
                            Text("Probe")
                        }
                    }
                    Text(
                        text = if (snapshot.executorDetail.isNotBlank()) {
                            snapshot.executorDetail
                        } else {
                            "Optional: attach a deployed flash-loan contract only for flash liquidity. Direct EOA signing handles Morpho liquidations & USDC swaps."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = if (snapshot.executorDetail.isNotBlank()) JetBrainsMonoFamily else null,
                        color = if (snapshot.executorDeployed) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Text(
                        text = "Aave V3 Base Borrower Check",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = aaveInput,
                            onValueChange = { aaveInput = it.trim() },
                            label = { Text("Borrower 0x address") },
                            singleLine = true,
                            modifier = Modifier.weight(1f).testTag("aave_borrower_input")
                        )
                        OutlinedButton(
                            onClick = { onCheckAaveBorrower(aaveInput) },
                            enabled = aaveInput.length >= 42 && !isBusy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("aave_check_button")
                        ) {
                            Text("Check")
                        }
                    }
                    if (aaveCheck != null) {
                        val c = if (aaveCheck.liquidatable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                        Text(
                            text = "${ChainConstants.shortAddress(aaveCheck.borrower)} • ${aaveCheck.detail}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (aaveCheck.ok) c else MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (aaveCheck.ok && aaveCheck.totalDebtUsd > 0.0) {
                            Text(
                                text = "Collateral ${formatUsd(aaveCheck.totalCollateralUsd)} • Debt ${formatUsd(aaveCheck.totalDebtUsd)} • HF ${String.format(Locale.US, "%.4f", aaveCheck.healthFactor)} • LT ${String.format(Locale.US, "%.1f%%", aaveCheck.liqThresholdPct)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LiquidationTargetCard(
    target: LiquidationTarget,
    onSimulate: (LiquidationTarget) -> Unit,
    onExecute: (LiquidationTarget) -> Unit = {}
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    val pillColor = when (target.tier) {
        LiquidationTier.LIVE_STRIKE -> MaterialTheme.colorScheme.secondary
        LiquidationTier.ARMED_WATCH -> MaterialTheme.colorScheme.tertiary
        LiquidationTier.RADAR -> MaterialTheme.colorScheme.primary
    }
    val pillContainer = when (target.tier) {
        LiquidationTier.LIVE_STRIKE -> MaterialTheme.colorScheme.secondaryContainer
        LiquidationTier.ARMED_WATCH -> MaterialTheme.colorScheme.tertiaryContainer
        LiquidationTier.RADAR -> MaterialTheme.colorScheme.primaryContainer
    }

    ObsidianCard(
        borderColor = if (target.tier == LiquidationTier.LIVE_STRIKE) {
            MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${target.pairLabel} • ${target.protocol}",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${ChainConstants.shortAddress(target.borrower)} • LLTV ${String.format(Locale.US, "%.1f%%", target.lltvPct)}${if (target.correlatedPair) " • correlated" else ""}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    label = target.tier.label,
                    color = pillColor,
                    containerColor = pillContainer
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            KeyValueRow("Health Factor", "${String.format(Locale.US, "%.4f", target.healthFactor)} (${String.format(Locale.US, "%.2f%%", target.distanceToLiqPct)} to liq)")
            KeyValueRow(
                "Debt / Collateral",
                if (target.partialCappedToWallet) {
                    "${formatUsd(target.cappedRepayUsd)} cap (${formatUsd(target.borrowUsd)} total) / ${formatUsd(target.collateralUsd)}"
                } else {
                    "${formatUsd(target.borrowUsd)} / ${formatUsd(target.collateralUsd)}"
                }
            )
            KeyValueRow("LIF Bonus", "${String.format(Locale.US, "%.2f%%", target.bonusPct)} (${formatUsd(target.grossBonusUsd)} gross)")
            KeyValueRow(
                "Est. Net Profit",
                "${formatUsd(target.netProfitUsd)} (after ${formatUsd(target.estimatedSlippageUsd)} slip + ${formatUsd(target.estimatedGasUsd)} gas)"
            )

            if (target.hasBackRunArbitrage) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        label = "COMBO ARB +${String.format(Locale.US, "%.2f%%", target.backRunArbitrageSpreadPct)}",
                        color = MaterialTheme.colorScheme.tertiary,
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                    Text(
                        text = "${target.backRunArbitrageVenue} (+${formatUsd(target.backRunArbitrageBonusUsd)})",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }

            if (target.hasPullOracleUpdate) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        label = "PULL-ORACLE",
                        color = MaterialTheme.colorScheme.secondary,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                    Text(
                        text = target.oracleType.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (target.partialCappedToWallet && target.cappedRepayUsd < 5.00) {
                Text(
                    text = "Micro debt (${formatUsd(target.cappedRepayUsd)} < $5.00 floor) blocked by Zero-Loss Guard to prevent DEX slippage loss.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (target.onChainDetail.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(
                        imageVector = if (target.onChainVerified) Icons.Filled.VerifiedUser else Icons.Filled.Shield,
                        contentDescription = null,
                        tint = if (target.onChainVerified) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = target.onChainDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (target.onChainVerified) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (target.simulationDetail.isNotBlank()) {
                Text(
                    text = target.simulationDetail,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetBrainsMonoFamily,
                    color = if (target.simulationStatus == "pass" || target.simulationStatus == "needs_approval") {
                        MaterialTheme.colorScheme.secondary
                    } else {
                        MaterialTheme.colorScheme.tertiary
                    }
                )
            }

            Spacer(modifier = Modifier.height(2.dp))
            if (target.tier == LiquidationTier.LIVE_STRIKE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onExecute(target) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.secondary,
                            contentColor = MaterialTheme.colorScheme.onSecondary
                        ),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("exec_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Execute", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = { onSimulate(target) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("sim_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.Bolt, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("eth_call Sim", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Morpho liquidate calldata", target.liquidateCalldataHex))
                            Toast.makeText(context, "Copied liquidate() calldata", Toast.LENGTH_SHORT).show()
                        },
                        enabled = target.liquidateCalldataHex.isNotBlank(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("copy_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy calldata")
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Calldata", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            runCatching { uriHandler.openUri("https://basescan.org/address/${target.borrower}") }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("scan_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.OpenInBrowser, contentDescription = "View borrower on BaseScan")
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("BaseScan", maxLines = 1)
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onSimulate(target) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("sim_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.Bolt, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("eth_call Sim", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Morpho liquidate calldata", target.liquidateCalldataHex))
                            Toast.makeText(context, "Copied liquidate() calldata", Toast.LENGTH_SHORT).show()
                        },
                        enabled = target.liquidateCalldataHex.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("copy_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy calldata")
                    }
                    OutlinedButton(
                        onClick = {
                            runCatching { uriHandler.openUri("https://basescan.org/address/${target.borrower}") }
                        },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("scan_liq_${target.id}")
                    ) {
                        Icon(Icons.Filled.OpenInBrowser, contentDescription = "View borrower on BaseScan")
                    }
                }
            }
        }
    }
}

@Composable
fun VaultHarvestCard(
    opportunity: VaultHarvestOpportunity,
    onHarvest: (VaultHarvestOpportunity) -> Unit,
    isBusy: Boolean = false
) {
    ObsidianCard(
        borderColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = opportunity.vaultName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${opportunity.protocol.label} • ${ChainConstants.shortAddress(opportunity.strategyAddress)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = JetBrainsMonoFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(
                    label = "${opportunity.protocol.callerBountyPct}% BOUNTY",
                    color = MaterialTheme.colorScheme.tertiary,
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            KeyValueRow("Pending Yield", formatUsd(opportunity.estimatedPendingYieldUsd))
            KeyValueRow("Caller Bounty", "+${formatUsd(opportunity.callerBountyUsd)} (to caller EOA)")
            KeyValueRow("Est. Gas Cost", formatUsd(opportunity.estimatedGasCostUsd))
            KeyValueRow("Est. Net Profit", "+${formatUsd(opportunity.netProfitUsd)} (zero-loss protected)")

            if (opportunity.detail.isNotBlank()) {
                Text(
                    text = opportunity.detail,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetBrainsMonoFamily,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(2.dp))
            Button(
                onClick = { onHarvest(opportunity) },
                enabled = !isBusy && opportunity.isExecutable,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.tertiary,
                    contentColor = MaterialTheme.colorScheme.onTertiary
                ),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("harvest_${opportunity.id}")
            ) {
                Icon(Icons.Filled.Bolt, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Harvest Bounty (+${formatUsd(opportunity.callerBountyUsd)})", maxLines = 1)
            }
        }
    }
}
