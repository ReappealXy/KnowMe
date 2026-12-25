package com.rexy.knowme.ui

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.rexy.knowme.collector.UsageEventsTracker
import java.time.LocalDate
import java.time.ZoneId

/** Small local-only supplements which are not uploaded to the server. */
internal object LocalUsageInsights {
    /** Counts actual screen-unlock events for a day. It deliberately returns null when
     * Usage Access is unavailable, so zero is never presented as a confirmed count. */
    fun unlockCount(context: Context, date: LocalDate): Int? {
        if (android.os.Build.VERSION.SDK_INT < 28 || !UsageEventsTracker.isGranted(context)) return null
        val zone = ZoneId.systemDefault()
        val from = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return null
        return try {
            val events = manager.queryEvents(from, to) ?: return null
            val event = UsageEvents.Event()
            if (!events.hasNextEvent()) return null
            var count = 0
            while (events.hasNextEvent()) {
                if (!events.getNextEvent(event)) return null
                if (event.eventType == UsageEvents.Event.KEYGUARD_HIDDEN) count++
            }
            count
        } catch (_: RuntimeException) {
            null
        }
    }
}
