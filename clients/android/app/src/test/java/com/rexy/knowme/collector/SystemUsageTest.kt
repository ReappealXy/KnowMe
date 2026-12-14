package com.rexy.knowme.collector

import com.rexy.knowme.collector.SystemUsage.Bucket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SystemUsageTest {
    private fun rank(vararg rows: Bucket) = SystemUsage.ranking(rows.toList(), 1000, 9000) { it }

    @Test fun rejectsMixedDayBucketsEvenWhenTheyEndToday() {
        val yesterday = Bucket("video", 500, 8000, 5500)
        assertNull(rank(yesterday))
        val current = rank(yesterday, Bucket("video", 1300, 8500, 900))!!
        assertEquals(1300L, current.start)
        assertEquals(listOf("video" to 900L), current.apps)
    }

    @Test fun repeatedCumulativeSnapshotsCountOncePerPackage() {
        val older = Bucket("chat", 1000, 5000, 1600)
        val latest = Bucket("chat", 1000, 8500, 2500)
        val result = rank(latest, older, latest, Bucket("video", 1000, 9000, 2900))!!
        assertEquals(listOf("video" to 2900L, "chat" to 2500L), result.apps)
    }

    @Test fun disjointBucketsForOneAppCountOnceEachEvenWithRepeatedSnapshots() {
        val first = Bucket("chat", 1000, 3500, 1200)
        val second = Bucket("chat", 3500, 5500, 800)
        val third = Bucket("chat", 6000, 9000, 950)
        val result = rank(third, second, first, first, third.copy(end = 8000, foreground = 450))!!
        assertEquals(1000L, result.start)
        assertEquals(listOf("chat" to 2950L), result.apps)
    }

    @Test fun labelsMayMatchAndMissingLabelsFallBackToThePackage() {
        val rows = listOf(
            Bucket("a", 1200, 8000, 700), Bucket("b", 1700, 8500, 500),
            Bucket("com.miui.home", 1600, 8000, 350)
        )
        val result = SystemUsage.ranking(rows, 1000, 9000) { if (it.length == 1) "视频" else "" }!!
        assertEquals(1200L, result.start)
        assertEquals(listOf("视频" to 700L, "视频" to 500L, "com.miui.home" to 350L), result.apps)
    }

    @Test fun unavailableOrInvalidDataIsNotAZeroMinuteReading() {
        assertNull(rank())
        assertNull(rank(Bucket("a", 1000, 9001, 300), Bucket("", 1000, 2000, 200),
            Bucket("b", 1000, 9000, 0), Bucket("c", 7000, 9000, 3000),
            Bucket("d", 5000, 2000, 150), Bucket("e", 1000, 9000, -1)))
    }
}
