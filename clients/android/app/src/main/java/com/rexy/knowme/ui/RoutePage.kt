package com.rexy.knowme.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.core.view.isVisible
import com.rexy.knowme.BuildConfig
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.data.RemoteRoute
import com.rexy.knowme.data.RoutePlayback
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun MobileApi.Read.routeCacheNote(): String {
    if (!cached) return ""
    val age = clock(checkedMs,"M/d HH:mm")
    return when {
        refreshing -> "本机 $age · 更新中"
        error != null -> "本机 $age · 未能更新"
        else -> "本机 $age"
    }
}

@Suppress("SetTextI18n")
internal class RoutePage(private val c: Context, private val api: MobileApi, private val request: (LocalDate) -> Unit) {
    private val calendar = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val explore = RouteReview(c,api,::hideRemote)
    private val gaps = c.label("",14,amber)
    private var older: LocalDate? = null
    private var generation = 0
    private var manualRefresh = false
    private val date = c.label("",17,ink,true).apply { gravity = Gravity.CENTER }
    private val back = c.action("前一天") { change(1) }
    private val next = c.action("后一天") { change(-1) }
    private val distanceLabel = c.label("—",23,ink,true)
    private val summary = c.label("",13,subtle)
    private val chart = RouteChart(c)
    private val host = FrameLayout(c).apply {
        background = c.surface(fog,20)
        clipToOutline = true
        addView(chart,FrameLayout.LayoutParams(FULL,FULL))
    }
    private val selected = c.label("",14,ink,true)
    private val slider = SeekBar(c)
    private val note = c.label("",13,subtle)
    private val source = c.label("本机预览",13,jade,true)
    private val status = c.label("",13,subtle)
    private val enableMap = c.action("启用高德地图") { toggleMap() }
    private val disableMap = c.action("切回示意图") { toggleMap() }
    private val overview = c.action("全览") { native?.overview() }
    private val play = c.action("播放") { togglePlayback() }
    private val stops = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val handler = Handler(Looper.getMainLooper())
    private var localDays = emptyList<RouteDay>()
    private var offset = 0
    private var remoteDay: RouteDay? = null
    private var playback: RoutePlayback? = null
    private var positionMs = 0L
    private var playing = false
    private var replayFromStart = false
    private var started = 0L
    private var active = -1
    private var shown = false
    private var native: NativeRouteMap? = null
    private var mapFailed = false
    private var notice: AlertDialog? = null
    private var previousSecond = -1L
    val selectedDate get() = older ?: localDays.getOrNull(offset)?.date
    private val displayed get() = remoteDay ?: localDays.getOrNull(offset)?.takeIf { older == null }

