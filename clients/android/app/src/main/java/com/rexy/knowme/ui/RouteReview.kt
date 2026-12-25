package com.rexy.knowme.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.view.isVisible
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.data.RemoteRoute
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.RoutePoint
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

internal class RouteReview(
    private val c: Context, private val api: MobileApi, private val onDenied: (String?) -> Unit
) {
    val root = c.panel().apply { isVisible = false }
    private var generation = 0
    private val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val result = c.label("",14,jade)
    fun reset(day: LocalDate?) {
        generation++
        root.removeAllViews()
        content.removeAllViews()
        root.isVisible = day != null && api.life
        if (day == null || !api.life) return
        result.text = ""
        root.put(c.label("历史足迹",18,ink,true))
        root.put(c.row().apply {
            put(c.action("七天叠加") { load(day,false) },width=0,weight=1f)
            put(c.action("热力图") { load(day,true) },width=0,weight=1f,gap=5)
            put(c.action("地点管理") { places() },width=0,weight=1f,gap=5)
        },10)
        root.put(result,6)
        root.put(content)
    }

    private fun load(date: LocalDate, heat: Boolean) {
        val stamp = ++generation
        result.text = "正在读取最近七天…"
        content.removeAllViews()
        var previous: JSONObject? = null
        val span = c.getString(com.rexy.knowme.R.string.review_span,date.minusDays(6),date)
        api.observe("history/$date?days=7") { read ->
            if (stamp != generation) return@observe
            if (read.denied) {
                onDenied(read.error)
                return@observe
            }
            val data = read.data
            val note = read.routeCacheNote()
            result.text = if (note.isEmpty()) span else "$span\n$note"
            if (data != null && data === previous) return@observe
            content.removeAllViews()
            val day = data?.let { runCatching { RemoteRoute.parse(date,it.toString()) }.getOrNull() }
            if (day == null || day.pointCount == 0) {
                result.text = read.error ?: if (note.isEmpty()) "这七天暂无可用轨迹" else "这七天暂无可用轨迹\n$note"
                return@observe
            }
            previous = data
            content.put(WeekMap(c,day,heat),8,c.dp(230))
            content.put(c.label(if (heat) "停留越久，颜色越暖。只统计有起止时间的停留。" else
                "路线示意图 · 不同日期以不同颜色叠加，间断处不连线。",13,subtle),6)
            if (!heat) content.put(c.row().apply {
                for (number in 1..7) {
                    val label = "一二三四五六日"[number-1].toString()
                    put(c.label(label,13,WeekMap.colors[number-1],true).apply {
                        gravity = android.view.Gravity.CENTER
                    },width=0,weight=1f)
                }
            },6)
            val rows = rankedStays(day)
            content.put(c.label("常去地点  ·  七天",16,ink,true),14)
            if (rows.isEmpty()) content.put(c.label("没有可统计的停留记录",14,subtle),6)
            rows.take(10).forEachIndexed { index, visits ->
                val place = visits.first()
                val total = visits.sumOf { it.stayEndMs!! - it.timeMs }
                content.put(c.row().apply {
                    put(c.label("${index+1}  ${place.label}",14,ink,true),width=0,weight=1f)
                    put(c.label("${visits.size} 次 · ${formatUsage(total)}",13,jade),width=FIT)
                },10)
            }
        }
    }

    fun alias(point: RoutePoint) = edit(point,null)
    private fun edit(point: RoutePoint, row: JSONObject?) {
        val input = EditText(c).apply {
            hint = "例如家、公司"
            setSingleLine()
            setText(row?.optString("label") ?: point.label)
            selectAll()
            filters = arrayOf(android.text.InputFilter.LengthFilter(64))
        }
        AlertDialog.Builder(c).setTitle("常用地点别名")
            .setMessage("用于之后的地点识别。历史记录在电脑重新计算后更新。")
            .setView(input).setNegativeButton("取消",null).setPositiveButton("保存") { _,_ ->
                val name = input.text.toString().trim()
                if (name.isBlank()) { result.text = "请填写地点名称"; return@setPositiveButton }
                val body = JSONObject().put("label",name).put("lat",point.lat).put("lon",point.lon)
                    .put("radius_m",row?.optDouble("radius_m",90.0) ?: 90.0)
                if (row != null) body.put("id",row.getInt("id"))
                val stamp = ++generation
                api.post("places",body) { data,err ->
                    if (stamp == generation) {
                        if (data != null) places() else result.text = err
                    }
                }
            }.show()
    }
    private fun places() {
        val stamp = ++generation
        result.text = "正在读取常用地点…"
        content.removeAllViews()
        api.get("places") { data,err ->
            if (stamp != generation) return@get
            val rows = data?.optJSONArray("places")
            result.text = err ?: "在当天停留地点点「别名」新增。点名称可修改。"
            if (rows == null) return@get
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val name = item.optString("label")
                content.put(c.row().apply {
                    put(c.action(name) {
                        edit(RoutePoint(0,item.getDouble("lat"),item.getDouble("lon"),"gcj02"),item)
                    },width=0,weight=1f)
                    put(c.action("移除") {
                        AlertDialog.Builder(c).setTitle("移除常用地点「$name」？")
                            .setMessage("手机与电脑将不再使用这个别名。保留历史轨迹。")
                            .setNegativeButton("取消",null).setPositiveButton("移除") { _,_ ->
                                api.removePlace(item.getInt("id")) { reply,error ->
                                    if (generation == stamp) {
                                        if (reply != null) places() else result.text = error
                                    }
                                }
                            }.show()
                    }.apply { tone(fog,errorInk) },width=FIT,gap=6)
                },8)
            }
        }
    }
}

