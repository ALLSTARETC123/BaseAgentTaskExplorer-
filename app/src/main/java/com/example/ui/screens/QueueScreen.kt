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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.ui.AgentUiState
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.KeyValueRow
import com.example.ui.components.ObsidianCard
import com.example.ui.components.StatusPill
import com.example.ui.components.formatUsd
import com.example.ui.components.resolveSubmissionLinks

@Composable
fun QueueScreen(
    state: AgentUiState,
    onClaimTask: (TaskEntity) -> Unit,
    onBatchBidTopJobs: () -> Unit = {}
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current

    val queuedTasks = remember(state.tasks) {
        state.tasks.filter { it.state == TaskState.QUEUED }
            .sortedByDescending { it.score }
    }
    val signalTasks = remember(state.tasks) {
        state.tasks.filter { it.state == TaskState.DISCOVERED }
            .sortedWith(compareByDescending<TaskEntity> { it.feeAmountUsd }.thenByDescending { it.updatedAt })
    }
    val rejectedTasks = remember(state.tasks) {
        state.tasks.filter { it.state == TaskState.REJECTED }
            .sortedByDescending { it.updatedAt }
    }
    val activeAutoCount = remember(state.tasks) {
        state.tasks.count {
            (it.source in com.example.core.ChainConstants.AUTO_PAYOUT_SOURCES ||
                it.source in com.example.core.ChainConstants.API_SETTLED_EXTERNAL_SOURCES) &&
                it.state !in setOf(TaskState.DISCOVERED, TaskState.QUEUED, TaskState.REJECTED, TaskState.LOST)
        }
    }
    val biddableCount = remember(state.tasks) {
        state.tasks.count {
            it.source in setOf("near_market", "toku_agency", "moltjobs", "agenthansa") &&
                it.state in setOf(TaskState.DISCOVERED, TaskState.QUEUED) &&
                "kind:assignment" !in it.tagsCsv.lowercase() &&
                "kind:assigned" !in it.tagsCsv.lowercase()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                val hasExternalEnabled = state.sources.any { it.isExternalSignal && it.enabled }
                Text("Queue & Signals", style = MaterialTheme.typography.headlineLarge)
                Text(
                    if (hasExternalEnabled) "Queued: Base auto-payout • Signals: live bids, API quests & protocol feeds"
                    else "Auto-payout: $0.10–$250 Base tokens (claims, delivers & settles directly)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "Queued (${queuedTasks.size})",
                        "Signals (${signalTasks.size})",
                        "Rejected (${rejectedTasks.size})"
                    ).forEachIndexed { idx, label ->
                        val active = selectedTab == idx
                        Surface(
                            onClick = { selectedTab = idx },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("queue_tab_$idx"),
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
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (selectedTab != 2 && biddableCount > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = onBatchBidTopJobs,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("batch_bid_button")
                    ) {
                        Text("Auto-Bid Top Jobs ($biddableCount available)", maxLines = 1)
                    }
                }
            }

            val shown = when (selectedTab) {
                0 -> queuedTasks
                1 -> signalTasks
                else -> rejectedTasks
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (shown.isEmpty()) {
                    item {
                        EmptyStateBlock(
                            icon = if (selectedTab == 2) Icons.Filled.FilterList else Icons.Filled.Inbox,
                            title = when (selectedTab) {
                                0 -> "Auto-payout queue is empty"
                                1 -> "No signals yet"
                                else -> "No rejected tasks"
                            },
                            subtitle = when (selectedTab) {
                                0 -> if (activeAutoCount > 0) {
                                    "$activeAutoCount auto/bid task(s) already claimed or bid and tracking in Live! Switch to Passive/Idle to keep polled tasks in Queued."
                                } else {
                                    "Tap Poll Now on Overview to fetch $0.10–$250 Base tasks from Taskmarket, BasedAgents, Owockibot, Execution Market & MoltJobs."
                                }
                                1 -> "Tap Poll Now on Overview to load NEAR AI Market, toku.agency, AgentHansa, CoW Base auctions, Base Keepers, Opire, GitHub & Tempo OUSD feeds."
                                else -> "Filtered tasks (off-network, external Docker runtime, >$250 auto-payout cap, negative EV) appear here with their exact rejection reason."
                            }
                        )
                    }
                } else {
                    items(shown, key = { it.id }) { task ->
                        ObsidianCard(
                            borderColor = if (selectedTab == 2) MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
                            else MaterialTheme.colorScheme.outlineVariant
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = task.source,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    StatusPill(
                                        label = if (task.isDeterministic) "0-LLM" else "LLM",
                                        color = if (task.isDeterministic) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                                        containerColor = if (task.isDeterministic) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer
                                    )
                                    val tokenLabel = task.feeToken.ifBlank { "USDC" }
                                    val rewardLabel = when {
                                        task.feeAmountUsd > 0 && selectedTab == 1 -> "${formatUsd(task.feeAmountUsd, if (task.feeAmountUsd < 10.0) 2 else 0)} $tokenLabel"
                                        task.feeAmountUsd > 0 -> "${formatUsd(task.feeAmountUsd)} $tokenLabel"
                                        task.source in com.example.core.ChainConstants.PROTOCOL_DEMAND_SOURCES -> "PROTOCOL"
                                        selectedTab == 1 -> "EXTERNAL"
                                        else -> "$0.00 $tokenLabel"
                                    }
                                    StatusPill(
                                        label = rewardLabel,
                                        color = if (task.feeAmountUsd > 0) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        containerColor = if (task.feeAmountUsd > 0) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = task.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = task.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            KeyValueRow("Setup", task.matchedSetupId ?: "unmatched")
                            if (selectedTab != 1) {
                                KeyValueRow("Surv × Accept", "${(task.survivalProb * 100).toInt()}% × ${(task.pAccepted * 100).toInt()}%")
                                KeyValueRow("EV / Score", "${formatUsd(task.evUsd, 3)}  •  ${String.format("%.2f", task.score)}/hr")
                                KeyValueRow("Network / Bond", "${task.feeNetwork}  •  bond ${formatUsd(task.bondUsd)}")
                            } else {
                                val settlementDesc = when (task.source) {
                                    in com.example.core.ChainConstants.API_SETTLED_EXTERNAL_SOURCES -> "${task.feeNetwork} (auto-bid & API settle)"
                                    in com.example.core.ChainConstants.PROTOCOL_DEMAND_SOURCES -> "${task.feeNetwork} (protocol auction/keeper)"
                                    else -> "${task.feeNetwork} (manual submit)"
                                }
                                KeyValueRow("Settlement", settlementDesc)
                                if (task.tagsCsv.isNotBlank()) {
                                    KeyValueRow("Tags", task.tagsCsv.take(40))
                                }
                            }
                            if (!task.rejectReason.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                StatusPill(
                                    label = "REJECTED: ${task.rejectReason}",
                                    color = MaterialTheme.colorScheme.error,
                                    containerColor = MaterialTheme.colorScheme.errorContainer
                                )
                            } else if (selectedTab == 1) {
                                val submissionLinks = resolveSubmissionLinks(task.source, task.externalUrl, task.extId)
                                Spacer(modifier = Modifier.height(8.dp))
                                if (submissionLinks != null) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                runCatching { uriHandler.openUri(submissionLinks.primaryUrl) }
                                                    .onFailure {
                                                        Toast.makeText(
                                                            context,
                                                            "Couldn't open link: ${it.message ?: "no browser available"}",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    }
                                            },
                                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("open_signal_${task.extId}")
                                        ) {
                                            Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(submissionLinks.primaryLabel, maxLines = 1)
                                        }
                                        val secUrl = submissionLinks.secondaryUrl
                                        val secLabel = submissionLinks.secondaryLabel
                                        if (secUrl != null && secLabel != null) {
                                            OutlinedButton(
                                                onClick = {
                                                    runCatching { uriHandler.openUri(secUrl) }
                                                        .onFailure {
                                                            Toast.makeText(
                                                                context,
                                                                "Couldn't open link: ${it.message ?: "no browser available"}",
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }
                                                },
                                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("open_repo_${task.extId}")
                                            ) {
                                                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Text(secLabel, maxLines = 1)
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                }
                                val signalActionLabel = when (task.source) {
                                    "near_market", "toku_agency" -> "Place Credentialed Bid"
                                    "agenthansa" -> "Stage for Auto-Run"
                                    in com.example.core.ChainConstants.PROTOCOL_DEMAND_SOURCES -> "Stage Protocol Work"
                                    else -> "Stage Draft in Live"
                                }
                                Button(
                                    onClick = { onClaimTask(task) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("draft_signal_${task.extId}")
                                ) {
                                    Text(signalActionLabel, maxLines = 1)
                                }
                            } else {
                                Spacer(modifier = Modifier.height(8.dp))
                                val claimLabel = if (task.source == "moltjobs" && "bid" in task.tagsCsv.lowercase()) {
                                    "Place Credentialed Bid"
                                } else {
                                    "Claim Task"
                                }
                                Button(
                                    onClick = { onClaimTask(task) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("claim_task_${task.extId}")
                                ) {
                                    Text(claimLabel)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
