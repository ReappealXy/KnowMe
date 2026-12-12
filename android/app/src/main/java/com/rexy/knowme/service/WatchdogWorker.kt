package com.rexy.knowme.service

import android.Manifest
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
        return Result.success()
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
