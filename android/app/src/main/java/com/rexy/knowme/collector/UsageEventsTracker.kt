package com.rexy.knowme.collector

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.QueueDb
import org.json.JSONObject
import java.util.Calendar

object UsageEventsTracker {
    // v2 cursor forces a one-time 24h backfill upon upgrading from v1.0.0 so today's full sessions are recovered
    private const val CURSOR_KEY = "android_usage_cursor_v2_ms"
    private const val MAX_SINGLE_SESSION_MS = 8 * 3600_000L
    private const val INTRA_APP_GRACE_MS = 2_000L

    // Secondary rear display (Xiaomi 17 Pro 背屏) & transient system UI overlays that must NEVER preempt main screen app
    private val OVERLAY_IGNORED_PKGS = setOf(
        "com.xiaomi.subscreencenter",
        "com.android.systemui",
        "miui.systemui.plugin",
        "com.miui.aod",
        "com.miui.notification",
        "com.miui.rom",
        "com.lbe.security.miui",
        "com.miui.securityadd",
        "com.android.incallui"
    )

    private val KNOWN_LAUNCHERS = setOf(
        "com.miui.home",
        "com.android.launcher",
        "com.android.launcher3",
        "com.mi.android.globallauncher"
    )

    data class SessionSpan(val pkg: String, val appName: String, val startMs: Long, val endMs: Long)

