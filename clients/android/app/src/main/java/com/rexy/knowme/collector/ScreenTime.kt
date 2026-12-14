package com.rexy.knowme.collector

import com.rexy.knowme.collector.UsageTimeline.Kind

/** Conservative estimate from system display/keyguard events, independent of app sessions. */
internal object ScreenTime {
    fun unlockedMs(events: List<UsageTimeline.Event>, start: Long, end: Long): Long? {
        if (end <= start) return null
        var since: Long? = null
        var total = 0L

        fun close(at: Long) {
            since?.let { total += (at - maxOf(start, it)).coerceAtLeast(0L) }
            since = null
        }

        // Replay earlier events so an unlock spanning midnight starts counting at midnight.
        for ((time, kind) in events.sortedBy { it.ms }) {
            if (time >= end) break
            when (kind) {
                // Android can report KEYGUARD_HIDDEN without a separate SCREEN_INTERACTIVE.
                Kind.UNLOCK -> if (since == null) since = time
                Kind.LOCK, Kind.OFF, Kind.REBOOT -> close(time)
                // A wake can be just a lock-screen notification. Never infer an unlock.
                Kind.ON, Kind.RESUME, Kind.PAUSE -> Unit
            }
        }
        close(end)
        return total.takeIf { it > 0L }
    }
}
