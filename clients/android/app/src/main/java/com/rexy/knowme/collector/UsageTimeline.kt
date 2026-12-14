package com.rexy.knowme.collector

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Reconstruct one foreground app at a time, independent of Android and the upload queue. */
internal object UsageTimeline {
    private const val GRACE_MS = 2_000L
    private const val MIN_SESSION_MS = 1_000L
    private const val MAX_FRAGMENT_MS = 8 * 3_600_000L
    private val overlays = setOf(
        "com.xiaomi.subscreencenter", "com.android.systemui", "miui.systemui.plugin",
        "com.miui.aod", "com.miui.notification", "com.miui.rom",
        "com.lbe.security.miui", "com.miui.securityadd", "com.android.incallui"
    )
    private val launchers = setOf(
        "com.miui.home", "com.android.launcher", "com.android.launcher3", "com.mi.android.globallauncher"
    )

    enum class Kind { RESUME, PAUSE, OFF, ON, LOCK, UNLOCK, REBOOT }
    data class Event(val ms: Long, val kind: Kind, val pkg: String? = null, val activity: String? = null)
    data class Gap(val start: Long, val end: Long)
    data class Span(val pkg: String, val start: Long, val end: Long) {
        fun eventId(): String {
            val id = "usage2-$pkg-$start-$end"
            // The ingest schema rejects the entire batch for an ID longer than 128 characters.
            return if (id.length <= 128) id else "usage2-" + UUID.nameUUIDFromBytes(id.toByteArray())
        }
    }
    data class Scan(val spans: List<Span>, val cursor: Long, val supplementMs: Long = 0L)

    /** Replace only the *future* part of an effective pause on resume, extension or stop. */
    fun updateGaps(gaps: List<Gap>, now: Long, until: Long): List<Gap> {
        val past = gaps.filter { it.start < now }.map { Gap(it.start, minOf(it.end, now)) }.toMutableList()
        if (until > now) {
            val previous = past.lastOrNull()
            if (previous?.end == now) past[past.lastIndex] = Gap(previous.start, until)
            else past.add(Gap(now, until))
        }
        return past
    }

    /**
     * Events before [from] restore the state at the cursor, but output is always clipped
     * to [from, until). Replaying after a process restart therefore never resends an old prefix.
     */
    fun scan(
        events: List<Event>, from: Long, until: Long, gaps: List<Gap> = emptyList(),
        launcher: String? = null
    ): Scan {
        if (until <= from) return Scan(emptyList(), from)
        val spans = mutableListOf<Span>()
        val excluded = gaps.sortedBy { it.start }
        var active: String? = null
        var start = 0L
        var paused: Long? = null
        val resumed = mutableSetOf<String?>()
        var screenOff = false
        var locked = false
        var waitingForUnlock: Event? = null

        fun emit(pkg: String, left: Long, right: Long) {
            var s = left
            while (s < right) {
                val e = minOf(right, s + MAX_FRAGMENT_MS)
                spans.add(Span(pkg, s, e))
                s = e
            }
        }

        fun close(at: Long) {
            val pkg = active ?: return
            val end = paused ?: at
            active = null
            paused = null
            resumed.clear()
            // Apply the noise threshold to the original session, never to a clipped tail.
            if (end - start < MIN_SESSION_MS || end <= from) return
            var s = maxOf(from, start)
            for (gap in excluded) {
                if (gap.start >= end) break
                if (gap.end <= s) continue
                emit(pkg, s, gap.start)
                s = maxOf(s, gap.end)
            }
            emit(pkg, s, end)
        }

        for (event in events.sortedBy { it.ms }) {
            val (time, kind, pkg, activity) = event
            if (time >= until) break
            paused?.let { if (time - it > GRACE_MS) close(it) }
            // Process global events before package filtering. These often have no package
            // or originate from SystemUI, which itself is never a displayable app.
            when (kind) {
                Kind.OFF, Kind.LOCK, Kind.REBOOT -> {
                    close(time)
                    waitingForUnlock = null
                    when (kind) {
                        Kind.OFF -> screenOff = true
                        Kind.LOCK -> locked = true
                        else -> { screenOff = false; locked = false }
                    }
                }
                Kind.ON, Kind.UNLOCK -> {
                    if (kind == Kind.UNLOCK) locked = false
                    screenOff = false
                    // Some devices resume the underlying Activity just before they hide
                    // the keyguard. Start at unlock, never at the earlier hidden resume.
                    if (!locked) {
                        waitingForUnlock?.takeIf { time - it.ms <= GRACE_MS }?.let {
                            active = it.pkg
                            start = time
                            resumed.add(it.activity)
                        }
                        waitingForUnlock = null
                    }
                }
                Kind.RESUME -> {
                    if (pkg.isNullOrBlank() || pkg in overlays) continue
                    if (pkg != active) close(time)
                    waitingForUnlock = null
                    if (pkg == launcher || pkg in launchers) continue
                    if (screenOff || locked) {
                        waitingForUnlock = event
                        continue
                    }
                    if (active == null) {
                        active = pkg
                        start = time
                    }
                    resumed.add(activity)
                    paused = null
                }
                Kind.PAUSE -> {
                    if (waitingForUnlock?.pkg == pkg) waitingForUnlock = null
                    if (active == null || active != pkg) continue
                    if (activity == null) resumed.clear() else resumed.remove(activity)
                    if (resumed.isEmpty() && paused == null) paused = time
                }
            }
        }
        // A short, unresolved Activity transition must not count time after the pause.
        // Replay it next time so a same-app resume can still bridge the grace period.
        val pending = paused?.takeIf { until - it <= GRACE_MS }
        val cursor = when {
            active != null && (pending ?: until) - start < MIN_SESSION_MS -> start
            pending != null -> pending
            else -> until
        }
        close(until)
        return Scan(spans, maxOf(from, cursor))
    }

    fun hourly(spans: List<Span>, zone: ZoneId): List<Long> {
        val bins = MutableList(24) { 0L }
        for (span in spans) {
            var s = span.start
            while (s < span.end) {
                val time = Instant.ofEpochMilli(s).atZone(zone)
                val boundary = time.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant().toEpochMilli()
                val e = minOf(span.end, boundary)
                bins[time.hour] += e - s
                s = e
            }
        }
        return bins
    }
}
