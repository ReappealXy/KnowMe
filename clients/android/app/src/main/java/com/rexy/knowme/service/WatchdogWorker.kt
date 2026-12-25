package com.rexy.knowme.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.rexy.knowme.MainActivity
import com.rexy.knowme.R
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.ui.healthIssue
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.data.BatchUploader
import java.util.concurrent.TimeUnit

class WatchdogWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        val ctx = applicationContext
        // Always opportunistically scan UsageEvents and flush queued items even if FGS was stopped
        try {
            UsageEventsTracker.collectIncremental(ctx)
            BatchUploader.flushQueue(ctx, forceManual = false)
        } catch (_: Exception) {
        }

        if (Prefs.isTrackingEnabled(ctx) && !CollectorService.isRunning) {
            val hasBg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
            if (CollectorService.hasLocationPermission(ctx) && hasBg) {
                CollectorService.startSafely(ctx)
            } else {
                CollectorService.postResumePromptNotification(ctx)
            }
        }
        checkRecords(ctx)
        return Result.success()
    }

    private fun checkRecords(ctx: Context) {
        val notifications = ctx.getSystemService(NotificationManager::class.java) ?: return
        val state = ctx.getSharedPreferences("record_alert", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val (count,oldest) = QueueDb.get(ctx).getQueueStats()
        val active = Prefs.isTrackingEnabled(ctx) && !Prefs.isCurrentlyPaused(ctx)
        val fix = Prefs.getLastFixMs(ctx)
        val api = MobileApi(ctx)
        val problem = try {
            when {
                count > 0 && oldest > 0 && now-oldest > 30*60_000L -> "待上传记录已积压半小时"
                active && !UsageEventsTracker.isGranted(ctx) -> "手机使用情况权限未开启"
                active && CollectorService.isRunning && fix > 0 && now-fix > 30*60_000L -> "定位已超过半小时未更新"
                api.configured -> {
                    val (data,error) = api.status()
                    when {
                        data != null -> healthIssue(data,now)?.let { "小米健康同步需要检查" }
                        error?.contains("授权") == true -> "请检查服务器连接和手机授权"
                        else -> return // A short outage is not evidence that recording stopped.
                    }
                }
                else -> null
            }
        } finally { api.close() }
        val id = CollectorService.NOTIF_ID + 2
        if (problem == null) {
            notifications.cancel(id)
            state.edit().clear().apply()
            return
        }
        if (state.getString("issue",null) == problem && now-state.getLong("time",0L) < 6*3600_000L) return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx,
            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        CollectorService.ensureChannels(ctx,notifications)
        val open = PendingIntent.getActivity(ctx,id,Intent(ctx,MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(id,NotificationCompat.Builder(ctx, CollectorService.ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_pin).setContentTitle("KnowMe 记录检查")
            .setContentText(problem).setAutoCancel(true).setContentIntent(open).build())
        state.edit().putString("issue",problem).putLong("time",now).apply()
    }

    companion object {
        private const val WORK_NAME = "knowme_watchdog_15m"

        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(ctx.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}