    fun build(list: LinearLayout) = with(c) {
        list.put(row().apply {
            put(back, width=FIT)
            put(date, width=0, weight=1f)
            put(next, width=FIT)
        })
        date.contentDescription = "打开轨迹日历"
        date.setOnClickListener { toggleCalendar() }
        date.minHeight = dp(48)
        list.put(calendar,4)
        list.put(row().apply {
            put(source,width=0,weight=1f)
            put(enableMap,width=FIT)
            put(overview,width=FIT)
            put(action("刷新") {
                if (native == null) {
                    mapFailed = false
                    renderMap()
                }
                // Route via the activity to retain its legacy seven-day fallback.
                manualRefresh = true
                try { selectedDate?.let(request) } finally { manualRefresh = false }
            },width=FIT,gap=6)
        },8)
        val height = (resources.configuration.screenHeightDp * .405f).toInt().coerceIn(250,460)
        list.put(host,10,dp(height))
        list.put(panel().apply {
            put(row().apply {
                put(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    put(distanceLabel)
                    put(summary,2)
                },width=0,weight=1f)
                put(play,width=dp(88),gap=6)
            })
            put(slider,4,dp(46))
            put(selected,6)
        },12)
        list.put(row().apply {
            put(status,width=0,weight=1f)
            put(disableMap,width=FIT,gap=6)
        },10)
        list.put(gaps,8)
        list.put(stops,10)
        list.put(explore.root,10)
        list.put(note,10)
        chart.onPoint = { choose(it) }
        play.tone(jade, Color.WHITE)
        enableMap.tone(jade,Color.WHITE)
        disableMap.tone(fog,jade)
        slider.contentDescription = "沿路线查看定位点"
        slider.thumbTintList = ColorStateList.valueOf(jade)
        slider.progressTintList = ColorStateList.valueOf(jade)
        slider.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user) choose(value)
            }
            override fun onStartTrackingTouch(bar: SeekBar) { pause() }
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
        back.isEnabled = false
        next.isEnabled = false
        show(null,null)
    }

    fun visible(value: Boolean) {
        if (shown == value) return
        shown = value
        if (!value) {
            pause()
            notice?.dismiss()
            notice = null
            releaseMap()
        } else {
            mapFailed = false
            renderMap()
        }
    }

    fun destroy() {
        visible(false)
        handler.removeCallbacksAndMessages(null)
    }

    private fun releaseMap() {
        native?.destroy()
        native = null
        chart.isVisible = true
        overview.isVisible = false
    }

    private fun toggleMap() {
        if (Prefs.mapEnabled(c)) {
            Prefs.setMapEnabled(c,false)
            releaseMap()
            renderMap()
        } else if (c is Activity && !c.isFinishing && !c.isDestroyed && notice == null) {
            notice = AlertDialog.Builder(c).setTitle("在高德地图上查看轨迹")
                .setMessage("开启后，轨迹页会使用高德地图 SDK 在线加载所查看区域的街道和地名。高德会接收地图区域、设备及网络信息，用于地图加载与鉴权。\n\n轨迹仍由你的服务器或本机提供。地图不额外启动定位。切回示意图即可停用在线底图。\n\n高德隐私政策 https://lbs.amap.com/pages/privacy/")
                .setNegativeButton("使用示意图",null)
                .setPositiveButton("同意并启用") { _,_ ->
                    Prefs.setMapEnabled(c,true)
                    mapFailed = false
                    renderMap()
                }.setOnDismissListener { notice = null }.show()
        }
    }

    private fun online(): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun renderMap() {
        val enabled = Prefs.mapEnabled(c)
        val day = displayed
        val frame = playback?.frame(positionMs)
        val usable = BuildConfig.AMAP_CONFIGURED && Prefs.isPrivacyAgreed(c)
        enableMap.isVisible = !enabled && usable && frame != null
        disableMap.isVisible = enabled
        val reason = when {
            frame == null -> ""
            !usable -> "在线地图未配置，显示示意图"
            !enabled -> "示意图 · 无街道底图"
            !shown -> ""
            mapFailed -> "底图未加载，点刷新重试"
            !online() -> "当前离线，显示示意图"
            else -> null
        }
        if (reason != null || day == null || frame == null) {
            releaseMap()
            status.text = reason.orEmpty()
            return
        }
        val current = native
        if (current != null) {
            current.draw(day,frame)
            return
        }
        status.text = "正在加载高德地图…"
        val engine = NativeRouteMap(host, { choose(it) }, {
            chart.isVisible = false
            overview.isVisible = true
            status.text = "高德地图 · 可拖动和缩放"
        }, {
            mapFailed = true
            releaseMap()
            status.text = "底图未加载，点刷新重试"
        })
        native = engine
        engine.open(day,frame)
    }

    private fun choose(index: Int) {
        val route = playback ?: return
        if (index !in route.points.indices) return
        pause()
        positionMs = route.startOf(index)
        replayFromStart = index == route.points.lastIndex
        displayFrame()
    }

    private fun displayFrame() {
        val route = playback ?: return
        val frame = route.frame(positionMs) ?: return
        val point = route.points[frame.index]
        val changed = active != frame.index
        active = frame.index
        if (changed) {
            chart.bind(displayed,active)
            slider.progress = active
        }
        chart.move(frame.index,frame.next,frame.fraction)
        native?.move(frame)
        val second = frame.timeMs / 1000
        if (changed || previousSecond != second) {
            previousSecond = second
            val name = point.label.ifBlank { "轨迹点 ${active+1}" }
            val approx = if (remoteDay != null && point.stayEndMs == null) "约 " else ""
            val suffix = point.stayEndMs?.let { " · 停留 ${formatUsage(it-point.timeMs)}" }.orEmpty()
            selected.text = "$approx${clock(frame.timeMs,"HH:mm:ss")}  ·  $name$suffix"
        }
    }

    private fun pause() {
        playing = false
        handler.removeCallbacks(tick)
        play.text = "播放"
    }

    private fun togglePlayback() {
        val route = playback ?: return
        if (playing) {
            pause()
            return
        }
        if (replayFromStart || positionMs >= route.durationMs) {
            positionMs = 0
            native?.overview()
        }
        replayFromStart = false
        started = SystemClock.uptimeMillis() - positionMs
        playing = true
        play.text = "暂停"
        tick.run()
    }

    private val tick = object: Runnable {
        override fun run() {
            if (!playing) return
            val route = playback ?: return pause()
            positionMs = (SystemClock.uptimeMillis() - started).coerceIn(0L,route.durationMs)
            displayFrame()
            if (positionMs >= route.durationMs) pause()
            else handler.postDelayed(this,40)
        }
    }

    fun update(value: List<RouteDay>, enabled: Boolean) {
        val prev = displayed
        val selectedTime = playback?.points?.getOrNull(active)?.timeMs
        localDays = value
        if (older != null && api.life) return
        note.text = (if (enabled) "本机保留最近 7 天。" else "本机轨迹留存已关闭。") +
            "连接后优先显示服务器路线。回放会压缩时间，移动途中时间为估算值，轨迹缺口直接跳过。"
        offset = if (offset == 0) 0 else value.indexOfFirst { it.date == prev?.date }.coerceAtLeast(0)
        if (prev?.date != selectedDate) {
            reset()
            selectedDate?.let(request)
        } else if (displayed != prev) show(displayed,selectedTime) else updateDate(displayed)
    }

    fun reset() {
        generation++
        gaps.text = ""
        gaps.isVisible = false
        calendar.removeAllViews()
        explore.reset(selectedDate)
        remoteDay = null
        source.text = "本机预览"
        show(displayed,null)
    }

    fun remote(date: LocalDate, value: RouteDay?, status: String) {
        if (date != selectedDate || (value != null && value.date != date)) return
        val previous = displayed
        remoteDay = value
        source.text = if (value == null && older == null) "本机预览 · $status" else status
        if (displayed != previous) show(displayed,playback?.points?.getOrNull(active)?.timeMs)
    }

    private fun updateDate(day: RouteDay?) {
        back.isEnabled = if (api.life) selectedDate?.isAfter(LocalDate.of(2000,1,1)) == true else offset < localDays.lastIndex
        next.isEnabled = offset > 0 || older != null
        listOf(back,next).forEach { it.alpha = if (it.isEnabled) 1f else .42f }
        date.text = if (offset == 0 && older == null) "今天 ▾" else
            (day?.date ?: selectedDate)?.format(DateTimeFormatter.ofPattern("yyyy/M/d ▾", Locale.CHINA))
    }

    private fun change(step: Int) {
        if (api.life) {
            selectedDate?.minusDays(step.toLong())?.let(::selectDay)
            return
        }
        val day = localDays.getOrNull(offset + step) ?: return
        offset += step
        reset()
        request(day.date)
    }

    fun resetAccess() {
        older = null
        offset = 0
        reset()
    }

    /** Drop every remote preview on this page, even when only one of its reads is denied. */
    private fun hideRemote(error: String?) {
        val day = selectedDate ?: return
        calendar.removeAllViews()
        explore.reset(day)
        gaps.text = ""
        gaps.isVisible = false
        remote(day,null,error ?: "无法读取服务器路线")
    }

    private fun selectDay(day: LocalDate) {
        val index = localDays.indexOfFirst { it.date == day }
        if (day > LocalDate.now() || day.year < 2000 || (index < 0 && !api.life)) return
        older = if (index < 0) day else null
        offset = index.coerceAtLeast(0)
        reset()
        request(day)
    }

    private fun toggleCalendar() {
        if (calendar.childCount > 0) {
            calendar.removeAllViews()
            return
        }
        val day = selectedDate ?: return
        val marked = localDays.filter { it.pointCount > 0 }.mapTo(mutableSetOf()) { it.date }
        val panel = c.panel()
        calendar.put(panel)
        fun draw() {
            panel.removeAllViews()
            panel.put(c.label(if (api.life) "红点表示有轨迹 · 点击日期查看" else "近七天 · 查看更早的足迹请检查服务器连接",13,subtle))
            panel.put(showRecordCalendar(c,day,marked,::selectDay),4)
        }
        draw()
        if (api.life) api.observe("dates") { read ->
            if (panel.parent != calendar) return@observe
            if (read.denied) {
                hideRemote(read.error)
                return@observe
            }
            val days = read.data?.optJSONArray("track_dates")
            val latest = localDays.filter { it.pointCount > 0 }.mapTo(mutableSetOf()) { it.date }
            if (days != null) for (i in 0 until days.length()) {
                runCatching { latest.add(LocalDate.parse(days.getString(i))) }
            }
            if (latest != marked) {
                marked.clear()
                marked.addAll(latest)
                draw()
            }
            if (days == null) panel.put(c.label(read.error ?: "无法读取轨迹日期",13,errorInk))
        }
    }

    fun loadHistory(day: LocalDate, onDenied: () -> Unit = {}) {
        val stamp = ++generation
        if (remoteDay == null) source.text = "正在读取轨迹…"
        var previous: JSONObject? = null
        var parsed: RouteDay? = null
        api.observe("history/$day", force = manualRefresh) { read ->
            if (generation != stamp || selectedDate != day) return@observe
            if (read.denied) {
                hideRemote(read.error)
                if (read.error == MobileApi.ACCESS_DENIED) onDenied()
                return@observe
            }
            val data = read.data
            val unchanged = data != null && previous === data
            if (!unchanged) {
                parsed = data?.let { runCatching { RemoteRoute.parse(day,it.toString()) }.getOrNull() }
                previous = data
            }
            val valid = parsed?.takeIf { it.pointCount > 0 }
            remote(day,valid,when {
                data == null -> read.error ?: "无法读取轨迹"
                parsed == null -> "轨迹格式异常"
                valid == null -> if (read.cached) "${read.routeCacheNote()} · 该日暂无路线" else "当天暂无路线"
                read.cached -> read.routeCacheNote()
                else -> "服务器路线"
            })
            if (unchanged) return@observe
            val rows = data?.optJSONArray("gaps")
            gaps.text = (0 until (rows?.length() ?: 0)).mapNotNull { i ->
                val item = rows?.optJSONObject(i) ?: return@mapNotNull null
                "定位中断  ·  " + clock(item.optLong("start_ms")) + " – " + clock(item.optLong("end_ms"))
            }.joinToString("\n")
            gaps.isVisible = gaps.text.isNotEmpty()
        }
    }

    private fun show(day: RouteDay?, time: Long?) {
        pause()
        updateDate(day)
        previousSecond = -1L
        active = -1
        positionMs = 0L
        val route = day?.let(::RoutePlayback)
        playback = route
        val points = route?.points.orEmpty()
        play.isVisible = points.size > 1
        slider.isVisible = points.size > 1
        slider.max = (points.size - 1).coerceAtLeast(0)
        stops.removeAllViews()
        stops.isVisible = false
        if (day == null || points.isEmpty()) {
            chart.bind(null)
            distanceLabel.text = "—"
            summary.text = "当天暂无有效定位"
            selected.text = if (older != null) "这个日期超出本机留存范围，请查看服务器结果。" else "本机还没有这一天的定位记录。"
        } else {
            distanceLabel.text = distance(day.distanceMeters)
            summary.text = "${clock(day.firstMs)} – ${clock(day.lastMs)}  ·  " +
                if (remoteDay != null) "出行 ${day.segments.count { it.size > 1 }} 次" else "${points.size} 个点"
            choose(points.indexOfFirst { it.timeMs == time }.takeIf { it >= 0 } ?: points.lastIndex)
            if (route != null && route.stops.isNotEmpty()) showStops(route)
        }
        renderMap()
    }

    private fun showStops(route: RoutePlayback) = with(c) {
        stops.isVisible = true
        stops.put(label("停留地点  ·  ${route.stops.size}",18,ink,true),6)
        route.stops.forEachIndexed { order,index ->
            val p = route.points[index]
            val end = requireNotNull(p.stayEndMs)
            val period = "${clock(p.timeMs)} – ${clock(end)}"
            val name = p.label.ifBlank { "停留地点" }
            val duration = formatUsage(end-p.timeMs)
            stops.put(row().apply {
                background = surface(Color.WHITE,16)
                setPadding(dp(12),dp(12),dp(12),dp(12))
                put(label("${order+1}",14,Color.WHITE,true).apply {
                    background = surface(0xFFD66A15.toInt(),18)
                    gravity = Gravity.CENTER
                },width=dp(32),height=dp(32))
                put(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    put(label(name,15,ink,true))
                    put(label(period,13,subtle),3)
                },width=0,weight=1f,gap=10)
                put(label(duration,13,jade,true),width=FIT,gap=6)
                if (api.life && p.coordSys == "gcj02") {
                    put(action("别名") { explore.alias(p) },width=FIT,gap=6)
                }
                contentDescription = "$name，$period，停留$duration，点击查看位置"
                isFocusable = true
                setOnClickListener {
                    choose(index)
                    native?.focus(index)
                    host.requestRectangleOnScreen(android.graphics.Rect(0,0,host.width,host.height))
                }
            },8)
        }
    }
}