internal fun rankedStays(day: RouteDay) = day.segments.flatten()
    .filter { it.stayEndMs != null }
    .groupBy { listOf(it.label, (it.lat*1000).roundToInt(),(it.lon*1000).roundToInt()) }
    .values.sortedWith(compareByDescending<List<RoutePoint>> { it.size }
        .thenByDescending { visits -> visits.sumOf { it.stayEndMs!! - it.timeMs } })

/** Local-only diagram. Each trip has its own path, and heat uses dwell minutes rather than point count. */
internal class WeekMap(c: Context, private val day: RouteDay, private val heat: Boolean) : View(c) {
    constructor(c: Context) : this(c,RouteDay(LocalDate.now(),emptyList(),0.0,0,null,null),false)
    private val points = day.segments.flatten()
    companion object {
        val colors = listOf("#317D87","#A34769","#655BA3","#D26926","#136EC6","#9F6733","#068257")
            .map { android.graphics.Color.parseColor(it) }
    }
    private val diagram = android.graphics.Picture()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    init {
        if (android.os.Build.VERSION.SDK_INT < 28) setLayerType(LAYER_TYPE_SOFTWARE,null)
        background = c.surface(fog,14)
        contentDescription = if (heat) "七天停留热力图" else "七天路线示意图"
    }
    override fun onDraw(canvas: Canvas) { canvas.drawPicture(diagram) }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) {
        if (points.isEmpty() || w<=0 || h<=0) return
        val canvas = diagram.beginRecording(w,h)
        try { drawDiagram(canvas) } finally { diagram.endRecording() }
    }
    private fun drawDiagram(canvas: Canvas) {
        val minX = points.minOf { it.lon }
        val maxX = points.maxOf { it.lon }
        val minY = points.minOf { it.lat }
        val maxY = points.maxOf { it.lat }
        val ratio = cos(Math.toRadians((minY+maxY)/2))
        val scale = minOf((width-context.dp(56))/maxOf((maxX-minX)*ratio,.001),
            (height-context.dp(56))/maxOf(maxY-minY,.001))
        fun x(p: RoutePoint) = width/2f + ((p.lon-(minX+maxX)/2)*ratio*scale).toFloat()
        fun y(p: RoutePoint) = height/2f - ((p.lat-(minY+maxY)/2)*scale).toFloat()
        paint.shader = null
        paint.strokeWidth = context.dp(2).toFloat()
        day.segments.forEach { line ->
            val p = line.first()
            paint.color = colors[java.time.Instant.ofEpochMilli(p.timeMs).atZone(java.time.ZoneId.systemDefault()).dayOfWeek.value-1]
            paint.alpha = if (heat) 44 else 180
            for (i in 1 until line.size) canvas.drawLine(x(line[i-1]),y(line[i-1]),x(line[i]),y(line[i]),paint)
            if (!heat && p.stayEndMs != null) canvas.drawCircle(x(p),y(p),context.dp(4).toFloat(),paint)
        }
        if (!heat) return
        paint.alpha = 255
        for (visits in rankedStays(day).asReversed()) {
            val p = visits.first()
            val weight = (visits.sumOf { it.stayEndMs!!-it.timeMs } / 14_400_000.0).coerceIn(0.0,1.0).pow(.5)
            val radius = context.dp(10) + context.dp(22)*weight.toFloat()
            val color = android.graphics.Color.HSVToColor(235,floatArrayOf((1-weight.toFloat())*158,0.88f,0.96f))
            paint.shader = RadialGradient(x(p),y(p),radius,color,color and 0xffffff,Shader.TileMode.CLAMP)
            canvas.drawCircle(x(p),y(p),radius,paint)
        }
    }
}