    fun isGranted(ctx: Context): Boolean {
        val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            ctx.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Parse UsageEvents accurately tracking (packageName, className) lifecycle transitions
     * so intra-app Activity switches (e.g. WeChat LauncherUI -> ChattingUI -> delayed LauncherUI.onStop)
     * and Xiaomi 17 Pro rear sub-screen refreshes never truncate foreground sessions.
     */
    private fun extractSessions(
        ctx: Context,
        fromMs: Long,
        toMs: Long,
        includeOngoingAtEnd: Boolean
    ): Pair<List<SessionSpan>, Long> {
        val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return Pair(emptyList(), toMs)
        val launcherPkg = resolveLauncherPackage(ctx)
        val labelCache = HashMap<String, String>()
        val rawEvents = usm.queryEvents(fromMs, toMs) ?: return Pair(emptyList(), toMs)
        val ev = UsageEvents.Event()

        var activePkg: String? = null
        var activeStartMs = 0L
        var pendingCloseMs = 0L
        val resumedClasses = HashSet<String>()
        val out = ArrayList<SessionSpan>()

        fun isLauncher(pkg: String): Boolean = pkg == launcherPkg || pkg in KNOWN_LAUNCHERS

        fun commitClose(endMs: Long) {
            val pkg = activePkg ?: return
            val sMs = activeStartMs
            activePkg = null
            activeStartMs = 0L
            pendingCloseMs = 0L
            resumedClasses.removeAll { it.startsWith("$pkg/") }
            val dur = endMs - sMs
            if (dur in 1_000L..MAX_SINGLE_SESSION_MS && !isLauncher(pkg) && pkg !in OVERLAY_IGNORED_PKGS) {
                val name = labelCache.getOrPut(pkg) { getAppLabel(ctx, pkg) }
                out.add(SessionSpan(pkg, name, sMs, endMs))
            }
        }

        while (rawEvents.hasNextEvent()) {
            rawEvents.getNextEvent(ev)
            val t = ev.timeStamp
            val pkg = ev.packageName ?: continue
            val clsKey = "$pkg/${ev.className ?: "_default_"}"

            // Flush expired pending close if time moved beyond grace window
            if (activePkg != null && pendingCloseMs > 0L && (t - pendingCloseMs) > INTRA_APP_GRACE_MS) {
                commitClose(pendingCloseMs)
            }

            // Ignore Xiaomi rear sub-screen & transient system overlays completely
            if (pkg in OVERLAY_IGNORED_PKGS) {
                continue
            }

            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (isLauncher(pkg)) {
                        // Returning to Home desktop closes whatever app was active
                        if (activePkg != null) {
                            commitClose(if (pendingCloseMs > 0L) pendingCloseMs else t)
                        }
                        resumedClasses.clear()
                    } else {
                        if (activePkg != null && activePkg != pkg) {
                            commitClose(if (pendingCloseMs > 0L) pendingCloseMs else t)
                        }
                        resumedClasses.add(clsKey)
                        if (activePkg == null) {
                            activePkg = pkg
                            activeStartMs = t
                        }
                        // Same app resumed another Activity within grace window -> cancel pending close!
                        pendingCloseMs = 0L
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    resumedClasses.remove(clsKey)
                    if (activePkg == pkg) {
                        val stillHasResumedActivity = resumedClasses.any { it.startsWith("$pkg/") }
                        if (!stillHasResumedActivity && pendingCloseMs == 0L) {
                            pendingCloseMs = t
                        }
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    if (activePkg != null) {
                        commitClose(if (pendingCloseMs > 0L) pendingCloseMs else t)
                    }
                    resumedClasses.clear()
                }
            }
        }

        // Handle end-of-window state
        var nextCursor = toMs
        if (activePkg != null) {
            if (pendingCloseMs > 0L && (toMs - pendingCloseMs) > INTRA_APP_GRACE_MS) {
                commitClose(pendingCloseMs)
            } else if (includeOngoingAtEnd) {
                commitClose(toMs)
            } else if (activeStartMs > fromMs) {
                // Keep cursor at open session's start so ongoing foreground session completes cleanly next tick
                nextCursor = activeStartMs
            }
        }

        return Pair(out, nextCursor)
    }

    @Synchronized
    fun collectIncremental(ctx: Context): Int {
        if (!isGranted(ctx) || Prefs.isCurrentlyPaused(ctx)) return 0

        val nowMs = System.currentTimeMillis()
        val qdb = QueueDb.get(ctx)
        val savedCursor = qdb.getCursor(CURSOR_KEY, 0L)
        val fromMs = if (savedCursor > 0L) maxOf(0L, savedCursor - 5_000L) else (nowMs - 24 * 3600_000L)
        if (nowMs <= fromMs + 1_000L) return 0

        val (sessions, nextCursor) = extractSessions(ctx, fromMs, nowMs, includeOngoingAtEnd = false)
        val toInsert = ArrayList<Triple<String, Long, JSONObject>>(sessions.size)
        val eventIds = ArrayList<String>(sessions.size)

        for (s in sessions) {
            val payload = JSONObject().apply {
                put("package", s.pkg)
                if (s.appName.isNotEmpty()) put("app_name", s.appName)
                put("start_ms", s.startMs)
                put("end_ms", s.endMs)
            }
            toInsert.add(Triple("phone.usage", s.startMs, payload))
            eventIds.add("usage2-${s.pkg}-${s.startMs}-${s.endMs}")
        }

        return qdb.enqueueEventsWithCursor(toInsert, eventIds, CURSOR_KEY, nextCursor)
    }

    /**
     * Live local preview for MainActivity so the user can compare against Xiaomi Digital Wellbeing on the spot.
     */
    fun getTodaySummaryText(ctx: Context): String {
        if (!isGranted(ctx)) return "今日亮屏统计：未授权使用情况访问"
        val startOfDay = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val nowMs = System.currentTimeMillis()
        val (sessions, _) = extractSessions(ctx, startOfDay, nowMs, includeOngoingAtEnd = true)
        if (sessions.isEmpty()) return "今日亮屏统计：0 分钟"

        var totalMs = 0L
        val byApp = HashMap<String, Long>()
        for (s in sessions) {
            val clippedStart = maxOf(startOfDay, s.startMs)
            val clippedEnd = minOf(nowMs, s.endMs)
            val dur = (clippedEnd - clippedStart).coerceAtLeast(0L)
            totalMs += dur
            val label = s.appName.ifEmpty { s.pkg }
            byApp[label] = (byApp[label] ?: 0L) + dur
        }
        val totalMin = (totalMs / 60_000L).toInt()
        val h = totalMin / 60
        val m = totalMin % 60
        val durTxt = if (h > 0) "${h}小时${m}分" else "${m}分钟"
        val top3 = byApp.entries.sortedByDescending { it.value }.take(3).joinToString(" · ") {
            val mins = (it.value / 60_000L).toInt()
            val th = mins / 60
            val tm = mins % 60
            val tStr = if (th > 0) "${th}h${tm}m" else "${tm}m"
            "${it.key} $tStr"
        }
        return "今日屏幕时长：$durTxt ($top3)"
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
    }
}
