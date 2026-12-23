package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.core.SecureKeyVault
import com.example.data.AgentDatabase
import com.example.data.AgentMode
import com.example.domain.AgentRepository
import com.example.domain.VenueResilienceRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decoupled 3-lane foreground service (dataSync):
 * - Lane A (Discovery): Independent per-venue fast pollers (30s active / 90s steady / 300s max quiet).
 * - Lane B (Workers): Bounded parallel pool (max 2 concurrent) draining claimed tasks without stalling discovery.
 * - Lane C (Timers & Settlement): Exact wakeup scheduler for Owockibot 605s submit windows, assignments, and Base USDC receipts.
 */
class AgentScannerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var discoveryJob: Job? = null
    private var workerJob: Job? = null
    private var timerJob: Job? = null
    private val workWakeChannel = Channel<Unit>(capacity = Channel.CONFLATED)
    private lateinit var repository: AgentRepository

    companion object {
        private const val CHANNEL_ID = "baseagent_scanner_channel"
        private const val NOTIFICATION_ID = 8453
        private const val PREFS_NAME = "baseagent_resilience"
        private const val KEY_NEGATIVE_CACHE = "negative_memory_json"
        const val ACTION_STOP = "com.example.ACTION_STOP_SCANNER"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastTickSummary = MutableStateFlow("Scanner stopped")
        val lastTickSummary: StateFlow<String> = _lastTickSummary.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, AgentScannerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AgentScannerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val db = AgentDatabase.getInstance(applicationContext)
        repository = AgentRepository(db.agentDao(), SecureKeyVault(applicationContext))
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        VenueResilienceRuntime.negativeMemory.importJson(prefs.getString(KEY_NEGATIVE_CACHE, null))
        createNotificationChannel()
    }

    private fun persistNegativeMemory() {
        runCatching {
            val json = VenueResilienceRuntime.negativeMemory.exportJson()
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_NEGATIVE_CACHE, json)
                .apply()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopScanner()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification("BaseAgent 3-lane node starting…"))
        if (discoveryJob?.isActive != true) {
            _isRunning.value = true
            startLanes()
        }
        return START_STICKY
    }

    private fun startLanes() {
        // Lane A: Parallel per-venue discovery & immediate fast-path claiming
        discoveryJob = serviceScope.launch {
            try {
                repository.ensureSeeded()
                persistNegativeMemory()
                repository.log("scanner", "service_start", "3-lane scanner started (discovery / workers / timers)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "Scanner init error: ${e.message ?: e::class.java.simpleName}"
                _lastTickSummary.value = msg
                updateNotification(msg)
            }
            while (isActive) {
                try {
                    val settings = repository.settingsFlow.firstOrNull()
                    if (settings?.killSwitch == true) {
                        _lastTickSummary.value = "Paused — kill switch active"
                        updateNotification(_lastTickSummary.value)
                        delay(20_000L)
                        continue
                    }
                    runCatching { repository.ensureAuthorizationsAndRegistration(force = false) }
                    val summary = repository.runDiscoveryTick(forceFresh = false)
                    _lastTickSummary.value = summary
                    updateNotification(summary)
                    persistNegativeMemory()
                    if (summary.contains("claimed", ignoreCase = true) || summary.contains("Live", ignoreCase = true)) {
                        workWakeChannel.trySend(Unit)
                    }
                    val waitMs = repository.nextPollWakeupMs()
                    delay(waitMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val errMsg = "Discovery error (retrying in 20s): ${e.message ?: e::class.java.simpleName}"
                    _lastTickSummary.value = errMsg
                    updateNotification(errMsg)
                    runCatching { repository.log("scanner", "discovery_error", "error", e.message ?: e::class.java.simpleName) }
                    delay(20_000L)
                }
            }
        }

        // Lane B: Bounded concurrent worker pool (max 2 parallel) — never stalls Lane A discovery
        workerJob = serviceScope.launch {
            delay(1_500L)
            while (isActive) {
                try {
                    val settings = repository.settingsFlow.firstOrNull()
                    if (settings?.killSwitch == true || settings?.shadowMode == true || settings?.mode !in setOf(AgentMode.ACTIVE_SCAN, AgentMode.WORKING)) {
                        withTimeoutOrNull(15_000L) { workWakeChannel.receive() }
                        continue
                    }
                    val workerSummary = repository.runAutoWorkBatchNow(maxTasks = 4, checkBalance = false)
                    if (workerSummary.startsWith("Auto-worked") || workerSummary.startsWith("Auto-submitted")) {
                        _lastTickSummary.value = workerSummary
                        updateNotification(workerSummary)
                    }
                    withTimeoutOrNull(15_000L) { workWakeChannel.receive() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    runCatching { repository.log("scanner", "worker_lane_error", "error", e.message ?: e::class.java.simpleName) }
                    delay(15_000L)
                }
            }
        }

        // Lane C: Exact deadline scheduler for Owockibot 605s submit windows, assignments & Base USDC settlements
        timerJob = serviceScope.launch {
            delay(4_000L)
            while (isActive) {
                try {
                    val settings = repository.settingsFlow.firstOrNull()
                    if (settings?.killSwitch == true) {
                        delay(20_000L)
                        continue
                    }
                    val timerSummary = repository.runTimerAndSettlementTick(refreshWalletBalance = false)
                    if (timerSummary.isNotBlank()) {
                        _lastTickSummary.value = timerSummary
                        updateNotification(timerSummary)
                        if (timerSummary.contains("assignment(s) ready")) {
                            workWakeChannel.trySend(Unit)
                        }
                    }
                    val nextMs = repository.nextUrgentTimerWakeupMs()
                    delay(nextMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    runCatching { repository.log("scanner", "timer_lane_error", "error", e.message ?: e::class.java.simpleName) }
                    delay(20_000L)
                }
            }
        }
    }

    private fun stopScanner() {
        discoveryJob?.cancel()
        workerJob?.cancel()
        timerJob?.cancel()
        persistNegativeMemory()
        _isRunning.value = false
        _lastTickSummary.value = "Scanner stopped"
        serviceScope.launch {
            repository.log("scanner", "service_stop", "3-lane scanner stopped")
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BaseAgent Active Scanner",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live marketplace scan status while the node runs."
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AgentScannerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("BaseAgent • Base Mainnet")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        discoveryJob?.cancel()
        workerJob?.cancel()
        timerJob?.cancel()
        persistNegativeMemory()
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
