package com.rexy.knowme.data

import kotlin.math.roundToLong

/** Playback time is compressed. Real timestamps are interpolated only within a trip.
 * Every gap is an instantaneous cut. The timeline never invents a connecting road. */
internal class RoutePlayback(day: RouteDay) {
    val points = day.segments.flatten()
    val stops = points.indices.filter { points[it].stayEndMs != null }
    private val starts = LongArray(points.size + 1)
    private val connected = BooleanArray(points.size)
    val durationMs get() = starts.last()

    data class Frame(val index: Int, val next: Int, val fraction: Double, val timeMs: Long)

    init {
        var i = 0
        for (segment in day.segments) {
            for ((j, p) in segment.withIndex()) {
                val next = segment.getOrNull(j + 1)
                connected[i] = next != null
                val elapsed = (next?.timeMs ?: p.stayEndMs ?: p.timeMs) - p.timeMs
                // Give isolated samples and stops enough screen time to see their labels.
                val hold = when {
                    next != null -> (elapsed / 90).coerceIn(18L, 3_000L)
                    p.stayEndMs != null -> (elapsed / 600).coerceIn(900L, 2_500L)
                    segment.size == 1 -> 800L
                    else -> 180L
                }
                starts[i+1] = starts[i] + hold
                i++
            }
        }
    }

    fun startOf(index: Int) = starts[index]

    fun frame(positionMs: Long): Frame? {
        if (points.isEmpty()) return null
        val t = positionMs.coerceIn(0L,durationMs)
        val match = starts.binarySearch(t)
        val i = (if (match >= 0) match else -match - 2).coerceAtMost(points.lastIndex)
        val next = if (connected[i]) i + 1 else i
        val part = (t - starts[i]).toDouble() / (starts[i+1] - starts[i])
        val start = points[i].timeMs
        val end = points[i].stayEndMs ?: points[next].timeMs
        return Frame(i,next,part,start + ((end - start) * part).roundToLong())
    }
}
