package com.rexy.knowme.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class RoutePoint(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val coordSys: String,
    val accuracyM: Double? = null,
    val label: String = "",
    internal val historyEpoch: Long = 1L,
    // Only the server identifies actual stays. A lone local fix has no dwell time.
    val stayEndMs: Long? = null
) {
    internal fun isUsable(): Boolean =
        lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0) &&
            (coordSys == "gcj02" || coordSys == "wgs84") &&
            (accuracyM == null || accuracyM in 0.0..100.0)
}

/** Segments can contain a single fix. Never draw or count the gap between segments. */
data class RouteDay(
    val date: LocalDate,
    val segments: List<List<RoutePoint>>,
    val distanceMeters: Double,
    val pointCount: Int,
    val firstMs: Long?,
    val lastMs: Long?
)

/** One local calendar window for both SQLite retention and UI grouping, including DST. */
internal class RouteHistory(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val today: LocalDate = LocalDate.now(zone)
) {
    val fromMs = today.minusDays(6).atStartOfDay(zone).toInstant().toEpochMilli()
    val untilMs = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun days(points: List<RoutePoint>): List<RouteDay> {
        val byDate = points.asSequence()
            .filter { it.timeMs in fromMs until untilMs && it.isUsable() }
            .sortedBy { it.timeMs }
            .distinctBy { it.timeMs }
            .groupBy { Instant.ofEpochMilli(it.timeMs).atZone(zone).toLocalDate() }
        return List(7) { index ->
            val date = today.minusDays(index.toLong())
            summarize(date, byDate[date].orEmpty())
        }
    }

    private fun summarize(date: LocalDate, fixes: List<RoutePoint>): RouteDay {
        val segments = mutableListOf<MutableList<RoutePoint>>()
        var meters = 0.0
        var previous: RoutePoint? = null
        for (fix in fixes) {
            val last = previous
            previous = fix
            if (last == null || disconnected(last, fix)) {
                segments.add(mutableListOf(fix))
                continue
            }
            // Check continuity against the last sample, but measure movement from
            // the last displayed point so that small steps can accumulate.
            val segment = segments.last()
            val anchor = segment.last()
            val step = distance(anchor, fix)
            if (step < maxOf(12.0, anchor.accuracyM ?: 0.0, fix.accuracyM ?: 0.0)) continue
            meters += step
            segment.add(fix)
        }
        return RouteDay(date, segments, meters, segments.sumOf { it.size },
            fixes.firstOrNull()?.timeMs, fixes.lastOrNull()?.timeMs)
    }

    private fun disconnected(a: RoutePoint, b: RoutePoint): Boolean {
        val gapMs = b.timeMs - a.timeMs
        if (gapMs > 10 * 60_000L || a.coordSys != b.coordSys || a.historyEpoch != b.historyEpoch) return true
        // Allow fast trains and noisy nearby fixes, but never sum a coordinate jump.
        return distance(a, b) > maxOf(100.0, gapMs / 1000.0 * 100.0)
    }

    private fun distance(a: RoutePoint, b: RoutePoint): Double {
        val dLat = sin(Math.toRadians(b.lat - a.lat) / 2)
        val dLon = sin(Math.toRadians(b.lon - a.lon) / 2)
        val h = dLat * dLat + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * dLon * dLon
        return 2 * 6_371_000.0 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
