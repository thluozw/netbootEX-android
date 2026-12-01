package com.thluozw.netbootEX.lan

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.thluozw.netbootEX.MainActivity
import com.thluozw.netbootEX.R
import com.thluozw.netbootEX.data.IsoRepository
import com.thluozw.netbootEX.data.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs a LAN import in a dataSync foreground service so a locked screen does not abort the transfer. */
@AndroidEntryPoint
class LanImportService : Service() {
    @Inject lateinit var isoRepository: IsoRepository
    @Inject lateinit var settingsRepository: SettingsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Mutex()
    private var pendingCommands = 0
    private val jobs = ConcurrentHashMap<String, Job>()

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(ChannelId, getString(R.string.lan_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.lan_channel_description)
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val importId = intent?.getStringExtra(ExtraImportId) ?: return START_NOT_STICKY
        pendingCommands++
        scope.launch {
            commands.withLock {
                try {
                    when (intent.action) {
                        ActionStart -> startImport(importId, intent)
                        ActionCancel -> cancelImport(importId)
                    }
                } finally {
                    pendingCommands--
                    stopIfIdle()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        scope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        jobs.values.forEach { it.cancel() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startImport(importId: String, intent: Intent) {
        if (jobs[importId]?.isActive == true) return
        val protocol = LanProtocol.fromWireValue(intent.getStringExtra(ExtraProtocol).orEmpty()) ?: return
        val target = LanTarget(
            protocol = protocol,
            host = intent.getStringExtra(ExtraHost).orEmpty(),
            port = intent.getIntExtra(ExtraPort, protocol.defaultPort),
            username = intent.getStringExtra(ExtraUsername).orEmpty(),
            password = intent.getStringExtra(ExtraPassword).orEmpty(),
            path = intent.getStringExtra(ExtraPath).orEmpty(),
        )
        val remotePath = intent.getStringExtra(ExtraRemotePath).orEmpty()
        startAsForeground(importId, 0, 0, verifying = false)
        val job = scope.launch {
            val progressJob = launch {
                isoRepository.importProgress.collect { progress ->
                    val current = progress[importId] ?: return@collect
                    updateNotification(importId, current.bytes, current.total, current.verifying)
                }
            }
            try {
                val connections = settingsRepository.settings.first().downloadConnections
                isoRepository.importFromLan(target, remotePath, importId, connections)
                terminalNotification(importId, success = true)
            } catch (_: CancellationException) {
                notificationManager.cancel(importId.notificationId())
            } catch (error: Exception) {
                // The repository already persisted the Failed state for this asset.
                val duplicate = error is IllegalArgumentException && error.message == "image_already_exists"
                terminalNotification(importId, success = false, duplicate = duplicate)
            } finally {
                progressJob.cancel()
            }
        }
        jobs[importId] = job
        job.invokeOnCompletion {
            scope.launch {
                commands.withLock {
                    jobs.remove(importId, job)
                    stopIfIdle()
                }
            }
        }
    }

    private suspend fun cancelImport(importId: String) {
        val job = jobs.remove(importId) ?: return
        job.cancelAndJoin()
        notificationManager.cancel(importId.notificationId())
    }

    private fun stopIfIdle() {
        if (jobs.isEmpty() && pendingCommands == 0) {
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    private fun startAsForeground(importId: String, transferred: Long, total: Long, verifying: Boolean) {
        ServiceCompat.startForeground(
            this,
            importId.notificationId(),
            buildNotification(importId, transferred, total, verifying),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
    }

    private fun updateNotification(importId: String, transferred: Long, total: Long, verifying: Boolean) {
        notificationManager.notify(importId.notificationId(), buildNotification(importId, transferred, total, verifying))
    }

    private fun buildNotification(importId: String, transferred: Long, total: Long, verifying: Boolean = false): Notification {
        val percent = if (total > 0) ((transferred * 100) / total).toInt() else 0
        return NotificationCompat.Builder(this, ChannelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(if (verifying) R.string.state_verifying else R.string.lan_import_running))
            .setContentText(if (total > 0) getString(R.string.transfer_progress, formatBytes(transferred), formatBytes(total)) else null)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, total <= 0)
            .setContentIntent(mainPendingIntent())
            .addAction(0, getString(R.string.cancel), servicePendingIntent(ActionCancel, importId))
            .build()
    }

    private fun terminalNotification(importId: String, success: Boolean, duplicate: Boolean = false) {
        val title = when {
            success -> R.string.import_complete
            duplicate -> R.string.image_already_exists
            else -> R.string.lan_import_failed
        }
        notificationManager.notify(
            importId.notificationId(),
            NotificationCompat.Builder(this, ChannelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(title))
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent())
                .build(),
        )
    }

    private fun mainPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun servicePendingIntent(action: String, importId: String): PendingIntent = PendingIntent.getService(
        this,
        importId.hashCode() xor action.hashCode(),
        serviceIntent(this, action, importId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private val notificationManager get() = getSystemService(NotificationManager::class.java)

    companion object {
        private const val ChannelId = "lan_imports"
        private const val ActionStart = "com.thluozw.netbootEX.lan.START"
        private const val ActionCancel = "com.thluozw.netbootEX.lan.CANCEL"
        private const val ExtraImportId = "import_id"
        private const val ExtraProtocol = "protocol"
        private const val ExtraHost = "host"
        private const val ExtraPort = "port"
        private const val ExtraPath = "path"
        private const val ExtraUsername = "username"
        private const val ExtraPassword = "password"
        private const val ExtraRemotePath = "remote_path"

        fun start(context: Context, target: LanTarget, remotePath: String, importId: String) {
            context.startForegroundService(
                serviceIntent(context, ActionStart, importId)
                    .putExtra(ExtraProtocol, target.protocol.name)
                    .putExtra(ExtraHost, target.host)
                    .putExtra(ExtraPort, target.port)
                    .putExtra(ExtraPath, target.path)
                    .putExtra(ExtraUsername, target.username)
                    .putExtra(ExtraPassword, target.password)
                    .putExtra(ExtraRemotePath, remotePath),
            )
        }

        fun cancel(context: Context, importId: String) {
            context.startService(serviceIntent(context, ActionCancel, importId))
        }

        private fun serviceIntent(context: Context, action: String, importId: String): Intent =
            Intent(context, LanImportService::class.java)
                .setAction(action)
                .putExtra(ExtraImportId, importId)

        private fun String.notificationId(): Int = hashCode() and Int.MAX_VALUE

        private fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KiB", "MiB", "GiB", "TiB")
            var value = bytes.toDouble()
            var unit = -1
            while (value >= 1024 && unit < units.lastIndex) {
                value /= 1024
                unit++
            }
            return "%.1f %s".format(value, units[unit])
        }
    }
}
