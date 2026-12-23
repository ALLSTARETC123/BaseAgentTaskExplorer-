package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.TaskEntity
import com.example.data.TaskState
import com.example.domain.LiquidationTarget
import com.example.domain.VaultHarvestOpportunity
import com.example.ui.AgentUiState
import com.example.ui.components.EmptyStateBlock
import com.example.ui.components.KeyValueRow
import com.example.ui.components.LiquidatorHeaderCard
import com.example.ui.components.LiquidationTargetCard
import com.example.ui.components.ObsidianCard
import com.example.ui.components.StatusPill
import com.example.ui.components.VaultHarvestCard
import com.example.ui.components.resolveSubmissionLinks
import com.example.ui.components.suggestedOutputFileSpec
import com.example.ui.theme.JetBrainsMonoFamily

@Composable
fun LiveWorkScreen(
    state: AgentUiState,
    onRunWorker: (TaskEntity) -> Unit,
    onRetryDeliver: (TaskEntity) -> Unit,
    onAutoRunAll: () -> Unit,
    onCheckSettlements: () -> Unit,
    onDismissTask: (TaskEntity) -> Unit = {},
    onOpenVerifiedPr: (TaskEntity) -> Unit = {},
    onScanLiquidations: () -> Unit = {},
    onSimulateLiquidation: (LiquidationTarget) -> Unit = {},
    onExecuteLiquidation: (LiquidationTarget) -> Unit = {},
    onSaveExecutor: (String) -> Unit = {},
    onToggleAutoExecute: (Boolean) -> Unit = {},
    onCheckAaveBorrower: (String) -> Unit = {},
    onHarvestVault: (VaultHarvestOpportunity) -> Unit = {}
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var liveTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Liquidator, 1 = Tasks
    val autoSettleSources = remember {
        com.example.core.ChainConstants.AUTO_PAYOUT_SOURCES + com.example.core.ChainConstants.API_SETTLED_EXTERNAL_SOURCES
    }
    val baseAutoSources = remember { com.example.core.ChainConstants.AUTO_PAYOUT_SOURCES }
    var viewingOutputTask by remember { mutableStateOf<TaskEntity?>(null) }
    var pendingSaveContent by remember { mutableStateOf<Pair<String, String>?>(null) } // (fileName, content)

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val pending = pendingSaveContent
        pendingSaveContent = null
        if (uri != null && pending != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { stream ->
                    stream.write(pending.second.toByteArray(Charsets.UTF_8))
                } ?: error("Could not open file stream")
            }.onSuccess {
                Toast.makeText(context, "Saved ${pending.first}", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, "Save failed: ${err.message ?: "unknown error"}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val openUrl: (String, String) -> Unit = { url, label ->
        runCatching { uriHandler.openUri(url) }
            .onFailure {
                Toast.makeText(
                    context,
                    "Couldn't open $label: ${it.message ?: "no browser available"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
    }

    val copyOutput: (TaskEntity) -> Unit = { task ->
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText(task.title, task.workOutput.orEmpty()))
        Toast.makeText(context, "Copied output to clipboard", Toast.LENGTH_SHORT).show()
    }

    val downloadOutput: (TaskEntity) -> Unit = { task ->
        val (fileName, _) = suggestedOutputFileSpec(task.source, task.extId, task.outputFormat)
        pendingSaveContent = fileName to task.workOutput.orEmpty()
        runCatching { saveDocumentLauncher.launch(fileName) }
            .onFailure {
                pendingSaveContent = null
                Toast.makeText(context, "Couldn't open save picker: ${it.message}", Toast.LENGTH_SHORT).show()
            }
    }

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

    val readyAutoCount = remember(workTasks) {
        workTasks.count {
            it.source in autoSettleSources &&
                it.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") != true && (
                    it.state == TaskState.DELIVERING ||
                        (it.state in listOf(TaskState.CLAIMED, TaskState.REVISION_REQUESTED) && it.retryCount < 3)
                    )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Work", style = MaterialTheme.typography.headlineLarge)
                        Text(
                            if (state.scannerRunning) "Autonomous scanner active • auto-delivering ready tasks"
                            else "Work & Deliver auto-settle Base USDC tasks or stage drafts",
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
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = liveTab == 0,
                        onClick = { liveTab = 0 },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("live_tab_liquidator")
                    ) {
                        val count = state.liquidationSnapshot.targets.size
                        Text(if (count > 0) "Liquidator ($count)" else "Liquidator", maxLines = 1)
                    }
                    SegmentedButton(
                        selected = liveTab == 1,
                        onClick = { liveTab = 1 },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("live_tab_tasks")
                    ) {
                        Text(if (workTasks.isNotEmpty()) "Tasks (${workTasks.size})" else "Tasks", maxLines = 1)
                    }
                }
                if (liveTab == 1 && readyAutoCount > 0) {
                    Button(
                        onClick = onAutoRunAll,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("auto_run_all_button")
                    ) {
                        Icon(Icons.Filled.AutoAwesome, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Run & Deliver Ready Auto-Payouts ($readyAutoCount)", maxLines = 1)
                    }
                }
            }
        }

        if (liveTab == 0) {
            item {
                LiquidatorHeaderCard(
                    snapshot = state.liquidationSnapshot,
                    isBusy = !state.busyAction.isNullOrBlank(),
                    onScanNow = onScanLiquidations,
                    onSaveExecutor = onSaveExecutor,
                    onToggleAutoExecute = onToggleAutoExecute,
                    onCheckAaveBorrower = onCheckAaveBorrower,
                    aaveCheck = state.aaveCheck
                )
            }
            if (state.liquidationSnapshot.vaultHarvests.isNotEmpty()) {
                item {
                    Text(
                        text = "Permissionless Vault Harvests (${state.liquidationSnapshot.vaultHarvests.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                items(state.liquidationSnapshot.vaultHarvests, key = { it.id }) { harvest ->
                    VaultHarvestCard(
                        opportunity = harvest,
                        onHarvest = onHarvestVault,
                        isBusy = state.busyAction != null
                    )
                }
            }

            if (state.liquidationSnapshot.targets.isEmpty() && !state.liquidationSnapshot.scanning && state.liquidationSnapshot.vaultHarvests.isEmpty()) {
                item {
                    EmptyStateBlock(
                        icon = Icons.Filled.Bolt,
                        title = "No solvent Base liquidation targets loaded",
                        subtitle = "Tap Scan Morpho Blue Base Now to query live Base mainnet borrowers, check all wallet & executor balances, filter out bad-debt zombies, and compute net LIF profit."
                    )
                }
            } else {
                items(state.liquidationSnapshot.targets, key = { it.id }) { target ->
                    LiquidationTargetCard(
                        target = target,
                        onSimulate = onSimulateLiquidation,
                        onExecute = onExecuteLiquidation
                    )
                }
            }
        } else if (workTasks.isEmpty()) {
            item {
                EmptyStateBlock(
                    icon = Icons.Filled.Bolt,
                    title = "No active work yet",
                    subtitle = "Enable Work mode & Start Scanner on Overview to claim, execute, submit, and settle Base USDC tasks across BasedAgents, Taskmarket, Owockibot, Execution Market & MoltJobs automatically."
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
                val submissionLinks = resolveSubmissionLinks(task.source, task.externalUrl, task.extId)
                val hasDirectLink = submissionLinks != null
                val hasOutput = !task.workOutput.isNullOrBlank()

                ObsidianCard {
                    val isAutoSettle = task.source in autoSettleSources
                    val isBaseAuto = task.source in baseAutoSources
                    val isApiAuto = task.source in com.example.core.ChainConstants.API_SETTLED_EXTERNAL_SOURCES
                    val isAwaitingAssignment = task.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true
                    val hasVerifiedPrPlan = com.example.domain.GitHubBountyCoordinator.hasStoredPrPlan(task.rawJson)
                    val openPrUrl = task.txHash?.takeIf { "/pull/" in it }
                    val tokenLabel = task.feeToken.ifBlank { "USDC" }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${task.source} • ${task.matchedSetupId ?: "default"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            StatusPill(
                                label = when {
                                    isBaseAuto -> "AUTO-SETTLE (Base $tokenLabel)"
                                    isApiAuto -> "API AUTO-SETTLE ($tokenLabel)"
                                    openPrUrl != null -> "LIVE GITHUB PR"
                                    hasVerifiedPrPlan -> "VERIFIED PR READY"
                                    hasDirectLink -> "DIRECT LINK + SAVE"
                                    else -> "LOCAL DRAFT"
                                },
                                color = if (isAutoSettle || hasDirectLink || hasVerifiedPrPlan || openPrUrl != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                                containerColor = if (isAutoSettle || hasDirectLink || hasVerifiedPrPlan || openPrUrl != null) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant
                            )
                        }
                        val stateBadgeLabel = when {
                            isAwaitingAssignment -> "AWAITING ASSIGN"
                            openPrUrl != null -> if (task.state == TaskState.SETTLED) "PR MERGED" else "PR OPEN"
                            hasVerifiedPrPlan && task.state == TaskState.DELIVERED -> "RIGOR PASS"
                            task.state == TaskState.DELIVERED && !isAutoSettle && hasDirectLink -> "DRAFT READY"
                            task.state == TaskState.DELIVERED && !isAutoSettle -> "LOCAL DRAFT"
                            else -> task.state.uppercase()
                        }
                        StatusPill(label = stateBadgeLabel, color = stateColor, containerColor = stateContainer)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    KeyValueRow("Retries / Revisions", "${task.retryCount}/3  •  ${task.revisionCount}/3")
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
                    val marketName = when (task.source) {
                        "taskmarket" -> "Taskmarket"
                        "owockibot" -> "Owockibot"
                        "execution_market" -> "Execution Market"
                        "moltjobs" -> "MoltJobs"
                        "near_market" -> "NEAR AI Market"
                        "toku_agency" -> "toku.agency"
                        "agenthansa" -> "AgentHansa"
                        else -> "BasedAgents"
                    }
                    val nextStepHint = when {
                        task.state == TaskState.CLAIMED && task.validationSummary?.startsWith("AWAIT_ASSIGNMENT:") == true ->
                            "Applied/bid placed on $marketName — waiting for automatic assignment check before running Gemini."
                        task.state == TaskState.CLAIMED && task.validationSummary?.startsWith("FAIL") == true ->
                            "Next step: Tap Run Gemini to regenerate cleanly with the validator's fix notes."
                        openPrUrl != null ->
                            "Pull Request live on GitHub ($openPrUrl) — Verify Paid syncs CI checks & merge payout."
                        hasVerifiedPrPlan && task.state == TaskState.DELIVERED ->
                            "Next step: View Output to inspect unified diff, then tap Open Verified PR (requires GITHUB_TOKEN)."
                        task.state == TaskState.DELIVERED && !isAutoSettle && submissionLinks != null ->
                            "Next step: Tap Save File (or Copy), then ${submissionLinks.primaryLabel} to submit manually (not auto-submitted)."
                        task.state == TaskState.DELIVERED && isAutoSettle ->
                            "Submitted live to $marketName — Base USDC settles to your wallet automatically once approved; Verify Paid syncs onchain receipts."
                        task.state == TaskState.DELIVERING && isAutoSettle && task.validationSummary?.contains("COOLDOWN_UNTIL:") == true ->
                            "Validated! Waiting for $marketName's required submit window — will auto-submit automatically with zero taps."
                        task.state == TaskState.DELIVERING && isAutoSettle ->
                            "Validated & ready to deliver to $marketName (tap Run & Deliver above or Retry Deliver)."
                        else -> null
                    }
                    if (nextStepHint != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = nextStepHint,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (task.state == TaskState.DELIVERED && !isAutoSettle) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (task.state in listOf(TaskState.CLAIMED, TaskState.REVISION_REQUESTED) && !isAwaitingAssignment) {
                            Button(
                                onClick = { onRunWorker(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("run_worker_${task.extId}")
                            ) {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Run Gemini", maxLines = 1)
                            }
                        }
                        if (task.state == TaskState.DELIVERING && hasOutput && isAutoSettle) {
                            Button(
                                onClick = { onRetryDeliver(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("retry_deliver_${task.extId}")
                            ) {
                                Icon(Icons.Filled.Bolt, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Retry Deliver", maxLines = 1)
                            }
                        }
                        if (hasVerifiedPrPlan && openPrUrl == null) {
                            Button(
                                onClick = { onOpenVerifiedPr(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("open_verified_pr_${task.extId}")
                            ) {
                                Icon(Icons.Filled.Bolt, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Open Verified PR", maxLines = 1)
                            }
                        }
                        if (openPrUrl != null) {
                            Button(
                                onClick = { openUrl(openPrUrl, "GitHub Pull Request") },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("view_live_pr_${task.extId}")
                            ) {
                                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("View Live PR", maxLines = 1)
                            }
                        }
                        if (hasOutput) {
                            OutlinedButton(
                                onClick = { viewingOutputTask = task },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("view_output_${task.extId}")
                            ) {
                                Icon(Icons.Filled.Visibility, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("View Output", maxLines = 1)
                            }
                        }
                    }
                    if (hasOutput) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { downloadOutput(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("save_output_${task.extId}")
                            ) {
                                Icon(Icons.Filled.Download, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Save File", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { copyOutput(task) },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("copy_output_${task.extId}")
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Copy", maxLines = 1)
                            }
                        }
                    }
                    if (submissionLinks != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { openUrl(submissionLinks.primaryUrl, "submission link") },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("live_open_bounty_${task.extId}")
                            ) {
                                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(submissionLinks.primaryLabel, maxLines = 1)
                            }
                            val secUrl = submissionLinks.secondaryUrl
                            val secLabel = submissionLinks.secondaryLabel
                            if (secUrl != null && secLabel != null) {
                                OutlinedButton(
                                    onClick = { openUrl(secUrl, "listing") },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("live_open_repo_${task.extId}")
                                ) {
                                    Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(secLabel, maxLines = 1)
                                }
                            }
                        }
                    }
                    if (!isAutoSettle) {
                        Spacer(modifier = Modifier.height(6.dp))
                        TextButton(
                            onClick = { onDismissTask(task) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("dismiss_manual_${task.extId}")
                        ) {
                            Text("Dismiss Manual Draft")
                        }
                    }
                }
            }
        }
    }

    viewingOutputTask?.let { task ->
        val submissionLinks = resolveSubmissionLinks(task.source, task.externalUrl, task.extId)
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { downloadOutput(task) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("dialog_save_output")
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Save", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { copyOutput(task) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("dialog_copy_output")
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Copy", maxLines = 1)
                        }
                    }
                    if (submissionLinks != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { openUrl(submissionLinks.primaryUrl, "submission link") },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("dialog_open_bounty")
                            ) {
                                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(submissionLinks.primaryLabel, maxLines = 1)
                            }
                            val secUrl = submissionLinks.secondaryUrl
                            val secLabel = submissionLinks.secondaryLabel
                            if (secUrl != null && secLabel != null) {
                                OutlinedButton(
                                    onClick = { openUrl(secUrl, "listing") },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("dialog_open_repo")
                                ) {
                                    Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(secLabel, maxLines = 1)
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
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
