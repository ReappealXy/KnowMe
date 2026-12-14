package com.rexy.knowme.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.widget.FrameLayout
import com.amap.api.maps.AMap
import com.amap.api.maps.AMapOptions
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.CoordinateConverter
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.TextureMapView
import com.amap.api.maps.model.BitmapDescriptor
import com.amap.api.maps.model.BitmapDescriptorFactory
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.PolylineOptions
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.RoutePlayback
import com.rexy.knowme.data.RoutePoint
import kotlin.math.abs

/** Owns one visible AMap instance. No location layer, route search or navigation session. */
internal class NativeRouteMap(
    private val host: FrameLayout,
    private val select: (Int) -> Unit,
    private val loaded: () -> Unit,
    private val failed: () -> Unit
) {
    private val c: Context get() = host.context
    private var view: TextureMapView? = null
    private var map: AMap? = null
    private var cursor: Marker? = null
    private var coords = emptyList<LatLng>()
    private var bounds: LatLngBounds? = null
    private var resumed = false
    private var ready = false
    private var disposed = false
    private val pins = mutableMapOf<Pair<String,Int>,BitmapDescriptor>()
    private val timeout = Runnable { if (!ready && !disposed) failed() }

    // Some devices do not ship a compatible native ABI. Keep the offline chart usable.
    private inline fun safely(block: () -> Unit) {
        if (disposed) return
        try { block() }
        catch (_: Exception) { failed() }
        catch (_: LinkageError) { failed() }
    }

    /** Called only after the user has accepted the map notice. */
    fun open(day: RouteDay, frame: RoutePlayback.Frame) = safely {
        MapsInitializer.updatePrivacyShow(c.applicationContext,true,true)
        MapsInitializer.updatePrivacyAgree(c.applicationContext,true)
        MapsInitializer.setProtocol(MapsInitializer.HTTPS)
        MapsInitializer.initialize(c.applicationContext)
        val options = AMapOptions().zoomControlsEnabled(false)
            .camera(CameraPosition.fromLatLngZoom(convert(day.segments.first { it.isNotEmpty() }.first()),15f))
        val surface = object : TextureMapView(c,options) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
                }
                return super.dispatchTouchEvent(ev)
            }
        }
        view = surface
        host.addView(surface,FrameLayout.LayoutParams(FULL,FULL))
        surface.onCreate(null)
        val engine = checkNotNull(surface.map)
        map = engine
        engine.mapType = AMap.MAP_TYPE_NORMAL
        engine.showBuildings(true)
        engine.showMapText(true)
        engine.uiSettings.apply {
            isScaleControlsEnabled = true
            isZoomControlsEnabled = false
            isZoomGesturesEnabled = true
            isScrollGesturesEnabled = true
            isTiltGesturesEnabled = false
            isRotateGesturesEnabled = false
            isMyLocationButtonEnabled = false
        }
        engine.setOnMarkerClickListener { marker ->
            if (!disposed) (marker.`object` as? Int)?.let(select)
            true
        }
        engine.setOnMapLoadedListener {
            host.post {
                if (!disposed && !ready) {
                    host.removeCallbacks(timeout)
                    ready = true
                    loaded()
                    overview()
                }
            }
        }
        host.postDelayed(timeout,15_000L)
        surface.onResume()
        resumed = true
        draw(day,frame)
    }

    private val converter by lazy { CoordinateConverter(c.applicationContext).from(CoordinateConverter.CoordType.GPS) }

    private fun convert(p: RoutePoint): LatLng {
        val position = LatLng(p.lat,p.lon)
        if (p.coordSys == "gcj02" || !CoordinateConverter.isAMapDataAvailable(p.lat,p.lon)) return position
        return checkNotNull(converter.coord(position).convert())
    }

    fun draw(day: RouteDay, frame: RoutePlayback.Frame) = safely {
        val engine = map ?: return
        engine.clear()
        cursor = null
        val coordsBuilder = ArrayList<LatLng>(day.pointCount)
        val area = LatLngBounds.Builder()
        var number = 0
        for (segment in day.segments) {
            val path = segment.map { p ->
                val position = convert(p)
                val index = coordsBuilder.size
                coordsBuilder.add(position)
                area.include(position)
                if (p.stayEndMs != null) {
                    number++
                    addPin(position,index,number.toString(),0xFFD66A15.toInt(),4f)
                } else if (segment.size == 1) {
                    addPin(position,index,"",jade,3f)
                }
                position
            }
            if (path.size < 2) continue
            fun stroke(color: Int, dp: Int, layer: Float) {
                engine.addPolyline(PolylineOptions().addAll(path).color(color).width(c.dp(dp).toFloat())
                    .lineCapType(PolylineOptions.LineCapType.LineCapRound)
                    .lineJoinType(PolylineOptions.LineJoinType.LineJoinRound).zIndex(layer))
            }
            stroke(0xF5FFFFFF.toInt(),9,0f)
            stroke(0xFF1263CB.toInt(),6,1f)
            stroke(0xFF4299FF.toInt(),3,2f)
        }
        coords = coordsBuilder
        if (coords.isEmpty()) return
        bounds = area.build()
        val a = coords.first()
        val b = coords.last()
        if (coords.size == 1 || (abs(a.latitude - b.latitude) < .00015 && abs(a.longitude - b.longitude) < .00015)) {
            addPin(a,0,if (coords.size == 1) "点" else "起终",jade,6f)
        } else {
            addPin(a,0,"起",jade,6f)
            addPin(b,coords.lastIndex,"终",0xFFDE4947.toInt(),6f)
        }
        cursor = engine.addMarker(MarkerOptions().position(coords[frame.index]).anchor(.5f,.5f)
            .icon(icon("",0xFF1161E3.toInt())).zIndex(9f))
        cursor?.setClickable(false)
        move(frame)
        if (ready) overview()
    }

    private fun addPin(pos: LatLng, index: Int, text: String, color: Int, layer: Float) {
        map?.addMarker(MarkerOptions().position(pos).anchor(.5f,if (text.isEmpty()) .5f else 1f)
            .icon(icon(text,color)).zIndex(layer))?.setObject(index)
    }

    /** Cached marker artwork. Place names are shown in the app, outside the SDK. */
    private fun icon(text: String, color: Int) = pins.getOrPut(text to color) {
        val density = c.resources.displayMetrics.density
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textSize = 12f * density
            textAlign = Paint.Align.CENTER
        }
        val dot = text.isEmpty()
        val width = if (dot) c.dp(26) else maxOf(c.dp(30),pen.measureText(text).toInt()+c.dp(14))
        val height = if (dot) c.dp(26) else c.dp(37)
        val bmp = Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val x = width/2f
        if (dot) {
            pen.color = color
            pen.alpha = 60
            canvas.drawCircle(x,x,x,pen)
            pen.color = Color.WHITE
            canvas.drawCircle(x,x,8*density,pen)
            pen.color = color
            canvas.drawCircle(x,x,5.5f*density,pen)
        } else {
            val h = 29*density
            pen.color = Color.WHITE
            canvas.drawRoundRect(0f,0f,width.toFloat(),h,h/2,h/2,pen)
            pen.strokeWidth = 6*density
            canvas.drawLine(x,h-2*density,x,height.toFloat(),pen)
            pen.color = color
            pen.strokeWidth = 3*density
            canvas.drawLine(x,h-3*density,x,height.toFloat(),pen)
            canvas.drawRoundRect(2*density,2*density,width-2*density,h-2*density,h/2,h/2,pen)
            pen.color = Color.WHITE
            canvas.drawText(text,x,(h-pen.ascent()-pen.descent())/2,pen)
        }
        checkNotNull(BitmapDescriptorFactory.fromBitmap(bmp))
    }

    fun move(frame: RoutePlayback.Frame) = safely {
        val a = coords.getOrNull(frame.index) ?: return
        val b = coords.getOrNull(frame.next) ?: return
        val t = frame.fraction
        cursor?.position = if (a == b) a else LatLng(
            a.latitude + (b.latitude - a.latitude) * t,
            a.longitude + (b.longitude - a.longitude) * t)
    }

    fun overview() = safely {
        val box = bounds ?: return
        val ne = box.northeast
        val sw = box.southwest
        val update = if (ne.latitude - sw.latitude < .001 && ne.longitude - sw.longitude < .001) {
            CameraUpdateFactory.newLatLngZoom(coords.first(),16f)
        } else {
            val padding = minOf(c.dp(52),host.width / 4,host.height / 4)
            CameraUpdateFactory.newLatLngBounds(box,host.width,host.height,padding)
        }
        map?.moveCamera(update)
    }

    fun focus(index: Int) = safely {
        val point = coords.getOrNull(index) ?: return
        map?.animateCamera(CameraUpdateFactory.newLatLngZoom(point,16f))
    }

    fun destroy() {
        if (disposed) return
        disposed = true
        host.removeCallbacks(timeout)
        val surface = view
        view = null
        cursor = null
        map = null
        if (surface != null) {
            if (resumed) runCatching { surface.onPause() }
            runCatching { surface.onDestroy() }
            host.removeView(surface)
        }
        pins.values.forEach { runCatching { it.recycle() } }
        pins.clear()
    }
}
