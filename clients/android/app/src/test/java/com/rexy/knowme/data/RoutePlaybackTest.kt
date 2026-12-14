package com.rexy.knowme.data

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class RoutePlaybackTest {
    private fun point(t: Long, stop: Long? = null) =
        RoutePoint(t,31.0,121.0,"gcj02",stayEndMs=stop)
    private fun timeline(vararg segments: List<RoutePoint>) = RoutePlayback(
        RouteDay(LocalDate.of(2026,12,14),segments.toList(),0.0,segments.sumOf { it.size },null,null))

    @Test fun midpointFollowsOriginalTimeAndSeeksBothWays() {
        val r = timeline(listOf(point(10_000),point(190_000),point(280_000)))
        val middle = r.frame(r.startOf(1) / 2)!!
        assertEquals(0,middle.index)
        assertEquals(1,middle.next)
        assertEquals(.5,middle.fraction,1e-8)
        assertEquals(100_000,middle.timeMs)
        assertEquals(280_000,r.frame(Long.MAX_VALUE)!!.timeMs)
        assertEquals(10_000,r.frame(-1)!!.timeMs)
        assertEquals(1,r.frame(r.startOf(1))!!.index)
    }

    @Test fun noAnimationAcrossGapsEvenWithAnIsolatedPoint() {
        val r = timeline(listOf(point(1),point(1000)),listOf(point(200_000)),
            listOf(point(500_000),point(520_000)))
        for (index in 1..2) {
            val last = r.frame(r.startOf(index+1)-1)!!
            assertEquals(index,last.index)
            assertEquals(index,last.next)
            assertEquals(r.points[index].timeMs,last.timeMs)
            assertEquals(index+1,r.frame(r.startOf(index+1))!!.index)
        }
        assertTrue(r.stops.isEmpty())
    }

    @Test fun staysAreStationaryAndTheirTimeIsCompressed() {
        val r = timeline(listOf(point(0,3_600_000)),listOf(point(4_000_000,4_100_000)))
        assertTrue(r.durationMs < 6_000)
        assertEquals(listOf(0,1),r.stops)
        val mid = r.frame(r.startOf(1)/2)!!
        assertEquals(mid.index,mid.next)
        assertEquals(1_800_000,mid.timeMs)
        assertEquals(4_100_000,r.frame(r.durationMs)!!.timeMs)
    }

    @Test fun emptyRepeatedAndSingleTimestampsAreSafe() {
        assertNull(timeline().frame(0))
        assertEquals(123,timeline(listOf(point(123))).frame(9000)!!.timeMs)
        val r = timeline(emptyList(),listOf(point(1000),point(1000)))
        assertTrue(r.startOf(1)>0)
        assertEquals(1,r.frame(r.durationMs)!!.index)
    }
}
