package com.rexy.knowme.data

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteRouteTest {
    private val date = LocalDate.of(2026, 12, 13)

    private fun collection(vararg features: String) =
        """{"type":"FeatureCollection","coord_sys":"gcj02","features":[${features.joinToString()}]}"""

    private val trip = """
        {"type":"Feature",
         "geometry":{"type":"LineString","coordinates":[[120,30],[120.00001,30],[120.001,30]]},
         "properties":{"seg_type":"trip","start_ms":1000,"end_ms":1801000,
                       "road_matched":true,"duration_s":1800,"distance_m":123.5}}
    """.trimIndent()

    private val stay = """
        {"type":"Feature",
         "geometry":{"type":"Point","coordinates":[121,31]},
         "properties":{"seg_type":"stay","place_name":"示例地点","start_ms":2000000,"end_ms":2600000}}
    """.trimIndent()

    @Test fun preservesServerVerticesAndTripDistanceWithoutLocalFiltering() {
        val day = RemoteRoute.parse(date, collection(stay, trip))
        assertEquals(date, day.date)
        assertEquals(listOf(3, 1), day.segments.map { it.size })
        assertEquals(4, day.pointCount)
        assertEquals(123.5, day.distanceMeters, 0.0)
        assertEquals(listOf(1000L, 901000L, 1801000L), day.segments.first().map { it.timeMs })
        assertEquals(RoutePoint(2000000, 31.0, 121.0, "gcj02", label = "示例地点", stayEndMs = 2600000), day.segments.last().single())
        assertEquals(1000L, day.firstMs)
        assertEquals(2600000L, day.lastMs)
    }

    @Test fun missingDistanceIsEstimatedWithinTheLineOnly() {
        val first = trip.replace("123.5", "null")
        val second = trip.replace("120", "118").replace("123.5", "0")
        val day = RemoteRoute.parse(date, collection(first, second))
        assertEquals(2, day.segments.size)
        assertEquals(96.3, day.distanceMeters, 0.2)
    }

    @Test fun unnamedBriefStopIsIndependentAndIncludesTheEndTime() {
        val brief = stay.replace("stay", "brief_stop").replace("\"示例地点\"", "null")
        val day = RemoteRoute.parse(date, collection(brief))
        assertEquals("短暂停留", day.segments.single().single().label)
        assertEquals(2600000L, day.segments.single().single().stayEndMs)
        assertEquals(0.0, day.distanceMeters, 0.0)
        assertEquals(2000000L, day.firstMs)
        assertEquals(2600000L, day.lastMs)
    }

    @Test fun emptyCollectionIsAValidDay() {
        val day = RemoteRoute.parse(date, """{"type":"FeatureCollection","features":[]}""")
        assertEquals(0, day.pointCount)
        assertEquals(0.0, day.distanceMeters, 0.0)
        assertNull(day.firstMs)
        assertNull(day.lastMs)
    }

    @Test fun rejectsBrokenOrPartialReportsWithoutExposingLocations() {
        for (body in listOf(
            """{"detail":"error"}""", collection(stay).dropLast(2), collection(trip) + "trailing",
            collection(stay, trip.replace("123.5", "-1")),
            collection(stay.replace("121,31", "121,91")),
            collection(stay.replace("2600000", "100")),
            collection(trip.replace("LineString", "Polygon")),
            collection(trip.replace("[120,30],[120.00001,30],", "")),
            collection(trip.replace("start_ms", "missing"))
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { RemoteRoute.parse(date, body) }
            assertFalse(error.message.orEmpty().contains("示例地点"))
            assertNull(error.cause)
        }
    }
}
