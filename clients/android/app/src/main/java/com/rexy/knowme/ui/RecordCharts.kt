package com.rexy.knowme.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal fun JSONArray?.objects() = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }

internal class RecordCurve(
    c: Context, private val points: List<Pair<Float,Float>>, private val tint: Int,
    private val start: String, private val end: String, private val maxGap: Float
) : View(c) {
    constructor(c: Context) : this(c,emptyList(),jade,"","",1f)
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = c.dp(2).toFloat()
        textSize = c.dp(11).toFloat()
        strokeCap = Paint.Cap.ROUND
    }
    override fun onDraw(canvas: Canvas) {
        if (points.isEmpty()) return
        val hi = points.maxOf { it.second }
        val lo = points.minOf { it.second }
        val left = context.dp(40).toFloat()
        val right = width-context.dp(6).toFloat()
        val top = context.dp(10).toFloat()
        val bottom = height-context.dp(23).toFloat()
        pen.color = subtle
        pen.textAlign = Paint.Align.LEFT
        canvas.drawText(start,left,height-5f,pen)
        pen.textAlign = Paint.Align.RIGHT
        canvas.drawText(end,right,height-5f,pen)
        for (i in 0..2) {
            val y = top+(bottom-top)*i/2
            if (hi>lo || i==1) canvas.drawText((hi-(hi-lo)*i/2).roundToInt().toString(),left-9f,y+pen.textSize/3,pen)
            pen.color = 0xffe1eeea.toInt()
            canvas.drawLine(left,y,right,y,pen)
            pen.color = subtle
        }
        pen.color = tint
        var last = -1f
        var lastX = 0f
        var lastY = 0f
        for ((t,v) in points) {
            val x = left + t.coerceIn(0f,1f)*(right-left)
            val y = if (hi == lo) (top+bottom)/2 else bottom-(v-lo)/(hi-lo)*(bottom-top)
            if (last>=0 && t-last <= maxGap) canvas.drawLine(lastX,lastY,x,y,pen)
            canvas.drawCircle(x,y,context.dp(if(points.size>45) 1 else 3).toFloat(),pen)
            last = t
            lastX = x
            lastY = y
        }
    }
}

internal fun LinearLayout.trend(days: JSONArray, key: String, title: String, color: Int, divisor: Float=1f) {
    val rows = days.objects()
    val points = rows.mapIndexedNotNull { i, row ->
        val value = (row.opt(key) as? Number)?.toFloat() ?: return@mapIndexedNotNull null
        (i.toFloat()/maxOf(1,rows.size-1)) to value/divisor
    }
    if (points.isEmpty()) return
    put(context.label(title,14,ink,true),12)
    put(RecordCurve(context,points,color,rows.first().optString("date").takeLast(5),
        rows.last().optString("date").takeLast(5),1.1f/maxOf(1,rows.size-1)).apply {
        contentDescription = "$title，${points.size} 天有记录"
    },4,context.dp(106))
}

internal fun LinearLayout.healthDetails(data: JSONObject, date: LocalDate) = with(context) {
    val summary = data.optJSONObject("health_summary") ?: JSONObject()
    put(panel().apply {
        put(label("睡眠分期",18,ink,true))
        val sleeps = data.optJSONArray("sleep").objects()
        if (sleeps.isEmpty()) put(label("暂无睡眠记录",14,subtle),6)
        for (sleep in sleeps) {
            val kind = if (sleep.optBoolean("is_nap") || sleep.optInt("is_nap")==1) "小憩" else "睡眠"
            val period = clock(sleep.optLong("bed_ms")) + " – " + clock(sleep.optLong("wake_ms"))
            put(label("$kind   $period   ·   " + formatUsage(sleep.optLong("total_min")*60_000),15,ink,true),12)
            val stages = listOf(Triple("深睡","deep_min",0xff5a56bb.toInt()),Triple("浅睡","light_min",0xff3178ca.toInt()),
                Triple("快速眼动","rem_min",jade),Triple("清醒","awake_min",amber))
            val bar = row()
            val legend = mutableListOf<String>()
            for ((name,key,tint) in stages) {
                val minutes = sleep.optInt(key)
                if (minutes > 0) {
                    bar.put(View(context).apply { setBackgroundColor(tint) },height=dp(10),width=0,weight=minutes.toFloat())
                    legend.add("$name $minutes 分")
                }
            }
            if (legend.isNotEmpty()) {
                put(bar,8)
                put(label(legend.joinToString("  ·  "),13,subtle),6)
            }
        }
    },12)
    val zone = runCatching { ZoneId.of(data.getString("tz")) }.getOrDefault(ZoneId.systemDefault())
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val length = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-start
    put(panel().apply {
        put(label("全天变化",18,ink,true))
        for ((key,name,tint) in listOf(Triple("hr_series","心率 · 次/分",0xffbf475b.toInt()),
            Triple("stress_series","压力",jade),Triple("spo2_series","血氧 · %",0xff3178ca.toInt()))) {
            val values = summary.optJSONArray(key) ?: JSONArray()
            val points = (0 until values.length()).mapNotNull {
                val row = values.optJSONArray(it) ?: return@mapNotNull null
                val v = row.optDouble(1,Double.NaN)
                if (!v.isFinite()) return@mapNotNull null
                ((row.optLong(0)-start).toFloat()/length) to v.toFloat()
            }
            if (points.isEmpty()) put(label("$name    暂无数据",14,subtle),12)
            else {
                val mean = points.map { it.second }.average().roundToInt()
                put(label("$name    平均 $mean",14,tint,true),14)
                put(RecordCurve(context,points,tint,"00:00","24:00",1f/24).apply {
                    contentDescription = "$name，平均 $mean"
                },4,dp(106))
            }
        }
    },12)
    put(panel().apply {
        put(label("运动记录",18,ink,true))
        val sports = data.optJSONArray("workouts").objects()
        if (sports.isEmpty()) put(label("当日暂无专项运动",14,subtle),8)
        for (item in sports) {
            val from = item.optLong("start_ms")
            val to = item.optLong("end_ms")
            put(label("${item.optString("sport_name","运动")}   ${clock(from)} – ${clock(to)}",15,ink,true),10)
            val details = mutableListOf(formatUsage(to-from))
            if (item.optDouble("distance_m",0.0)>0) details.add(distance(item.getDouble("distance_m")))
            if (!item.isNull("calories_kcal")) details.add("${item.optInt("calories_kcal")} kcal")
            if (!item.isNull("avg_hr")) details.add("平均心率 ${item.optInt("avg_hr")}")
            put(label(details.joinToString(" · "),14,subtle),4)
        }
    },12)
}
