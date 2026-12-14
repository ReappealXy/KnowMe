package com.rexy.knowme.collector

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageTimeline.Gap
import com.rexy.knowme.collector.UsageTimeline.Kind
import com.rexy.knowme.data.QueueDb
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

object UsageEventsTracker {
    // Reuse the existing cursor. A v2 cursor at an unfinished session's start is the first unsent ms.
    private const val CURSOR_KEY = "android_usage_cursor_v2_ms"
    private const val DAY_MS = 24 * 3_600_000L
    private const val GAP_KEY = "usage_exclusions"
    private val gapLock = Any()

    data class SessionSpan(val pkg: String, val appName: String, val startMs: Long, val endMs: Long)
    data class TodayUsage(val totalMs: Long, val apps: List<Pair<String, Long>>, val hourlyMs: List<Long>)
    data class Comparison(
        val knowMe: TodayUsage?,
        val systemApps: List<Pair<String, Long>>?,
        val unlockedMs: Long?,
        val systemStartMs: Long?,
        val supplementMs: Long = 0L
    )

    fun isGranted(ctx: Context): Boolean {
        val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return false
        return try {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) ==
                AppOpsManager.MODE_ALLOWED
        } catch (_: SecurityException) {
            false
        }
    }

    private fun gapPrefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("knowme_usage", Context.MODE_PRIVATE)

    // Store boundaries only. The OS retains UsageEvents even while our collector is paused.
    private fun gaps(ctx: Context): List<Gap> = synchronized(gapLock) {
        val saved = gapPrefs(ctx).getStringSet(GAP_KEY, null)
        if (saved != null) {
            saved.map {
                Gap(it.substringBefore(':').toLong(), it.substringAfter(':').toLong())
            }.sortedBy { it.start }
        } else {
            // Upgrade: previous builds stored just the end of a fixed 30-minute pause.
            val until = Prefs.getPausedUntilMs(ctx)
            when {
                !Prefs.isTrackingEnabled(ctx) -> listOf(Gap(0L, Long.MAX_VALUE))
                until > 0 -> listOf(Gap(until - 30 * 60_000L, until))
                else -> emptyList()
            }
        }
    }

    private fun saveGaps(ctx: Context, gaps: List<Gap>) {
        gapPrefs(ctx).edit().putStringSet(GAP_KEY, gaps.map { "${it.start}:${it.end}" }.toSet()).apply()
    }

    private fun changeGap(ctx: Context, until: Long) = synchronized(gapLock) {
        val now = System.currentTimeMillis()
        WindowHistory.close(ctx, now)
        saveGaps(ctx, UsageTimeline.updateGaps(gaps(ctx), now, until))
    }

    fun recordPause(ctx: Context, untilMs: Long) {
        changeGap(ctx, if (Prefs.isTrackingEnabled(ctx)) untilMs else Long.MAX_VALUE)
    }

    fun recordTracking(ctx: Context, enabled: Boolean) {
        changeGap(ctx, if (enabled) Prefs.getPausedUntilMs(ctx) else Long.MAX_VALUE)
    }

    private fun midnight(ms: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

    private fun readEvents(
        ctx: Context, fromMs: Long, untilMs: Long, zone: ZoneId
    ): List<UsageTimeline.Event>? {
        if (!isGranted(ctx)) return null
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return null
        val events = ArrayList<UsageTimeline.Event>()
        try {
            // A RESUME may precede both midnight and the last scan. Read enough context
            // to restore it, but never enqueue any time before the persisted cursor.
            val lookback = midnight(fromMs, zone) - DAY_MS
            val raw = usm.queryEvents(lookback, untilMs) ?: return null
            val ev = UsageEvents.Event()
            while (raw.hasNextEvent()) {
                if (!raw.getNextEvent(ev)) return null
                val kind = when (ev.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> Kind.RESUME
                    UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> Kind.PAUSE
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> Kind.OFF
                    UsageEvents.Event.SCREEN_INTERACTIVE -> Kind.ON
                    UsageEvents.Event.KEYGUARD_SHOWN -> Kind.LOCK
                    UsageEvents.Event.KEYGUARD_HIDDEN -> Kind.UNLOCK
                    UsageEvents.Event.DEVICE_SHUTDOWN, UsageEvents.Event.DEVICE_STARTUP -> Kind.REBOOT
                    else -> continue
                }
                events.add(UsageTimeline.Event(ev.timeStamp, kind, ev.packageName, ev.className))
            }
        } catch (_: RuntimeException) {
            // Revoked access, user still locked, or system service unavailable. Don't advance the cursor.
            return null
        }
        return events
    }

    private fun combined(ctx: Context, events: List<UsageTimeline.Event>, from: Long, until: Long,
                         incremental: Boolean = false): UsageTimeline.Scan {
        val excluded = gaps(ctx)
        val base = UsageTimeline.scan(events, from, until, excluded, resolveLauncherPackage(ctx))
        val end = if (incremental) base.cursor else until
        val extra = WindowHistory.read(ctx, from, end)
        return UsageSupplement.merge(base, extra, from, end, excluded)
    }

    private fun query(ctx: Context, fromMs: Long, untilMs: Long, zone: ZoneId,
                      incremental: Boolean = false): UsageTimeline.Scan? {
        val events = readEvents(ctx, fromMs, untilMs, zone) ?: return null
        return combined(ctx, events, fromMs, untilMs, incremental)
    }

    @Synchronized
    fun collectIncremental(ctx: Context): Int {
        if (!Prefs.isTrackingEnabled(ctx) || Prefs.isCurrentlyPaused(ctx) || !isGranted(ctx)) return 0
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val qdb = QueueDb.get(ctx)
        val saved = qdb.getCursor(CURSOR_KEY)
        val from = if (saved > 0) saved else minOf(now - DAY_MS, midnight(now, zone))
        if (from >= now) return 0
        val scan = query(ctx, from, now, zone, incremental = true) ?: return 0
        val labels = mutableMapOf<String, String>()
        val events = scan.spans.map { s ->
            val name = labels.getOrPut(s.pkg) { getAppLabel(ctx, s.pkg) }
            val payload = JSONObject().apply {
                put("package", s.pkg)
                if (name.isNotEmpty()) put("app_name", name)
                put("start_ms", s.start)
                put("end_ms", s.end)
            }
            Triple("phone.usage", s.start, payload)
        }
        val added = qdb.enqueueEventsWithCursor(events, scan.spans.map { it.eventId() }, CURSOR_KEY, scan.cursor)
        qdb.pruneWindows(minOf(scan.cursor, midnight(now, zone)))
        // Keep today's exclusions for local totals, plus anything not committed to the queue yet.
        synchronized(gapLock) {
            val all = gaps(ctx)
            val retained = all.filter { it.end > minOf(scan.cursor, midnight(now, zone)) }
            if (all.size != retained.size) saveGaps(ctx, retained)
        }
        return added
    }

    private fun summarize(scan: UsageTimeline.Scan, zone: ZoneId, label: (String) -> String): TodayUsage {
        val hourly = UsageTimeline.hourly(scan.spans, zone)
        val apps = scan.spans.groupBy { it.pkg }.map { (pkg, rows) ->
            label(pkg).ifEmpty { pkg } to rows.sumOf { it.end - it.start }
        }.sortedByDescending { it.second }
        return TodayUsage(hourly.sum(), apps, hourly)
    }

    fun todayUsage(ctx: Context): TodayUsage? {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val scan = query(ctx, midnight(now, zone), now, zone) ?: return null
        return summarize(scan, zone) { getAppLabel(ctx, it) }
    }

    private fun systemUsage(
        ctx: Context, start: Long, now: Long, label: (String) -> String
    ): SystemUsage.Ranking? {
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return null
        val buckets = try {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, now)
                ?.filterNot { it.packageName == UsageSupplement.REAR }?.map {
                SystemUsage.Bucket(it.packageName.orEmpty(), it.firstTimeStamp, it.lastTimeStamp, it.totalTimeInForeground)
            } ?: return null
        } catch (_: RuntimeException) {
            return null
        }
        return SystemUsage.ranking(buckets, start, now, label)
    }

    /** Local comparison only. System app totals may overlap and include launcher and paused use. */
    fun todayComparison(ctx: Context): Comparison {
        if (!isGranted(ctx)) return Comparison(null, null, null, null)
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val start = midnight(now, zone)
        val labels = mutableMapOf<String, String>()
        fun label(pkg: String) = labels.getOrPut(pkg) { getAppLabel(ctx, pkg) }
        // An empty, successful query is a valid zero for KnowMe. A failed query stays null.
        val events = readEvents(ctx, start, now, zone)
        val combined = events?.let { combined(ctx, it, start, now) }
        val local = combined?.let { summarize(it, zone, ::label) }
        val unlocked = events?.let { ScreenTime.unlockedMs(it, start, now) }
        val system = systemUsage(ctx, start, now, ::label)
        return Comparison(local, system?.apps, unlocked, system?.start, combined?.supplementMs ?: 0L)
    }

    fun getTodaySummaryText(ctx: Context): String {
        if (!isGranted(ctx)) return "今日亮屏统计：未授权使用情况访问"
        val usage = todayUsage(ctx) ?: return "今日屏幕时长：暂时无法读取"
        val mins = usage.totalMs / 60_000L
        val duration = if (mins >= 60) "${mins / 60}小时${mins % 60}分" else "${mins}分钟"
        val top = usage.apps.take(3).joinToString(" · ") { (name, ms) ->
            val m = ms / 60_000L
            if (m >= 60) "$name ${m / 60}h${m % 60}m" else "$name ${m}m"
        }
        return "今日屏幕时长：$duration" + if (top.isEmpty()) "" else " ($top)"
    }

    private fun resolveLauncherPackage(ctx: Context): String? = try {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        ctx.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
    } catch (_: Exception) {
        null
    }

    private fun getAppLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
    } catch (_: PackageManager.NameNotFoundException) {
        ""
    } catch (_: SecurityException) {
        ""
    }
}
