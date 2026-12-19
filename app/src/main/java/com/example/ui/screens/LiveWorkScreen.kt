package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.ui.AgentUiState
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.KeyValueRow
import com.example.ui.components.ObsidianCard
import com.example.ui.components.StatusPill
import com.example.ui.theme.JetBrainsMonoFamily

@Composable
fun LiveWorkScreen(
    state: AgentUiState,
    onRunWorker: (TaskEntity) -> Unit,
    onCheckSettlements: () -> Unit
) {
    var viewingOutputTask by remember { mutableStateOf<TaskEntity?>(null) }

    val workTasks = remember(state.tasks) {
        state.tasks.filter {
            it.state in listOf(
                TaskState.CLAIMING, TaskState.CLAIMED, TaskState.WORKING,
                TaskState.VALIDATING, TaskState.DELIVERING, TaskState.DELIVERED,
                TaskState.REVISION_REQUESTED, TaskState.ACCEPTED, TaskState.ACCEPTED_UNPAID,
                TaskState.SETTLED
            )
        }.sortedByDescending { it.updatedAt }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Live Work", style = MaterialTheme.typography.headlineLarge)
                    Text(
                        "Gemini execution, self-validation & delivery",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onCheckSettlements,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("check_settlements_button")
                ) {
                    Text("Verify Paid")
                }
            }
        }

        if (workTasks.isEmpty()) {
            item {
                EmptyStateBlock(
                    icon = Icons.Filled.Bolt,
                    title = "No active work yet",
                    subtitle = "Claim a queued task from the Queue tab (or add a local test task) to execute it with Gemini and inspect its structured self-validation."
                )
            }
        } else {
            items(workTasks, key = { it.id }) { task ->
                val stateColor = when (task.state) {
                    TaskState.SETTLED, TaskState.DELIVERED -> MaterialTheme.colorScheme.secondary
                    TaskState.ACCEPTED_UNPAID, TaskState.REVISION_REQUESTED -> MaterialTheme.colorScheme.tertiary
                    TaskState.WORKING, TaskState.VALIDATING -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val stateContainer = when (task.state) {
                    TaskState.SETTLED, TaskState.DELIVERED -> MaterialTheme.colorScheme.secondaryContainer
                    TaskState.ACCEPTED_UNPAID, TaskState.REVISION_REQUESTED -> MaterialTheme.colorScheme.tertiaryContainer
                    TaskState.WORKING, TaskState.VALIDATING -> MaterialTheme.colorScheme.primaryContainer
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }

                ObsidianCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${task.source} • ${task.matchedSetupId ?: "default"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        StatusPill(label = task.state.uppercase(), color = stateColor, containerColor = stateContainer)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Retries / Revisions", "${task.retryCount}/2  •  ${task.revisionCount}/3")
                    if (!task.validationSummary.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = task.validationSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (task.state in listOf(TaskState.CLAIMED, TaskState.REVISION_REQUESTED)) {
                            Button(
                                onClick = { onRunWorker(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("run_worker_${task.extId}")
                            ) {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Run Gemini")
                            }
                        }
                        if (!task.workOutput.isNullOrBlank()) {
                            OutlinedButton(
                                onClick = { viewingOutputTask = task },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("view_output_${task.extId}")
                            ) {
                                Icon(Icons.Filled.Visibility, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("View Output")
                            }
                        }
                    }
                }
            }
        }
    }

    viewingOutputTask?.let { task ->
        AlertDialog(
            onDismissRequest = { viewingOutputTask = null },
            title = { Text(task.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (!task.validationSummary.isNullOrBlank()) {
                        Text(
                            text = task.validationSummary,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Text(
                        text = task.workOutput.orEmpty(),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewingOutputTask = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Close")
                }
            }
        )
    }
}
