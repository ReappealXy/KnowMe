package com.rexy.knowme.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rexy.knowme.MainActivity
import com.rexy.knowme.Prefs
import com.rexy.knowme.R
import com.rexy.knowme.collector.AmapLocationTracker
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.data.BatchUploader
import com.rexy.knowme.data.QueueDb
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class CollectorService : Service() {

    companion object {
        private const val TAG = "KnowMeService"
        const val CHANNEL_ID = "knowme_collector_channel"
        const val ALERT_CHANNEL_ID = "knowme_alert_channel"
        const val NOTIF_ID = 202612

        const val ACTION_START = "com.rexy.knowme.ACTION_START"
        const val ACTION_STOP = "com.rexy.knowme.ACTION_STOP"
        const val ACTION_SYNC_NOW = "com.rexy.knowme.ACTION_SYNC_NOW"
        const val ACTION_REFRESH_PAUSE = "com.rexy.knowme.ACTION_REFRESH_PAUSE"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun hasLocationPermission(ctx: Context): Boolean {
            val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            return fine || coarse
        }

        fun startSafely(ctx: Context, action: String = ACTION_START): Boolean {
            if (!hasLocationPermission(ctx)) return false
            return try {
                val intent = Intent(ctx, CollectorService::class.java).apply { this.action = action }
                ContextCompat.startForegroundService(ctx, intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start foreground service from current context: ${e.message}")
                postResumePromptNotification(ctx)
                false
            }
        }

        fun postResumePromptNotification(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            ensureChannels(ctx, nm)
            val pi = PendingIntent.getActivity(
                ctx, 1,
                Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_pin)
                .setContentTitle("KnowMe 待恢复运行")
                .setContentText("点击打开应用以恢复后台位置与使用时长记录")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            try {
                nm.notify(NOTIF_ID + 1, n)
            } catch (_: SecurityException) {
            }
        }

        private fun ensureChannels(ctx: Context, nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ongoing = NotificationChannel(
                    CHANNEL_ID,
                    "KnowMe 常驻采集状态",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "静默显示今日采集点数与待上传队列"
                    setShowBadge(false)
                }
                val alert = NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "KnowMe 运行中断提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
                nm.createNotificationChannel(ongoing)
                nm.createNotificationChannel(alert)
            }
        }
    }

    private var locationTracker: AmapLocationTracker? = null
    private val workerPool = Executors.newSingleThreadScheduledExecutor()
    private var periodicFuture: ScheduledFuture<*>? = null
    private var lastUsageScanMs = 0L

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null) ensureChannels(this, nm)
        WatchdogWorker.schedule(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val act = intent?.action ?: ACTION_START
        if (act == ACTION_STOP) {
            Prefs.setTrackingEnabled(this, false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (!hasLocationPermission(this)) {
            Log.w(TAG, "Location permission missing; stopping CollectorService safely")
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildOngoingNotification()
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
            postResumePromptNotification(this)
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        Prefs.setTrackingEnabled(this, true)

        if (locationTracker == null) {
            locationTracker = AmapLocationTracker(this) {
                refreshNotification()
                val (qCount, _) = QueueDb.get(this).getQueueStats()
                if (qCount >= 30) {
                    workerPool.execute {
                        BatchUploader.flushQueue(this)
                        refreshNotification()
                    }
                }
            }.also {
                it.start(NOTIF_ID, notif)
            }
        }

        if (periodicFuture == null || periodicFuture?.isCancelled == true) {
            periodicFuture = workerPool.scheduleWithFixedDelay(
                { runBackgroundTick(forceManual = false) },
                15L,
                120L,
                TimeUnit.SECONDS
            )
        }

        when (act) {
            ACTION_SYNC_NOW -> {
                BatchUploader.resetBackoff()
                workerPool.execute { runBackgroundTick(forceManual = true) }
            }
            ACTION_REFRESH_PAUSE -> {
                locationTracker?.refreshPauseState()
                refreshNotification()
            }
        }

        return START_STICKY
    }

    private fun runBackgroundTick(forceManual: Boolean) {
        try {
            // Auto-resume if timed pause expired
            locationTracker?.refreshPauseState()

            val now = System.currentTimeMillis()
            val usageInterval = if (UsageAssistService.connected != null) 120_000L else 15 * 60_000L
            if (forceManual || now - lastUsageScanMs >= usageInterval) {
                UsageEventsTracker.collectIncremental(this)
                lastUsageScanMs = now
            }

            BatchUploader.flushQueue(this, forceManual = forceManual)
            refreshNotification()
        } catch (e: Exception) {
            Log.w(TAG, "Background tick error: ${e.message}")
        }
    }

    private fun buildOngoingNotification(): Notification {
        val qdb = QueueDb.get(this)
        val todayFixes = qdb.getTodayFixCount(todayStartMs())
        val (queued, _) = qdb.getQueueStats()
        val lastSyncMs = Prefs.getLastSyncOkMs(this)
        val syncPart = if (lastSyncMs > 0) {
            "同步 " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(lastSyncMs))
        } else {
            "待首次同步"
        }

        val modeTitle = when {
            Prefs.isCurrentlyPaused(this) -> {
                val until = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(Prefs.getPausedUntilMs(this)))
                "KnowMe 已暂停 (至 $until)"
            }
            Prefs.getMotionMode(this) == "stationary_sleep" -> "KnowMe 静止省电休眠中"
            else -> "KnowMe 正在记录你的一天"
        }

        val text = "今日 $todayFixes 点 · 队列 $queued 条 · $syncPart"

        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin)
            .setContentTitle(modeTitle)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun refreshNotification() {
        if (!isRunning) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIF_ID, buildOngoingNotification())
        } catch (_: SecurityException) {
        }
    }

    private fun stopSelfCleanly() {
        isRunning = false
        periodicFuture?.cancel(false)
        periodicFuture = null
        locationTracker?.stop()
        locationTracker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        periodicFuture?.cancel(false)
        locationTracker?.stop()
        locationTracker = null
        workerPool.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun todayStartMs(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}
