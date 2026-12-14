package com.rexy.knowme.collector

import com.rexy.knowme.collector.UsageTimeline.Event
import com.rexy.knowme.collector.UsageTimeline.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenTimeTest {
    private fun duration(vararg events: Event) = ScreenTime.unlockedMs(events.toList(), 1000, 9000)

    @Test fun notificationsAndForegroundAppsDoNotEstablishAnUnlock() {
        assertNull(duration())
        assertNull(duration(Event(1300, Kind.ON), Event(1500, Kind.RESUME, "video"), Event(4000, Kind.OFF)))
        assertNull(duration(Event(1500, Kind.LOCK), Event(2000, Kind.ON)))
    }

    @Test fun midnightClipsOnlyAnEstablishedUnlock() {
        assertEquals(3000L, duration(Event(100, Kind.ON), Event(950, Kind.UNLOCK), Event(4000, Kind.LOCK)))
        assertNull(duration(Event(100, Kind.UNLOCK), Event(980, Kind.LOCK), Event(5000, Kind.OFF)))
        assertEquals(8000L, duration(Event(700, Kind.UNLOCK)))
    }

    @Test fun lockAndScreenOffEachEndAnIntervalAndWakeAloneDoesNotRestartOne() {
        assertEquals(3500L, duration(
            Event(1100, Kind.ON), Event(1500, Kind.UNLOCK), Event(3500, Kind.LOCK),
            Event(3700, Kind.OFF), Event(4000, Kind.ON), Event(5000, Kind.OFF),
            Event(6000, Kind.ON), Event(6200, Kind.UNLOCK), Event(7700, Kind.OFF)
        ))
    }

    @Test fun rebootForgetsAnEarlierUnlock() {
        assertEquals(1000L, duration(
            Event(2000, Kind.UNLOCK), Event(3000, Kind.REBOOT), Event(3500, Kind.ON),
            Event(4000, Kind.RESUME, "launcher")
        ))
    }

    @Test fun repeatsOutOfOrderAndOngoingUseCountOnce() {
        assertEquals(5000L, duration(
            Event(7900, Kind.UNLOCK), Event(2000, Kind.UNLOCK), Event(3000, Kind.UNLOCK),
            Event(2200, Kind.ON), Event(5000, Kind.LOCK), Event(7000, Kind.UNLOCK),
            Event(5000, Kind.LOCK), Event(9500, Kind.OFF)
        ))
    }

    @Test fun ignoresFutureEventsAndInvalidBounds() {
        assertNull(duration(Event(9000, Kind.UNLOCK)))
        assertNull(ScreenTime.unlockedMs(listOf(Event(3000, Kind.UNLOCK)), 4000, 4000))
    }
}
