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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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

@Composable
fun QueueScreen(
    state: AgentUiState,
    onClaimTask: (TaskEntity) -> Unit,
    onSubmitManualTask: (title: String, description: String, acceptance: String, category: String, format: String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var showAddDialog by remember { mutableStateOf(false) }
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

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text("Queue & Signals", style = MaterialTheme.typography.headlineLarge)
                Text(
                    "Base USDC auto-queue + live external bounty & issue signals",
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
                                0 -> "Base USDC queue is empty"
                                1 -> "No external signals yet"
                                else -> "No rejected tasks"
                            },
                            subtitle = when (selectedTab) {
                                0 -> "Tap Poll Now on Overview to check Base USDC boards, or check the Signals tab for live Superteam, GitHub, and RemoteOK listings."
                                1 -> "Tap Poll Now on Overview to fetch live Superteam Earn bounties, GitHub bounty/TS issues, and RemoteOK roles (no API key required)."
                                else -> "Filtered tasks (off-network, needs_capital, KYC, negative EV) will appear here with their exact rejection reason."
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
                                    val rewardLabel = when {
                                        task.feeAmountUsd > 0 && selectedTab == 1 -> "${formatUsd(task.feeAmountUsd, 0)} ${task.feeToken}"
                                        task.feeAmountUsd > 0 -> "${formatUsd(task.feeAmountUsd)} USDC"
                                        selectedTab == 1 -> "EXTERNAL"
                                        else -> "TEST / $0.00"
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
                                KeyValueRow("Settlement", "${task.feeNetwork} (manual submit)")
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
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (task.externalUrl.startsWith("https://")) {
                                        OutlinedButton(
                                            onClick = {
                                                runCatching { uriHandler.openUri(task.externalUrl) }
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
                                            Text("Open", maxLines = 1)
                                        }
                                    }
                                    Button(
                                        onClick = { onClaimTask(task) },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("draft_signal_${task.extId}")
                                    ) {
                                        Text("Stage Draft", maxLines = 1)
                                    }
                                }
                            } else {
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = { onClaimTask(task) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("claim_task_${task.extId}")
                                ) {
                                    Text("Claim Task")
                                }
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = { showAddDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .testTag("add_local_task_fab"),
            containerColor = MaterialTheme.colorScheme.primary
        ) {
            Icon(Icons.Filled.Add, contentDescription = "Add local test task")
        }
    }

    if (showAddDialog) {
        AddManualTaskDialog(
            onDismiss = { showAddDialog = false },
            onSubmit = { t, d, a, c, f ->
                onSubmitManualTask(t, d, a, c, f)
                showAddDialog = false
            }
        )
    }
}

@Composable
private fun AddManualTaskDialog(
    onDismiss: () -> Unit,
    onSubmit: (String, String, String, String, String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var acceptance by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("research") }
    var format by remember { mutableStateOf("markdown") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Run Local Task Through Curation") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tagged local_manual ($0.00 fee — never counts as fake revenue).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("manual_task_title_input")
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Task brief / input") },
                    minLines = 3,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("manual_task_desc_input")
                )
                OutlinedTextField(
                    value = acceptance,
                    onValueChange = { acceptance = it },
                    label = { Text("Acceptance criteria") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = category,
                        onValueChange = { category = it },
                        label = { Text("Category") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = format,
                        onValueChange = { format = it },
                        label = { Text("Format") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(title, description, acceptance, category, format) },
                enabled = title.isNotBlank() && description.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp).testTag("submit_manual_task_button")
            ) {
                Text("Curate & Queue")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Cancel")
            }
        }
    )
}
