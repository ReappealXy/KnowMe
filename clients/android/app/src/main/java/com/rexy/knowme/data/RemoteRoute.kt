package com.rexy.knowme.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** The private server already cleaned and optionally road-matched these features. */
internal object RemoteRoute {
    fun parse(date: LocalDate, body: String): RouteDay {
        try {
            val parser = JSONTokener(body)
            val root = parser.nextValue() as? JSONObject ?: invalid()
            require(parser.nextClean() == '\u0000' && root.opt("type") == "FeatureCollection")
            val features = root.getJSONArray("features")
            val coordSys = if (root.has("coord_sys")) root.getString("coord_sys") else "gcj02"
            require(coordSys == "gcj02" || coordSys == "wgs84")
            val segments = mutableListOf<List<RoutePoint>>()
            var meters = 0.0
            var lastMs: Long? = null
            for (i in 0 until features.length()) {
                val feature = features.getJSONObject(i)
                require(feature.opt("type") == "Feature")
                val geometry = feature.getJSONObject("geometry")
                val coords = geometry.getJSONArray("coordinates")
                val props = feature.getJSONObject("properties")
                val start = props.timestamp("start_ms")
                val end = props.timestamp("end_ms")
                require(end >= start)
                lastMs = maxOf(lastMs ?: end, end)
                when (geometry.opt("type")) {
                    "LineString" -> {
                        require(props.opt("seg_type") == "trip" && coords.length() >= 2)
                        // The desktop timeline distributes the trip's elapsed time
                        // evenly over vertices. GeoJSON has no per-fix timestamps.
                        val lastIndex = coords.length() - 1
                        val line = List(coords.length()) { index ->
                            val offset = ((end - start).toDouble() * index / lastIndex).roundToLong()
                            coords.getJSONArray(index).point(start + offset, coordSys)
                        }
                        segments.add(line)
                        meters += if (props.isNull("distance_m")) {
                            line.zipWithNext(::distanceMeters).sum()
                        } else {
                            number(props.get("distance_m")).also { require(it >= 0.0) }
                        }
                        require(meters.isFinite())
                    }
                    "Point" -> {
                        val fallback = when (props.opt("seg_type")) {
                            "stay" -> "停留"
                            "brief_stop" -> "短暂停留"
                            else -> invalid()
                        }
                        val name = if (props.isNull("place_name")) "" else props.get("place_name") as? String ?: invalid()
                        val point = coords.point(start, coordSys, name.trim().ifEmpty { fallback })
                        segments.add(listOf(point.copy(stayEndMs = end)))
                    }
                    else -> invalid()
                }
            }
            segments.sortBy { it.first().timeMs }
            return RouteDay(date, segments, meters, segments.sumOf { it.size },
                segments.firstOrNull()?.first()?.timeMs, lastMs)
        } catch (_: JSONException) {
            // Some JSON parser messages contain the source document, including positions.
            invalid()
        }
    }

    private fun JSONObject.timestamp(key: String): Long {
        val value = number(get(key))
        require(value in 0.0..253402300799999.0 && value == value.toLong().toDouble())
        return value.toLong()
    }

    private fun JSONArray.point(time: Long, coordSys: String, label: String = ""): RoutePoint {
        require(length() == 2)
        val lon = number(get(0))
        val lat = number(get(1))
        require(lon in -180.0..180.0 && lat in -90.0..90.0)
        return RoutePoint(time, lat, lon, coordSys, label = label)
    }

    private fun number(value: Any?): Double =
        (value as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: invalid()

    private fun invalid(): Nothing = throw IllegalArgumentException("轨迹格式不正确")

    // Older reports may not include a distance. Measure only within one feature.
    private fun distanceMeters(a: RoutePoint, b: RoutePoint): Double {
        val lat = sin(Math.toRadians(b.lat - a.lat) / 2)
        val lon = sin(Math.toRadians(b.lon - a.lon) / 2)
        val h = lat * lat + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * lon * lon
        return 2 * 6_371_000.0 * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }
}
