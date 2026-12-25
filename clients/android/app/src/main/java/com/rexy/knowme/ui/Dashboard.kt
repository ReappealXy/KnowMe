package com.rexy.knowme.ui

import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.core.view.isVisible
import com.rexy.knowme.BuildConfig
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageEventsTracker.TodayUsage
import com.rexy.knowme.collector.UsageEventsTracker.Comparison
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.shared.Today
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun clock(ms: Long?, pattern: String = "HH:mm"): String =
    if (ms == null || ms <= 0L) "暂无" else Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern(pattern, Locale.CHINA))

internal fun distance(meters: Double) = if (meters < 1000) "${meters.toInt()} 米"
    else String.format(Locale.CHINA, "%.2f 公里", meters / 1000)

internal interface Controls {
    fun toggle()
    fun pause()
    fun sync()
    fun permission(index: Int)
    fun manageAssist()
    fun readToday()
    fun guide()
    fun save(url: String, token: String)
    fun saveRoute(url: String, token: String)
    fun forgetRoute()
    fun requestRoute(date: LocalDate?)
    fun retain(enabled: Boolean)
    fun clearHistory()
}

@Suppress("SetTextI18n")
internal class Dashboard(private val c: Context, private val controls: Controls) {
    val root = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = c.surface(0xFFE0F4EF.toInt(), 0, 0xFFF2F4FC.toInt())
    }
    private val sections = listOf("今天", "轨迹", "设置", "回顾", "健康")
    val api = MobileApi(c)
    val checks = RecordChecks(c, api)
    private val review = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val health = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val journal = Diary(c,api)
    private val insights = Insights(c,api) { day, time -> openReview("diary", day, time) }
    private var currentReview = "timeline"
    private val reviewTabs = listOf("timeline" to "时间轴","history" to "使用统计","diary" to "日记").associate { (key,title) ->
        key to c.action(title) { openReview(key) }
    }
    private val pages = sections.map { ScrollView(c).apply { isFillViewport = true } }
    private val tabs = sections.mapIndexed { i, title -> c.action(title) { select(i) } }
    private val date = c.label("", 14, subtle)
    private val state = c.label("读取中", 14, jade, true)
    private val stateDetail = c.label("", 14, subtle)
    private val total = c.label("—", 32, ink, true)
    private val assisted = c.label("", 13, jade, true)
    private val assistNote = c.label("", 14, subtle)
    private val assistButton = c.action("开启双开时长", controls::manageAssist)
    private val xiaomi = c.label("", 15, ink, true)
    private val snapshot = c.action("读取小米今日统计", controls::readToday)
    private val readHint = c.label("停在小米「日」页面顶部，看到读取成功后返回。小米读数只在本机对照。", 13, subtle)
    private val hours = HoursChart(c)
    private val ranking = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val comparison = c.panel().apply { isVisible = false }
    private var readings: Comparison? = null
    private var moreSystem = false
    private val expand: Button = c.action("查看全部") { expanded = !expanded; renderApps() }
    private var expanded = false
    private var usage: TodayUsage? = null
    private val location = c.label("", 15)
    private val activity = c.label("", 14, subtle)
    private val queue = c.label("", 14, subtle)
    private val syncState = c.label("", 14, subtle)
    private val syncNow = c.action("立即同步", controls::sync)
    private val pause = c.action("暂停 30 分钟", controls::pause)
    private val toggle = c.action("开始记录", controls::toggle)
    private val grants = listOf("精确定位", "后台定位", "应用使用情况", "忽略电池优化", "常驻通知")
    private val hints = listOf("获取位置和附近地点", "锁屏后也能记录轨迹", "统计每个应用的使用时长", "减少后台服务被系统中断", "查看记录和同步状态")
    private val grantState = grants.map { c.label("", 14, jade, true) }
    private val permissionTitle = c.label("权限检查", 18, ink, true)
    private val access = c.action("开启使用情况访问") { controls.permission(2) }
    private val keep = Switch(c).apply {
        text = "本机保留 7 天轨迹"
        textSize = 16f
        setTextColor(ink)
        switchPadding = c.dp(10)
        minHeight = c.dp(48)
        setOnClickListener { controls.retain(isChecked) }
    }
    val url = field("https://", false)
    val token = field("手机上传码", true)
    private val connection = c.label("",14,jade,true)
    private val fields = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    private val editConnection = c.action("更改连接") {}.apply {
        setOnClickListener {
            fields.isVisible = true
            isVisible = false
        }
    }
    val routeUrl = field("https://", false)
    val routeToken = field("轨迹只读授权码", true)
    private val forget = c.action("移除本机授权码",controls::forgetRoute)
    val route = RoutePage(c,api) { if (selected == 1) controls.requestRoute(it) }
    var selected = 0
        private set
    private var foreground = false

    fun setForeground(value: Boolean) {
        foreground = value
        route.visible(foreground && selected == 1)
    }

    init {
        val body = FrameLayout(c)
        val nav = c.row().apply {
            background = c.surface(0xEEFFFFFF.toInt(), 36, 0xDCFFFFFF.toInt(), Color.WHITE)
            elevation = c.dp(4).toFloat()
            setPadding(c.dp(6), c.dp(6), c.dp(6), c.dp(6))
        }
        pages.forEachIndexed { index, page ->
            val list = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(c.dp(16), c.dp(22), c.dp(16), c.dp(32))
                if (index != 1) put(c.row().apply {
                    put(c.label(sections[index], 29, ink, true), width=0, weight=1f)
                    put(if (index == 0) date else c.label("KnowMe", 15, jade, true), width=FIT)
                })
            }
            when (index) {
                0 -> today(list)
                1 -> route.build(list)
                3 -> {
                    list.put(c.row().apply {
                        reviewTabs.values.forEachIndexed { n, btn -> put(btn,width=0,weight=1f,gap=if(n==0) 0 else 6) }
                    },14)
                    list.put(review,16)
                }
                4 -> list.put(health,14)
                else -> settings(list)
            }
            page.addView(list)
            body.addView(page)
        }
        listOf(0,1,4,3,2).forEach { index ->
            nav.put(tabs[index].apply { textSize=14f; setPadding(0,c.dp(6),0,c.dp(6)) }, width=0,weight=1f)
        }
        root.put(body, height=0, weight=1f)
        root.addView(nav, LinearLayout.LayoutParams(FULL,FIT).apply {
            setMargins(c.dp(18),c.dp(8),c.dp(18),c.dp(12))
        })
        select(0)
    }

    private fun openReview(tab: String, day: LocalDate = LocalDate.now(), time: Long? = null) {
        insights.invalidate()
        currentReview = tab
        if (selected != 3) select(3, false)
        reviewTabs.forEach { (key,button) ->
            if (key == tab) button.tone(jade,Color.WHITE) else button.tone(Color.WHITE,subtle)
        }
        pages[3].scrollTo(0,0)
        if (tab == "diary") journal.show(review,day,time)
        else insights.show(review,tab,day)
    }

    fun select(index: Int, load: Boolean = true) {
        if (index == selected && (index == 3 || index == 4)) return
        val leavingRoute = selected == 1 && index != 1
        selected = index
        if (leavingRoute) {
            route.visible(false)
            controls.requestRoute(null)
            route.reset()
        }
        pages.forEachIndexed { i, page ->
            page.isVisible = i == index
            tabs[i].isSelected = i == index
            if (i == index) tabs[i].tone(mint,jade,30)
            else tabs[i].tone(Color.TRANSPARENT,subtle,30)
        }
        if (index == 1) {
            route.visible(foreground)
            route.selectedDate?.let { controls.requestRoute(it) }
        }
        if (load && index == 3) openReview(currentReview)
        if (index == 4) {
            pages[4].scrollTo(0,0)
            insights.show(health,"health",LocalDate.now())
        }
        if (index != 2) {
            root.clearFocus()
            c.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(root.windowToken,0)
        }
    }

    private fun today(list: LinearLayout) = with(c) {
        list.put(row().apply {
            put(action("生活时间轴") { openReview("timeline") },width=0,weight=1f)
            put(action("历史统计") { openReview("history") },width=0,weight=1f,gap=6)
            put(action("记一笔") { openReview("diary", LocalDate.now(), System.currentTimeMillis()) },width=0,weight=1f,gap=6)
        },14)
        list.put(checks.panel,12)
        list.put(panel().apply {
            put(row().apply {
            put(label("KnowMe 使用时长",16,ink,true),width=0,weight=1f)
                state.setPadding(dp(10),dp(5),dp(10),dp(5))
                put(state,width=FIT)
            })
            put(total,6)
            put(assisted,4)
            put(hours,8,dp(120))
            put(access,10)
            put(ranking,8)
            put(expand,8)
        },16)
        list.put(panel().apply {
            put(label("双开时长",18,ink,true))
            put(assistNote,7)
            put(assistButton,10)
            put(xiaomi,14)
            put(snapshot,10)
            put(readHint,8)
        },16)
        list.put(comparison,16)
        list.put(panel().apply {
            put(label("位置与记录",18,ink,true))
            put(location,10)
            put(activity,5)
            put(stateDetail,5)
            put(action("查看历史轨迹") { select(1) },14)
            put(pause,8)
            put(toggle,8)
        },16)
        list.put(panel().apply {
            put(label("同步到电脑",18,ink,true))
            put(queue,10)
            put(syncState,6)
            put(syncNow,14)
            put(label("电脑的「手机」时长包含同步后的双开补计。正在使用和离线时段会在后续同步时更新。",13,subtle),12)
        },16)
    }

    private fun field(hintText: String, secret: Boolean) = EditText(c).apply {
        hint = hintText
        isSingleLine = true
        textSize = 15f
        setTextColor(ink)
        setHintTextColor(subtle)
        background = c.surface(fog,14)
        setPadding(c.dp(12),c.dp(10),c.dp(12),c.dp(10))
        minHeight = c.dp(50)
        isSaveEnabled = !secret
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        inputType = InputType.TYPE_CLASS_TEXT or (if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI)
    }

    fun routeSettings(address: String, configured: Boolean) {
        routeUrl.setText(address)
        routeToken.text.clear()
        routeToken.hint = if (configured) "已保存 · 更换时粘贴新授权码" else "粘贴轨迹只读授权码"
        forget.isVisible = configured
    }

    private fun showConnection() {
        val upload = Prefs.upload(c)
        url.setText(Prefs.getServerUrl(c))
        token.text.clear()
        token.hint = if (upload != null) "已保存 · 同一地址留空沿用" else "填写原来的手机上传码"
        fields.isVisible = upload == null
        editConnection.isVisible = upload != null
        connection.text = when {
            api.dedicated -> "读取记录使用独立授权 · ${api.scope}"
            upload == null -> "请填写服务地址和手机上传码"
            else -> "已沿用手机上传码"
        }
    }

    fun resetAccess() {
        showConnection()
        health.removeAllViews()
        review.removeAllViews()
        checks.reset()
        route.resetAccess()
    }

    private fun settings(list: LinearLayout) = with(c) {
        list.put(panel().apply {
            put(label("服务器连接",18,ink,true))
            put(connection,6)
            put(label("服务器开通后，手机上传码就能查看健康、轨迹和回顾，也能同步日记、管理地点。请勿分享此码。",13,subtle),6)
            put(editConnection,12)
            fields.put(label("服务地址（HTTPS）",14,subtle),12)
            fields.put(url,6)
            fields.put(label("手机上传码",14,subtle),12)
            fields.put(token,6)
            fields.put(action("保存并同步") { controls.save(url.text.toString(),token.text.toString()) }
                .apply { tone(jade, Color.WHITE) },12)
            put(fields)
            showConnection()
        },16)
        val advanced = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; isVisible = false }
        advanced.put(panel().apply {
            val address = field("HTTPS 服务地址",false).apply { setText(api.origin) }
            val grant = field("独立授权码",true)
            val status = label("",14,jade,true)
            val remove = action("停止使用独立授权") {}.apply { tone(fog,errorInk); isVisible = api.dedicated }
            fun updateGrant() {
                status.text = "当前 · " + api.scope
                grant.text.clear()
                address.setText(api.origin)
                remove.isVisible = api.dedicated
                resetAccess()
            }
            put(label("独立授权（可选）",18,ink,true))
            put(status,6)
            put(label("已有独立授权时，读取记录优先使用该授权。仅健康模式会限制其他记录的访问。",13,subtle),6)
            put(address,12)
            put(grant,8)
            put(action("连接并检查授权") {
                val url = com.rexy.knowme.data.MobileTrack.origin(address.text.toString())
                val value = grant.text.toString().trim()
                if (url == null || !MobileApi.valid(value)) {
                    status.text = "请填写 HTTPS 服务地址和有效的手机授权码"
                } else {
                    status.text = "正在检查…"
                    api.connect(url,value) { error ->
                        if (error == null) {
                            updateGrant()
                            status.text = "已连接 · " + api.scope
                        } else status.text = "$error，原设置保持不变"
                    }
                }
            }.apply { tone(jade,Color.WHITE) },10)
            remove.setOnClickListener {
                android.app.AlertDialog.Builder(c).setTitle("停止使用独立授权？")
                    .setMessage("将改用已保存的手机上传码，能查看哪些记录由服务器决定。本机草稿保留。")
                    .setNegativeButton("取消",null).setPositiveButton("确定") { _,_ -> api.forget(); updateGrant() }.show()
            }
            put(remove,6)
            status.text = "当前 · " + api.scope
        },16)
        list.put(panel().apply {
            put(permissionTitle)
            grants.forEachIndexed { i,title ->
                put(row().apply {
                    setPadding(0,dp(10),0,dp(10))
                    background = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let {
                        try { it.getDrawable(0) } finally { it.recycle() }
                    }
                    put(LinearLayout(c).apply {
                        orientation = LinearLayout.VERTICAL
                        put(label(title,16,ink,true))
                        put(label(hints[i],13,subtle),3)
                    },width=0,weight=1f)
                    put(grantState[i],width=FIT,gap=8)
                    setOnClickListener { controls.permission(i) }
                },4)
            }
            put(action("小米澎湃 OS 后台运行指南",controls::guide),8)
        },16)
        list.put(panel().apply {
            put(keep)
            put(label("关闭后停止在手机保留轨迹和含位置的回顾副本。位置上传设置保持不变。",14,subtle),4)
            put(action("清空本机轨迹",controls::clearHistory).apply { tone(fog,errorInk) },12)
        },16)
        list.put(panel().apply {
            put(label("离线记录",18,ink,true))
            put(label("已经读取的服务器记录保存在手机。下次打开可先查看，联网后再更新。",14,subtle),6)
            val clear = action("清除离线记录") {}
            clear.setOnClickListener {
                android.app.AlertDialog.Builder(c).setTitle("清除离线记录？")
                    .setMessage("只删除下载到手机的副本。服务器记录、待上传数据、本机采集的轨迹和日记草稿都会保留。")
                    .setNegativeButton("取消",null).setPositiveButton("清除") { _,_ ->
                        clear.isEnabled = false
                        api.clearOffline { ok ->
                            clear.isEnabled = true
                            if (ok) {
                                insights.invalidate()
                                review.removeAllViews()
                                health.removeAllViews()
                                route.resetAccess()
                            }
                            Toast.makeText(c,if (ok) "已清除离线记录" else "清除失败，请重试",Toast.LENGTH_SHORT).show()
                        }
                    }.show()
            }
            put(clear,12)
        },16)
        advanced.put(panel().apply {
            put(label("旧版轨迹（可选）",18,ink,true))
            put(label("旧轨迹码仅能读取最近 7 天的路线。手机上传码能读取历史足迹时无需填写。",14,subtle),6)
            put(label("轨迹服务地址（HTTPS）",14,subtle),14)
            put(routeUrl,6)
            put(label("轨迹只读授权码",14,subtle),14)
            put(routeToken,6)
            put(action("保存并查看") { controls.saveRoute(routeUrl.text.toString(),routeToken.text.toString()) }
                .apply { tone(jade,Color.WHITE) },16)
            put(forget.apply { tone(fog,errorInk) },8)
        },16)
        list.put(action("高级设置 · 兼容旧授权") {
            advanced.isVisible = !advanced.isVisible
        },16)
        list.put(advanced)
        list.put(label("KnowMe 知我  ·  ${BuildConfig.VERSION_NAME}",13,subtle).apply { gravity=Gravity.CENTER },24)
    }

    fun status(running:Boolean, until:Long, mode:String, permissions:List<Boolean>) {
        val paused = until > System.currentTimeMillis()
        date.text = clock(System.currentTimeMillis(),"M 月 d 日  EEEE")
        state.text = when {
            !running -> "未启动"
            paused -> "已暂停"
            else -> "记录中"
        }
        state.background = c.surface(if (running && !paused) mint else 0xFFFFF1DB.toInt(),20)
        state.setTextColor(if (running && !paused) jade else amber)
        stateDetail.text = when {
            !running -> "开启记录后，手机会在后台采集位置和应用使用时间。"
            paused -> "将在 ${clock(until)} 自动恢复记录"
            mode == "idle_precise" -> "精准模式 · 静止时约每 30 秒定位一次"
            mode == "moving_fast" -> "精准模式 · 快速移动时约每 8 秒定位一次"
            mode == "moving" -> "精准模式 · 移动时约每 20 秒定位一次"
            else -> "精准模式 · 等待定位"
        }
        pause.isVisible = running
        pause.text = if (paused) "恢复记录" else "暂停 30 分钟"
        toggle.text = if (running) "停止记录" else "开始记录"
        if (running) toggle.tone(fog,errorInk) else toggle.tone(jade,Color.WHITE)
        permissionTitle.text = "权限检查   ${permissions.count { it }} / 5"
        permissions.forEachIndexed { i, granted ->
            grantState[i].text = if (granted) "已开启" else "去开启 ›"
            grantState[i].setTextColor(if (granted) jade else amber)
        }
        access.isVisible = !permissions[2]
        if (!permissions[2]) {
            assisted.isVisible = false
            readings = null
            comparison.isVisible = false
            showUsage(null)
        }
    }

    fun assist(connected: Boolean, accessGranted: Boolean, tracking: Boolean, paused: Boolean,
               result: Pair<Long,Today>?) {
        assistNote.text = when {
            !connected -> "只需主空间的 KnowMe。开启后自动补计微信和抖音，背屏不计入。"
            !accessGranted -> "服务已连接，请先开启「使用情况访问」。"
            !tracking -> "记录已停止，开始记录后恢复补计。"
            paused -> "记录已暂停，恢复后继续补计。"
            else -> "全天补计已开启 · 微信和抖音按应用合并，重叠时段只算一次，背屏不计入。"
        }
        assistButton.text = if (connected) "关闭双开时长" else "开启双开时长"
        if (connected) assistButton.tone(fog,subtle) else assistButton.tone(jade,Color.WHITE)
        xiaomi.isVisible = result != null
        snapshot.isVisible = connected
        readHint.isVisible = connected
        xiaomi.text = result?.let { (at, data) ->
            fun minutes(value: Int?) = value?.let { formatUsage(it * 60_000L) } ?: "未读到"
            "小米今日统计  ·  ${clock(at)}\n${minutes(data.totalMin)}\n微信 ${minutes(data.wechatMin)}  ·  抖音 ${minutes(data.douyinMin)}"
        }.orEmpty()
    }

    fun showComparison(value: Comparison) {
        assisted.isVisible = value.supplementMs > 0
        assisted.text = "已含双开补计 ${formatUsage(value.supplementMs)}"
        showUsage(value.knowMe)
        if (readings == value) return
        readings = value
        renderComparison()
    }

    private fun renderComparison(): Unit {
        val value = readings ?: return
        val system = value.systemApps
        val local = value.knowMe?.apps.orEmpty().groupBy { it.first }
        with(c) {
        comparison.apply {
            isVisible = true
            removeAllViews()
            put(label("系统用量对照",18,ink,true))
            fun metric(name: String, ms: Long?): Unit {
                put(row().apply {
                    put(label(name,14,subtle),width=0,weight=1f)
                    put(label(ms?.let(::formatUsage) ?: "数据不足",15,ink,true),width=FIT)
                },10)
            }
            metric("KnowMe 前台记录",value.knowMe?.totalMs)
            metric("系统各应用合计",system?.sumOf { it.second })
            metric("已解锁时长估算",value.unlockedMs)
            if (!system.isNullOrEmpty()) {
                fun pair(name: String, raw: String, recorded: String, header: Boolean = false): Unit {
                    put(row().apply {
                        put(label(name,13,if (header) subtle else ink),width=0,weight=1.1f)
                        listOf(raw,recorded).forEach { item ->
                            put(label(item,13,if (header) subtle else jade).apply { gravity = Gravity.END },
                                width=0,weight=1f,gap=6)
                        }
                    }, if (header) 18 else 10)
                }
                pair("应用","Android","KnowMe",true)
                val names = system.groupBy { it.first }
                (if (moreSystem) names.entries.toList() else names.entries.take(3)).forEach { (name,rows) ->
                    val own = local[name]?.sumOf { it.second }
                    pair(name,formatUsage(rows.sumOf { it.second }),own?.let(::formatUsage) ?: "—")
                }
                if (names.size > 3) put(action(if (moreSystem) "收起对照" else "查看全部对照") {
                    moreSystem = !moreSystem
                    renderComparison()
                },14)
                put(label("系统数据从 ${clock(value.systemStartMs)} 起，可能包含桌面、分屏重叠和暂停记录的时间。与小米「屏幕使用时长」的口径可能不同。",13,subtle),12)
            } else {
                put(label("Android 暂未返回可单独归到今天的应用统计。",13,subtle),12)
            }
        }
        }
    }

    fun showUsage(value: TodayUsage?) {
        val changed = usage != value
        usage = value
        total.text = if (value == null) "—" else formatUsage(value.totalMs)
        hours.isVisible = value != null
        hours.bind(value?.hourlyMs.orEmpty())
        if (changed || ranking.childCount == 0) renderApps()
    }

    private fun renderApps() = with(c) {
        ranking.removeAllViews()
        val apps = usage?.apps.orEmpty()
        expand.isVisible = apps.size > 3
        expand.text = if (expanded) "收起" else "查看全部 ${apps.size} 个应用"
        if (apps.isEmpty()) {
            ranking.put(label(if (usage == null) "暂时无法读取屏幕使用时间" else "今天还没有应用记录",14,subtle))
        }
        (if (expanded) apps else apps.take(3)).forEachIndexed { i,(name,ms) ->
            ranking.put(row().apply {
                put(label("${i+1}",14,jade,true),width=dp(24))
                put(label(name,15),width=0,weight=1f)
                put(label(formatUsage(ms),14,subtle),width=FIT,gap=6)
            },10)
        }
    }

    fun details(place: String, stats: String, pending: String, result: String, days: List<RouteDay>, enabled: Boolean) {
        location.text = place
        activity.text = stats
        queue.text = pending
        syncState.text = result
        keep.isChecked = enabled
        route.update(days, enabled)
    }
}
