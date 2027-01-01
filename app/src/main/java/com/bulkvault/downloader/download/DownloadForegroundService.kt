package com.bulkvault.downloader.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.bulkvault.downloader.MainActivity
import com.bulkvault.downloader.model.DownloaderUiState
import com.bulkvault.downloader.model.formatSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class DownloadForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "bulkvault_downloads"
        private const val NOTIFICATION_ID = 4102
        const val ACTION_TOGGLE_PAUSE = "com.bulkvault.downloader.ACTION_TOGGLE_PAUSE"
        const val ACTION_CANCEL_ALL = "com.bulkvault.downloader.ACTION_CANCEL_ALL"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = DownloadEngine.getInstance(applicationContext)

        when (intent?.action) {
            ACTION_TOGGLE_PAUSE -> {
                engine.togglePause()
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ALL -> {
                engine.cancelAll()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        startForeground(NOTIFICATION_ID, buildNotification(engine.uiState.value))

        if (monitorJob?.isActive != true) {
            monitorJob = serviceScope.launch {
                val manager = getSystemService(NotificationManager::class.java)
                while (true) {
                    val state = engine.uiState.value
                    manager?.notify(NOTIFICATION_ID, buildNotification(state))
                    if (!state.isRunning) {
                        delay(1500)
                        if (!engine.uiState.value.isRunning) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                            stopSelf()
                            break
                        }
                    }
                    delay(1000)
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(state: DownloaderUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_TOGGLE_PAUSE
        }
        val pausePending = PendingIntent.getService(
            this,
            1,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = ACTION_CANCEL_ALL
        }
        val cancelPending = PendingIntent.getService(
            this,
            2,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val done = state.completedCount + state.skippedCount
        val total = state.totalFileCount
        val title = when {
            !state.isRunning -> "BulkVault • İndirme Tamamlandı ($done/$total)"
            state.isPaused -> "BulkVault • Duraklatıldı ($done/$total)"
            else -> "BulkVault • İndiriliyor ($done/$total)"
        }

        val subtitle = if (state.isRunning) {
            "${formatSpeed(state.totalSpeedBytesPerSec)} • ${state.activeCount} aktif • ${state.skippedCount} atlandı"
        } else {
            state.statusBanner
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openPending)
            .setOnlyAlertOnce(true)
            .setOngoing(state.isRunning)

        if (state.isRunning) {
            if (total > 0) {
                builder.setProgress(total, done, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            builder.addAction(
                0,
                if (state.isPaused) "Devam Et" else "Duraklat",
                pausePending
            )
            builder.addAction(0, "İptal", cancelPending)
        } else {
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "BulkVault İndirmeleri",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Gofile.io ve Bunkr toplu indirme ilerleme bildirimleri"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }
}
