package com.rexy.knowme.collector

import com.rexy.knowme.collector.UsageTimeline.Event
import com.rexy.knowme.collector.UsageTimeline.Gap
import com.rexy.knowme.collector.UsageTimeline.Kind
import com.rexy.knowme.collector.UsageTimeline.Span
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageTimelineTest {
    private val hour = 3_600_000L
    private val zone = ZoneId.of("Asia/Shanghai")
    private val midnight = LocalDate.of(2026, 12, 13).atStartOfDay(zone).toInstant().toEpochMilli()
    private fun resume(time: Long, pkg: String = "video", activity: String? = null) =
        Event(time, Kind.RESUME, pkg, activity)

    @Test fun allScansOfRunningAppAddUpExactlyOnceIncludingTheLastFraction() {
        val events = listOf(resume(0), Event(25_123, Kind.PAUSE, "video"))
        var cursor = 0L
        val spans = mutableListOf<Span>()
        for (until in listOf(700L, 10_000L, 10_000L, 20_000L, 25_000L, 25_400L, 30_000L)) {
            val scan = UsageTimeline.scan(events, cursor, until)
            assertTrue(scan.cursor >= cursor)
            assertTrue(scan.spans.all { it.start >= cursor && it.end <= scan.cursor })
            cursor = scan.cursor
            spans.addAll(scan.spans)
        }
        assertEquals(30_000L, cursor)
        assertEquals(25_123L, spans.sumOf { it.end - it.start })
        assertEquals(listOf(10_000L, 20_000L, 25_000L, 25_123L), spans.map { it.end })
    }

    @Test fun longSessionIsSplitInsteadOfDiscardedAndMidnightIsClipped() {
        val events = listOf(resume(midnight - hour / 2))
        val start = midnight - hour / 2
        val end = midnight + 10 * hour
        val upload = UsageTimeline.scan(events, start, end)
        assertEquals(2, upload.spans.size)
        assertEquals(end - start, upload.spans.sumOf { it.end - it.start })
        val today = UsageTimeline.scan(events, midnight, end)
        val hourly = UsageTimeline.hourly(today.spans, zone)
        assertEquals(List(10) { hour } + List(14) { 0L }, hourly)
        assertEquals(10 * hour, hourly.sum())
    }

    @Test fun duplicateAndOutOfOrderEventsAndOverlappingActivitiesDoNotDoubleCount() {
        val events = listOf(
            resume(1000, activity = "first"), resume(1000, activity = "first"),
            Event(4000, Kind.PAUSE, "video", "first"), resume(3000, activity = "second"),
            resume(5000, "com.xiaomi.subscreencenter"), resume(6000, "com.android.systemui"),
            resume(9000, "chat"), Event(9500, Kind.PAUSE, "video", "second"),
            resume(11_000, "home")
        )
        val scan = UsageTimeline.scan(events, 0, 20_000, launcher = "home")
        assertEquals(listOf(Span("video", 1000, 9000), Span("chat", 9000, 11_000)), scan.spans)
    }

    @Test fun pendingActivityTransitionDoesNotCountPastPauseAndCanStillResume() {
        val first = listOf(resume(500), Event(4000, Kind.PAUSE, "video"))
        val pending = UsageTimeline.scan(first, 0, 4500)
        assertEquals(4000L, pending.cursor)
        assertEquals(listOf(Span("video", 500, 4000)), pending.spans)
        assertTrue(UsageTimeline.scan(first, pending.cursor, 9000).spans.isEmpty())
        val resumed = UsageTimeline.scan(first + resume(5500), pending.cursor, 9000)
        assertEquals(listOf(Span("video", 4000, 9000)), resumed.spans)
        val afterGap = UsageTimeline.scan(first + resume(6500), pending.cursor, 9000)
        assertEquals(listOf(Span("video", 6500, 9000)), afterGap.spans)
    }

    @Test fun anonymousAndSystemLockEventsOverrideOverlayFiltering() {
        val events = listOf(
            resume(0), Event(3000, Kind.OFF), resume(3100),
            Event(3200, Kind.LOCK, "com.android.systemui"), Event(4500, Kind.ON),
            resume(4600), Event(6100, Kind.PAUSE, "video"), Event(6800, Kind.UNLOCK), resume(7100),
            Event(9100, Kind.LOCK, "com.android.systemui"), Event(9800, Kind.UNLOCK),
            resume(10_000), Event(12_000, Kind.REBOOT)
        )
        assertEquals(listOf(Span("video", 0, 3000), Span("video", 7100, 9100),
            Span("video", 10_000, 12_000)), UsageTimeline.scan(events, 0, 20_000).spans)
    }

    @Test fun resumeJustBeforeUnlockStartsAtUnlockAndCannotRestoreAStaleApp() {
        val events = listOf(
            Event(1000, Kind.LOCK), resume(1200), Event(5400, Kind.UNLOCK),
            Event(8000, Kind.LOCK), resume(8800), Event(9200, Kind.UNLOCK),
            Event(12_000, Kind.OFF)
        )
        assertEquals(listOf(Span("video", 9200, 12_000)), UsageTimeline.scan(events, 0, 20_000).spans)
    }

    @Test fun timedAndManualPauseBoundariesSurviveResumeAndLaterUpload() {
        var gaps = UsageTimeline.updateGaps(emptyList(), 2000, 9000)
        gaps = UsageTimeline.updateGaps(gaps, 4500, 0)
        gaps = UsageTimeline.updateGaps(gaps, 8000, 9000)
        gaps = UsageTimeline.updateGaps(gaps, 12_000, Long.MAX_VALUE)
        assertEquals(listOf(Gap(2000, 4500), Gap(8000, 9000), Gap(12_000, Long.MAX_VALUE)), gaps)
        val events = listOf(resume(0), resume(3000, "chat"))
        val paused = UsageTimeline.scan(events, 0, 15_000, gaps)
        assertEquals(listOf(Span("video", 0, 2000), Span("chat", 4500, 8000),
            Span("chat", 9000, 12_000)), paused.spans)
        gaps = UsageTimeline.updateGaps(gaps, 15_000, 0)
        val upload = UsageTimeline.scan(events, 0, 20_000, gaps)
        assertEquals(paused.spans + Span("chat", 15_000, 20_000), upload.spans)
    }

    @Test fun hourBinsUseLocalTimeIncludingRepeatedHours() {
        val ny = ZoneId.of("America/New_York")
        val start = LocalDate.of(2026, 11, 1).atStartOfDay(ny).toInstant().toEpochMilli()
        val hourly = UsageTimeline.hourly(listOf(Span("chat", start + hour / 2, start + 4 * hour)), ny)
        assertEquals(24, hourly.size)
        assertEquals(listOf(hour / 2, hour * 2, hour), hourly.take(3))
        assertEquals(7 * hour / 2, hourly.sum())
    }

    @Test fun eventIdsStayDeterministicAndFitServerLimit() {
        assertEquals("usage2-video-1000-2000", Span("video", 1000, 2000).eventId())
        val long = Span("com." + "a".repeat(140), midnight, midnight + hour)
        assertTrue(long.eventId().length <= 128)
        assertEquals(long.eventId(), long.copy().eventId())
        assertTrue(long.eventId() != long.copy(start = midnight + 1).eventId())
    }
}
