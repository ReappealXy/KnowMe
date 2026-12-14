package com.rexy.knowme.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.RoutePoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.cos

private val green = Color.rgb(0, 118, 95)
private val muted = Color.rgb(79, 104, 98)
private fun View.sp(value: Float) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

private fun Paint.centerBaseline(y: Float) = y - (ascent() + descent()) / 2f

class RouteChart(context: Context) : View(context) {
    var onPoint: ((Int) -> Unit)? = null
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        textAlign = Paint.Align.CENTER
    }
    private val clock = DateTimeFormatter.ofPattern("HH:mm")
    private var route: RouteDay? = null
    private var points = emptyList<RoutePoint>()
    private val line = Path()
    private var xy = FloatArray(0)
    private var selection = -1
    private var nextPoint = -1
    private var fraction = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tapped = -1

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        bind(null)
    }

    fun bind(day: RouteDay?, selected: Int = -1) {
        if (route !== day) {
            route = day
            points = day?.segments?.flatten().orEmpty()
            xy = FloatArray(points.size * 2)
            project()
        }
        selection = if (selected in points.indices) selected else -1
        nextPoint = selection
        fraction = 0f
        isClickable = points.isNotEmpty()
        isFocusable = isClickable
        contentDescription = if (points.isEmpty()) "这天还没有轨迹" else buildString {
            append("轨迹，共 ${points.size} 个点。")
            points.getOrNull(selection)?.let {
                val time = Instant.ofEpochMilli(it.timeMs).atZone(ZoneId.systemDefault()).format(clock)
                append("已选第 ${selection + 1} 个点，$time ${it.label}。")
            }
            if (points.size > 1) append("点按查看下一个点。")
        }
        invalidate()
    }

    fun move(index: Int, next: Int, progress: Double) {
        if (index !in points.indices || next !in points.indices) return
        selection = index
        nextPoint = next
        fraction = progress.toFloat()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = project()

    // Local equirectangular projection with equal scale on both axes. Coordinates
    // are cached in exactly the same order used by the point selector.
    private fun project() {
        line.rewind()
        if (points.isEmpty() || width == 0 || height == 0) return
        val north = points.maxOf { it.lat }
        val south = points.minOf { it.lat }
        val west = points.minOf { it.lon }
        val east = points.maxOf { it.lon }
        val midLat = (south + north) / 2
        val midLon = (west + east) / 2
        val lonScale = cos(Math.toRadians(midLat))
        val padding = maxOf(26f * dp, sp(11f) + 10 * dp)
        val scale = minOf(
            (width - 2 * padding) / maxOf(0.0005, (east - west) * lonScale),
            (height - 2 * padding) / maxOf(0.0005, north - south)
        ).coerceAtLeast(0.0)
        var index = 0
        for (segment in route?.segments.orEmpty()) {
            segment.forEachIndexed { i, point ->
                val x = width / 2f + ((point.lon - midLon) * lonScale * scale).toFloat()
                val y = height / 2f + ((midLat - point.lat) * scale).toFloat()
                xy[index++] = x
                xy[index++] = y
                if (i == 0) line.moveTo(x, y) else line.lineTo(x, y)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(243, 251, 248)
        canvas.drawRoundRect(0f, 0f, w, h, 16 * dp, 16 * dp, paint)
        if (points.isEmpty()) {
            paint.color = muted
            paint.textSize = sp(13f)
            canvas.drawText("这天还没有轨迹", w / 2, paint.centerBaseline(h / 2), paint)
            return
        }
        val grid = 32 * dp
        paint.color = Color.rgb(219, 239, 232)
        paint.strokeWidth = 0.7f * dp
        var x = w / 2 % grid
        while (x < w) {
            if (x in 12 * dp..w - 12 * dp) canvas.drawLine(x, 6 * dp, x, h - 6 * dp, paint)
            x += grid
        }
        var y = h / 2 % grid
        while (y < h) {
            if (y in 12 * dp..h - 12 * dp) canvas.drawLine(6 * dp, y, w - 6 * dp, y, paint)
            y += grid
        }
        paint.style = Paint.Style.STROKE
        paint.color = Color.WHITE
        paint.strokeWidth = 6 * dp
        canvas.drawPath(line, paint)
        paint.color = green
        paint.strokeWidth = 3 * dp
        canvas.drawPath(line, paint)
        paint.style = Paint.Style.FILL
        // A path that only contains moveTo has no visible line.
        var offset = 0
        for (segment in route?.segments.orEmpty()) {
            if (segment.size == 1) canvas.drawCircle(xy[offset], xy[offset + 1], 4 * dp, paint)
            offset += segment.size * 2
        }
        val last = xy.size - 2
        val radius = maxOf(11 * dp, sp(11f) * 0.8f)
        val together = abs(xy[0] - xy[last]) < 2 * radius && abs(xy[1] - xy[last + 1]) < 2 * radius
        if (together) {
            marker(canvas, 0, if (points.size == 1) "点" else "起终", green, radius)
        } else {
            marker(canvas, 0, "起", green, radius)
            marker(canvas, last, "终", Color.rgb(33, 64, 61), radius)
        }
        if (selection in points.indices) {
            fun value(axis: Int): Float {
                val a = xy[selection * 2 + axis]
                return a + (xy[nextPoint * 2 + axis] - a) * fraction
            }
            val px = value(0)
            val py = value(1)
            val endpoint = (selection == 0 || selection == points.lastIndex) && (selection == nextPoint || fraction == 0f)
            paint.color = Color.argb(48, 0, 118, 95)
            canvas.drawCircle(px, py, radius + 8 * dp, paint)
            if (!endpoint) {
                paint.color = Color.WHITE
                canvas.drawCircle(px, py, 8 * dp, paint)
                paint.color = green
                canvas.drawCircle(px, py, 5 * dp, paint)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * dp
            paint.color = green
            canvas.drawCircle(px, py, radius + 5 * dp, paint)
        }
    }

    private fun marker(canvas: Canvas, index: Int, label: String, color: Int, radius: Float) {
        val x = xy[index]
        val y = xy[index + 1]
        paint.textSize = sp(11f)
        val half = maxOf(radius, paint.measureText(label) / 2 + 4 * dp)
        val border = 2 * dp
        paint.color = Color.WHITE
        canvas.drawRoundRect(x - half - border, y - radius - border, x + half + border,
            y + radius + border, radius + border, radius + border, paint)
        paint.color = color
        canvas.drawRoundRect(x - half, y - radius, x + half, y + radius, radius, radius, paint)
        paint.color = Color.WHITE
        canvas.drawText(label, x, paint.centerBaseline(y), paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isClickable) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) return true
                var best = 24 * dp * 24 * dp
                for (i in points.indices) {
                    val dx = xy[i * 2] - event.x
                    val dy = xy[i * 2 + 1] - event.y
                    val distance = dx * dx + dy * dy
                    if (distance <= best) {
                        best = distance
                        tapped = i
                    }
                }
                if (tapped >= 0) performClick()
            }
        }
        return true
    }

    // Keyboard and TalkBack activation can traverse even overlapping fixes.
    override fun performClick(): Boolean {
        if (points.isEmpty()) return false
        val index = if (tapped >= 0) tapped else (selection + 1) % points.size
        tapped = -1
        bind(route, index)
        super.performClick()
        onPoint?.invoke(index)
        return true
    }
}

