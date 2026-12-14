package com.rexy.knowme.data

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteHistoryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 13)
    private val history = RouteHistory(zone, today)
    private val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()
    private fun fix(seconds: Long, lat: Double = 30.0) =
        RoutePoint(midnight + seconds * 1000, lat, 120.0, "gcj02")

    @Test fun sevenLocalDaysIncludeEmptyDatesAndRespectMidnight() {
        val days = history.days(listOf(
            fix(-1), fix(0, 30.001), fix(1).copy(timeMs = history.untilMs),
            fix(1).copy(timeMs = history.fromMs - 1), fix(1).copy(timeMs = history.fromMs)
        ))
        assertEquals(List(7) { today.minusDays(it.toLong()) }, days.map { it.date })
        assertEquals(listOf(1, 1, 0, 0, 0, 0, 1), days.map { it.pointCount })
        assertNull(days[2].firstMs)
        assertNull(days[2].lastMs)
        assertEquals(0.0, days.sumOf { it.distanceMeters }, 0.0)
    }

    @Test fun springForwardWeekIsSevenCalendarDays() {
        val week = RouteHistory(ZoneId.of("America/New_York"), LocalDate.of(2026, 3, 10))
        assertEquals(167 * 3_600_000L, week.untilMs - week.fromMs)
    }

    @Test fun outOfOrderAndRepeatedSamplesCountOnlyOnce() {
        val start = fix(0).copy(label = "公园")
        val end = fix(90, 30.001)
        val day = history.days(listOf(end, start, start.copy(lat = 31.0))).first()
        assertEquals(listOf(listOf(start, end)), day.segments)
        assertEquals(111.2, day.distanceMeters, 0.2)
    }

    @Test fun jitterDoesNotAccumulateButShortStepsEventuallyDo() {
        val day = history.days(listOf(
            fix(0), fix(60, 30.00005), fix(120, 29.99992), fix(180, 30.00018).copy(accuracyM = 30.0),
            fix(240, 30.00007), fix(300, 30.00014), fix(360, 30.00015)
        )).first()
        assertEquals(2, day.pointCount)
        assertEquals(15.6, day.distanceMeters, 0.2)
        assertEquals(fix(0).timeMs, day.firstMs)
        assertEquals(fix(360).timeMs, day.lastMs)
    }

    @Test fun gapSpikeCoordinateChangeAndPrivacyBreakDoNotAddDistance() {
        val day = history.days(listOf(
            fix(0), fix(60, 30.001), fix(661, 30.002),
            fix(662, 31.0), fix(663, 30.002),
            fix(723, 30.003).copy(coordSys = "wgs84"),
            fix(783, 30.004).copy(coordSys = "wgs84", historyEpoch = 2L)
        )).first()
        assertEquals(listOf(2, 1, 1, 1, 1, 1), day.segments.map { it.size })
        assertEquals(111.2, day.distanceMeters, 0.2)
    }

    @Test fun invalidAndCoarseCoordinatesAreExcluded() {
        val day = history.days(listOf(
            fix(1, Double.NaN), fix(2, -91.0), fix(3).copy(lon = 181.0),
            fix(4, 0.0).copy(lon = 0.0), fix(5).copy(accuracyM = 150.0),
            fix(6).copy(accuracyM = -1.0), fix(7).copy(coordSys = "other")
        )).first()
        assertEquals(0, day.pointCount)
        assertEquals(0.0, day.distanceMeters, 0.0)
    }
}
