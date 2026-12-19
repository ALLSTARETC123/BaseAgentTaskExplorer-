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
import com.example.domain.AgentRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * User-initiated foreground service (dataSync) allowing 60-120s active_scan polling
 * while the device is awake/plugged in. Always shows a persistent notification with Stop action.
 */
class AgentScannerService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    private lateinit var repository: AgentRepository

    companion object {
        private const val CHANNEL_ID = "baseagent_scanner_channel"
        private const val NOTIFICATION_ID = 8453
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
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopScanner()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification("BaseAgent active scan starting…"))
        if (loopJob?.isActive != true) {
            _isRunning.value = true
            loopJob = serviceScope.launch {
                try {
                    repository.ensureSeeded()
                    repository.log("scanner", "service_start", "foreground scanner started")
                } catch (e: kotlinx.coroutines.CancellationException) {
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
                            delay(30_000L)
                            continue
                        }
                        val summary = repository.runAutonomousCycle()
                        _lastTickSummary.value = summary
                        updateNotification(summary)
                        val refreshed = repository.settingsFlow.firstOrNull()
                        val baseSec = (refreshed?.scannerIntervalSec ?: 120).coerceIn(60, 900)
                        val idleSec = (refreshed?.idlePollIntervalSec ?: 900).coerceIn(baseSec, 1800)
                        val intervalSec = if ((refreshed?.consecutiveEmptyPolls ?: 0) >= 3) idleSec else baseSec
                        delay(intervalSec * 1000L)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val errMsg = "Cycle error (retrying in 60s): ${e.message ?: e::class.java.simpleName}"
                        _lastTickSummary.value = errMsg
                        updateNotification(errMsg)
                        runCatching { repository.log("scanner", "cycle_error", "error", e.message ?: e::class.java.simpleName) }
                        delay(60_000L)
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun stopScanner() {
        loopJob?.cancel()
        _isRunning.value = false
        _lastTickSummary.value = "Scanner stopped"
        serviceScope.launch {
            repository.log("scanner", "service_stop", "foreground scanner stopped")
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
        loopJob?.cancel()
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