class HoursChart(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hours = LongArray(24)
    private var ceilingMinutes = 0

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        bind(emptyList())
    }

    fun bind(hourlyMs: List<Long>) {
        for (i in hours.indices) hours[i] = (hourlyMs.getOrNull(i) ?: 0L).coerceIn(0L, 3_600_000L)
        ceilingMinutes = when (hours.max()) {
            0L -> 0
            in 1L..600_000L -> 10
            in 600_001L..1_800_000L -> 30
            else -> 60
        }
        contentDescription = if (ceilingMinutes == 0) "今天还没有使用记录" else buildString {
            append("今天按小时统计的使用时长。")
            for ((hour, ms) in hours.withIndex()) {
                if (ms > 0) append("${hour}时" + if (ms < 60_000L) "不足1分钟。" else "${ms / 60_000L}分钟。")
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.textAlign = Paint.Align.CENTER
        paint.color = muted
        if (ceilingMinutes == 0) {
            paint.textSize = sp(13f)
            canvas.drawText("今天还没有使用记录", width / 2f, paint.centerBaseline(height / 2f), paint)
            return
        }
        paint.textSize = sp(11f)
        val textHeight = paint.descent() - paint.ascent()
        val left = paint.measureText("60分") + 7 * dp
        val right = width - paint.measureText("24") / 2 - dp
        val top = textHeight / 2 + dp
        val bottom = height - textHeight - 7 * dp
        if (right <= left || bottom <= top) return
        val slot = (right - left) / 24
        paint.textAlign = Paint.Align.RIGHT
        paint.strokeWidth = dp
        for (step in 0..2) {
            val y = bottom - (bottom - top) * step / 2
            paint.color = Color.rgb(225, 237, 233)
            canvas.drawLine(left, y, right, y, paint)
            paint.color = muted
            val label = if (step == 2) "${ceilingMinutes}分" else (ceilingMinutes * step / 2).toString()
            canvas.drawText(label, left - 6 * dp, paint.centerBaseline(y), paint)
        }
        paint.textAlign = Paint.Align.CENTER
        for (hour in 0..24 step 6) {
            canvas.drawText(hour.toString().padStart(2, '0'), left + slot * hour, height - paint.descent(), paint)
        }
        paint.color = green
        val radius = minOf(3 * dp, slot * 0.34f)
        for (hour in hours.indices) {
            if (hours[hour] == 0L) continue
            val barHeight = (bottom - top) * (hours[hour].toFloat() / (ceilingMinutes * 60_000))
            val x = left + slot * hour
            canvas.drawRoundRect(x + slot * 0.16f, bottom - maxOf(2 * dp, barHeight),
                x + slot * 0.84f, bottom, radius, radius, paint)
        }
    }
}
