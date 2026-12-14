package com.rexy.knowme.collector

import com.rexy.knowme.collector.UsageTimeline.Gap
import com.rexy.knowme.collector.UsageTimeline.Scan
import com.rexy.knowme.collector.UsageTimeline.Span
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class UsageSupplementTest {
    private val wx = UsageSupplement.WECHAT
    private val dy = UsageSupplement.DOUYIN
    private fun base(vararg s: Span) = Scan(s.toList(), 20_000)
    private fun merge(b: Scan, vararg s: Span) = UsageSupplement.merge(b,s.toList(),0,20_000,emptyList())

    @Test fun nativeUsageWinsAndDuplicatesDoNotAddTime() {
        val a = Span(wx,1_000,8_000)
        val b = Span("third",9_000,12_000)
        val visit = Span(wx,1_000,13_000)
        val result = merge(base(a,b),visit,visit)
        assertEquals(listOf(a,Span(wx,8_000,9_000),b,Span(wx,12_000,13_000)),result.spans)
        assertEquals(2_000,result.supplementMs)
        assertEquals(12_000,result.spans.sumOf { it.end-it.start })
    }

    @Test fun clipsGapsAndBothBoundaries() {
        val result = UsageSupplement.merge(base(),listOf(Span(dy,0,40_000)),4_000,18_000,
            listOf(Gap(3_000,6_000), Gap(9_000,11_000),Gap(10_000,12_000)))
        assertEquals(listOf(Span(dy,6_000,9_000),Span(dy,12_000,18_000)),result.spans)
    }

    @Test fun chronologicalNoOverlapEvenWhenTargetsChange() {
        val r = merge(base(),Span(dy,3500,5000),Span(wx,1000,4000),Span(dy,1000,2000))
        assertEquals(listOf(Span(wx,1000,4000),Span(dy,4000,5000)),r.spans)
        assertEquals(4_000,r.supplementMs)
    }

    @Test fun incrementalCursorNeverReplaysAPrefix() {
        val extras = listOf(Span(wx,200,7300))
        val first = UsageSupplement.merge(Scan(listOf(),4100),extras,0,4100,emptyList())
        val next = UsageSupplement.merge(base(),extras,first.cursor,20_000,emptyList())
        assertEquals(7100,first.supplementMs + next.supplementMs)
        assertEquals(first.spans.last().end,next.spans.first().start)
    }

    @Test fun clockCrossesMidnightWithoutDuplicatingYesterday() {
        val zone = ZoneId.of("Asia/Shanghai")
        val midnight = LocalDate.of(2026,12,14).atStartOfDay(zone).toInstant().toEpochMilli()
        val rows = listOf(Span(wx,midnight-2000,midnight+7000))
        val scan = UsageSupplement.merge(Scan(emptyList(),midnight+7000),rows,midnight,midnight+7000,emptyList())
        assertEquals(7000,UsageTimeline.hourly(scan.spans,zone)[0])
        assertEquals(7000,scan.supplementMs)
    }

    @Test fun excludesRearOtherPackagesAndTransientOverlays() {
        val t = WindowVisits()
        t.window(wx,100,1,1,0)
        assertNull(t.window(dy,500,2,2,1))
        assertNull(t.window(UsageSupplement.REAR,600,3,3,0))
        assertNull(t.window("overlay",700,7,1,0))
        assertEquals(Span(wx,100,5000),t.window("launcher",5000,5,5,0))
        assertNull(t.pending(7000))
        assertEquals(0,merge(base(),Span(UsageSupplement.REAR,0,4000)).supplementMs)
    }

    @Test fun activeForMoreThanFiveMinutesAndEndsAtLock() {
        val t = WindowVisits()
        t.window(dy,1_000,5,5,0)
        val spans = (1..30).mapNotNull { t.checkpoint(1_000+it*15_000L,5) }
        val tail = t.close(456_000)!!
        assertEquals(455_000,spans.sumOf { it.end-it.start }+tail.end-tail.start)
        assertNull(t.pending(800_000))
        assertNull(t.window(wx,454_000,10,10,0))
        assertNull(t.active)
    }

    @Test fun missingFocusCannotAccumulateForHours() {
        val t=WindowVisits()
        t.window(wx,0,1,1,0)
        assertEquals(Span(wx,0,15000),t.checkpoint(7200000,8))
        assertNull(t.active)
    }

    @Test fun noDoubleCountUnderRandomOverlaps() {
        val random = kotlin.random.Random(42)
        repeat(100) {
            val base = base(Span("music",9,21),Span("video",40,47))
            val gaps = listOf(Gap(26,31),Gap(53,61))
            val extras = List(25) {
                val pos=random.nextLong(0,70)
                Span(if(random.nextBoolean()) wx else dy,pos,pos+random.nextLong(1,12))
            }
            val result=UsageSupplement.merge(base,extras,0,70,gaps)
            val actual=result.spans.flatMap { (it.start until it.end).toList() }
            val expected=(0L until 70L).filter { n ->
                base.spans.any { n in it.start until it.end } ||
                    (extras.any { n in it.start until it.end } && gaps.none { n in it.start until it.end })
            }
            assertEquals(expected,actual)
        }
    }
}
