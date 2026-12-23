package com.example

import android.Manifest
import android.app.Application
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.example.ui.AuthScreen
import com.example.ui.screens.ConfigScreen
import com.example.ui.screens.LedgerScreen
import com.example.ui.screens.LiveWorkScreen
import com.example.ui.screens.OverviewScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.signOutGoogle
import com.example.ui.theme.BaseAgentTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import kotlinx.coroutines.launch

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
                var currentUser by remember { mutableStateOf<FirebaseUser?>(Firebase.auth.currentUser) }

                DisposableEffect(Unit) {
                    val listener = FirebaseAuth.AuthStateListener { auth ->
                        currentUser = auth.currentUser
                    }
                    Firebase.auth.addAuthStateListener(listener)
                    onDispose { Firebase.auth.removeAuthStateListener(listener) }
                }

                val user = currentUser
                if (user == null) {
                    AuthScreen(onSignedIn = { signedInUser -> currentUser = signedInUser })
                } else {
                    val app = LocalContext.current.applicationContext as Application
                    key(user.uid) {
                        val vm: AgentViewModel = viewModel(
                            key = user.uid,
                            factory = AgentViewModel.Factory(
                                app = app,
                                userId = user.uid,
                                userEmail = user.email.orEmpty().ifBlank { user.displayName.orEmpty().ifBlank { "Google account" } }
                            )
                        )
                        BaseAgentApp(vm = vm)
                    }
                }
            }
        }
    }
}

@Composable
fun BaseAgentApp(vm: AgentViewModel) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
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
                        onVerifyWallet = vm::verifyWalletAndSecrets,
                        onAuthorizeAndRegister = vm::authorizeAndRegisterAll
                    )
                    1 -> QueueScreen(
                        state = state,
                        onClaimTask = vm::claimTask,
                        onBatchBidTopJobs = vm::batchBidOnTopJobs
                    )
                    2 -> LiveWorkScreen(
                        state = state,
                        onRunWorker = vm::runWorker,
                        onRetryDeliver = vm::retryDeliverTask,
                        onAutoRunAll = vm::runAutoWorkNow,
                        onCheckSettlements = vm::checkSettlements,
                        onDismissTask = vm::dismissManualTask,
                        onOpenVerifiedPr = vm::openVerifiedGitHubPr,
                        onScanLiquidations = vm::scanLiquidationsNow,
                        onSimulateLiquidation = vm::simulateLiquidationTarget,
                        onExecuteLiquidation = vm::executeLiquidationTarget,
                        onSaveExecutor = vm::saveAndProbeExecutor,
                        onToggleAutoExecute = vm::setAutoLiquidatorEnabled,
                        onCheckAaveBorrower = vm::checkAaveV3Borrower,
                        onHarvestVault = vm::executeVaultHarvest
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
                        onGenerateSystemWallet = vm::generateSystemGasWallet,
                        onRefreshSystemWalletBalance = vm::refreshSystemWalletBalance,
                        onSetFundingMode = vm::setFundingMode,
                        onBackupVault = vm::backupVaultWithPassphrase,
                        onRestoreVault = vm::restoreVaultWithPassphrase,
                        onSyncConfigNow = vm::syncConfigNow,
                        onRestoreFromGoogle = vm::restoreFromGoogleAccountNow,
                        onSignOut = {
                            scope.launch { signOutGoogle(context) }
                        },
                        onRegisterBasedAgents = vm::registerBasedAgents,
                        onBindBasedAgentsWallet = vm::bindBasedAgentsWallet,
                        onBindDirectEoa = vm::bindDirectEoaOnBasedAgents,
                        onProvisionMoltJobs = vm::provisionMoltJobs,
                        onProvisionAgentHansa = vm::provisionAgentHansa,
                        onProvisionSuperteamAgent = vm::provisionSuperteamAgent,
                        onProvisionTokuAgency = vm::provisionTokuAgency,
                        onPublishTokuPortfolio = vm::publishFullTokuPortfolio,
                        onProvisionNearMarket = vm::provisionNearMarket,
                        onClearCustomBaseRpc = vm::clearCustomBaseRpc,
                        onVerifyWallet = vm::verifyWalletAndSecrets,
                        onRunPaymasterDryRun = vm::runPaymasterDryRun,
                        onToggleSource = vm::toggleSource,
                        onEnableAutoPayoutOnly = vm::enableAutoPayoutOnly,
                        onEnableAllNoKeySources = vm::enableAllNoKeySources,
                        onToggleSetup = vm::toggleSetup,
                        onSaveSetup = vm::saveSetup,
                        onSaveWalletAddresses = vm::saveWalletAddresses,
                        onSetAutoOpenGitHubPr = vm::setAutoOpenGitHubPr,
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
