package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ai.configureAppCheck
import com.example.service.AgentScannerService
import com.example.ui.AgentViewModel
import com.example.ui.screens.ConfigScreen
import com.example.ui.screens.LedgerScreen
import com.example.ui.screens.LiveWorkScreen
import com.example.ui.screens.OverviewScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.theme.BaseAgentTheme

private data class NavDestination(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

private val DESTINATIONS = listOf(
    NavDestination("Overview", Icons.Filled.Dashboard, Icons.Outlined.Dashboard, "nav_overview"),
    NavDestination("Queue", Icons.Filled.FilterList, Icons.Outlined.FilterList, "nav_queue"),
    NavDestination("Live", Icons.Filled.Bolt, Icons.Outlined.Bolt, "nav_live"),
    NavDestination("Ledger", Icons.Filled.ReceiptLong, Icons.Outlined.ReceiptLong, "nav_ledger"),
    NavDestination("Config", Icons.Filled.Settings, Icons.Outlined.Settings, "nav_config")
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure App Check with launch intent before any UI or Firebase operations
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            BaseAgentTheme {
                BaseAgentApp()
            }
        }
    }
}

@Composable
fun BaseAgentApp(vm: AgentViewModel = viewModel()) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Start foreground scanner regardless (notification permission governs visibility on Android 13+)
        AgentScannerService.start(context)
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            vm.clearStatusMessage()
        }
    }

    val onToggleScanner: () -> Unit = {
        if (state.scannerRunning) {
            AgentScannerService.stop(context)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                AgentScannerService.start(context)
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                DESTINATIONS.forEachIndexed { idx, dest ->
                    val selected = selectedIndex == idx
                    NavigationBarItem(
                        selected = selected,
                        onClick = { selectedIndex = idx },
                        icon = {
                            Icon(
                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                contentDescription = dest.label
                            )
                        },
                        label = { Text(dest.label, maxLines = 1) },
                        modifier = Modifier.testTag(dest.tag)
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (!state.busyAction.isNullOrBlank()) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                when (selectedIndex) {
                    0 -> OverviewScreen(
                        state = state,
                        onModeChange = vm::setMode,
                        onShadowToggle = vm::setShadowMode,
                        onKillSwitchToggle = vm::setKillSwitch,
                        onToggleScanner = onToggleScanner,
                        onRunTickNow = vm::runDiscoveryTickNow,
                        onVerifyWallet = vm::verifyWalletAndSecrets
                    )
                    1 -> QueueScreen(
                        state = state,
                        onClaimTask = vm::claimTask,
                        onSubmitManualTask = vm::submitManualTask
                    )
                    2 -> LiveWorkScreen(
                        state = state,
                        onRunWorker = vm::runWorker,
                        onCheckSettlements = vm::checkSettlements
                    )
                    3 -> LedgerScreen(
                        state = state,
                        onCheckSweepGuardrail = vm::checkSweepGuardrail,
                        onExecuteLiveSweep = vm::executeLiveSweep
                    )
                    else -> ConfigScreen(
                        state = state,
                        onSaveSecret = vm::saveSecret,
                        onGenerateEd25519 = vm::generateEd25519Key,
                        onRegisterBasedAgents = vm::registerBasedAgents,
                        onBindBasedAgentsWallet = vm::bindBasedAgentsWallet,
                        onRegisterClawlancer = vm::registerClawlancer,
                        onVerifyWallet = vm::verifyWalletAndSecrets,
                        onRunPaymasterDryRun = vm::runPaymasterDryRun,
                        onToggleSource = vm::toggleSource,
                        onToggleSetup = vm::toggleSetup,
                        onSaveSetup = vm::saveSetup,
                        onUpdateSweepDest = { dest -> vm.updateSettings { it.copy(sweepDestination = dest) } },
                        onUpdateGasCredits = { credits -> vm.updateSettings { it.copy(gasCreditUsd = credits) } },
                        onUpdateAgentCard = { name, desc, prov, url, agentId ->
                            vm.updateSettings {
                                it.copy(
                                    agentName = name,
                                    agentDescription = desc,
                                    agentProvider = prov,
                                    agentCardUrl = url,
                                    erc8004AgentId = agentId
                                )
                            }
                        }
                    )
                }
            }
        }
    }
}
