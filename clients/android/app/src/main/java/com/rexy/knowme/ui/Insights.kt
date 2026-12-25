package com.rexy.knowme.ui

import android.widget.LinearLayout
import java.time.DayOfWeek
import java.time.YearMonth
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

import com.rexy.knowme.data.MobileApi

/** The three read-only insight tabs used by the mobile app.
 *
 * This class intentionally owns no network client and no activity state.  The host can
 * call [show] repeatedly when the selected tab or date changes.  Every request carries
 * a generation number, so a slow response from the previous day cannot overwrite the
 * current screen.
 */
internal class Insights(
    private val c: android.content.Context,
    private val api: MobileApi,
    private val onNote: (LocalDate, Long?) -> Unit,
) {
    private var generation = 0
    private val dayFormat = DateTimeFormatter.ofPattern("yyyy/M/d", Locale.CHINA)

    /** Drop any in-flight callback before the host navigates to another screen. */
    fun invalidate() { generation++ }

    fun show(host: LinearLayout, tab: String, date: LocalDate, force: Boolean = false) {
        val mine = ++generation
        host.removeAllViews()
        host.orientation = LinearLayout.VERTICAL
        if (!api.configured) {
            host.put(c.panel().apply {
                put(c.label("还没有连接私人服务器", 18, ink, true))
                put(c.label("在「设置 → 服务器连接」填写原来的手机上传码和地址。", 14, subtle), 8)
            })
            return
        }
        if (!tab.equals("health", ignoreCase = true) && !api.life) {
            host.put(c.panel().apply {
                put(c.label("需要生活记录授权", 18, ink, true))
                put(c.label("当前使用仅健康授权。如已开通手机上传码，可在「设置 → 高级设置」中停止使用独立授权。", 14, subtle), 8)
            }, 10)
            return
        }
        val calendar = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        host.put(c.row().apply {
            put(c.action("‹") { show(host,tab,date.minusDays(1)) }.apply {
                contentDescription = "上一天"
                isEnabled = date > LocalDate.of(2000,1,1)
            },width=c.dp(48))
            put(c.action("${date.format(dayFormat)}  ▾") {
                if (calendar.childCount > 0) calendar.removeAllViews() else {
                    val marked = mutableSetOf<LocalDate>()
                    var displayedDates: JSONObject? = null
                    fun draw() {
                        calendar.removeAllViews()
                        calendar.put(showRecordCalendar(c,date,marked) { selected -> show(host,tab,selected) })
                    }
                    draw()
                    if (tab == "health") api.observe("health/dates") { result ->
                        if (generation != mine || calendar.childCount == 0) return@observe
                        if (displayedDates === result.data) return@observe
                        displayedDates = result.data
                        val days = result.data?.optJSONArray("dates")
                        marked.clear()
                        if (days != null) for (i in 0 until days.length()) {
                            runCatching { marked.add(LocalDate.parse(days.getString(i))) }
                        }
                        draw()
                    }
                }
            }.apply { contentDescription = "${title(tab)}，打开日历"; textSize=14f; setPadding(0,0,0,0) },width=0,weight=1f,gap=6)
            put(c.action("›") { show(host,tab,date.plusDays(1)) }.apply {
                contentDescription = "下一天"
                isEnabled = date < LocalDate.now()
            },width=c.dp(48),gap=6)
            put(c.action("今天") { show(host,tab,LocalDate.now()) },width=c.dp(60),gap=6)
        })
        host.put(calendar,6)
        val update = c.label("正在读取记录…",13,subtle)
        host.put(c.row().apply {
            put(update,width=0,weight=1f)
            put(c.action("刷新") { show(host,tab,date,true) },width=c.dp(66),gap=6)
        },4)
        host.put(content)
        content.put(c.label("正在读取服务器记录…",14,subtle),12)
        var displayed: JSONObject? = null
        api.observe(pathFor(tab,date),force) { result ->
            if (generation != mine) return@observe
            update.text = labelFor(result)
            val json = result.data
            if (json != null && displayed === json) return@observe
            displayed = json
            content.removeAllViews()
            if (json == null) {
                content.put(c.label(result.error ?: "读取失败",15,errorInk),12)
                content.put(c.action("重试") { show(host,tab,date,true) },10)
            } else when (tab) {
                "health" -> renderHealth(content,json,date)
                "timeline" -> renderTimeline(content,json,date)
                else -> renderHistory(content,json,date)
            }
        }
        if (tab == "health") healthExtras(host,date,mine,force)
    }

    private fun labelFor(result: MobileApi.Read): String {
        val checked = clock(result.checkedMs,"M/d HH:mm")
        return when {
            result.data == null -> "没有可用的离线记录"
            result.refreshing -> "手机已保存 · 正在检查更新"
            result.error != null -> "更新未完成 · 显示手机已保存记录 · 上次确认 $checked"
            result.cached -> "手机已保存 · 上次确认 $checked"
            else -> "已确认最新记录 · $checked"
        }
    }

    private fun pathFor(tab: String, date: LocalDate): String = when (tab.lowercase(Locale.ROOT)) {
        "health" -> "health/${date}"
        "timeline" -> "day/${date}"
        else -> "trends/${date}?days=30"
    }

    private fun title(tab: String) = when (tab.lowercase(Locale.ROOT)) {
        "health" -> "健康"
        "timeline" -> "生活时间轴"
        else -> "历史趋势"
    }

    private fun renderHealth(host: LinearLayout, o: JSONObject, date: LocalDate) {
        val summary = o.optJSONObject("health_summary") ?: JSONObject()
        val sleep = o.opt("sleep")
        val sleepMin = sleepMinutes(sleep)
        host.put(metricCard(listOf(
            "睡眠" to duration(sleepMin * 60_000L),
            "步数" to (summary.intOrNull("steps")?.let(::number) ?: "暂无"),
            "活动热量" to (summary.intOrNull("active_kcal")?.let { "$it kcal" } ?: "暂无"),
            "最近心率" to heart(summary),
        )), 10)
        host.healthDetails(o,date)
        host.put(c.action("为这一天写日记") { onNote(date,null) },10)
    }

    private fun healthExtras(host: LinearLayout, date: LocalDate, mine: Int, force: Boolean) {
        val sync = c.label("正在检查同步状态…",13,subtle)
        host.put(sync,10)
        api.observe("health/status",force) { result ->
            if (generation != mine) return@observe
            val status = result.data
            val last = status?.optJSONObject("sync")?.optLong("last_success_ms")
            val issue = (if (status == null) result.error else if (result.error != null) "显示上次同步状态" else null)
                ?: healthIssue(status,System.currentTimeMillis())
            sync.text = c.getString(com.rexy.knowme.R.string.review_last_sync,clock(last,"M/d HH:mm"),issue?.let { "  ·  $it" }.orEmpty())
            sync.setTextColor(if (issue == null) subtle else amber)
        }
        val trendSlot = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        host.put(c.row().apply {
            put(c.label("趋势", 16, ink, true), width = 0, weight = 1f)
            put(c.action("7 天") { loadTrend(trendSlot, date, mine, 7) }, width = c.dp(72), gap = 4)
            put(c.action("30 天") { loadTrend(trendSlot, date, mine, 30) }, width = c.dp(78), gap = 4)
        }, 10)
        host.put(trendSlot)
        loadTrend(trendSlot, date, mine, 7, force)
    }

    private var trendRequest = 0
    private fun loadTrend(slot: LinearLayout, date: LocalDate, mine: Int, requested: Int, force: Boolean = false) {
        val stamp = ++trendRequest
        slot.removeAllViews()
        val status = c.label("正在读取 $requested 天趋势…",13,subtle)
        val graph = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        slot.put(status,10)
        slot.put(graph)
        var displayed: JSONObject? = null
        api.observe("health/trends/$date?days=$requested",force) { result ->
            if (mine != generation || stamp != trendRequest) return@observe
            status.text = labelFor(result)
            val trend = result.data
            if (trend != null && displayed === trend) return@observe
            displayed = trend
            graph.removeAllViews()
            val days = trend?.optJSONArray("days")
            if (days == null) {
                graph.put(c.label(result.error ?: "暂无趋势数据",14,amber),8)
                return@observe
            }
            val rows = days.objects()
            graph.put(c.panel().apply {
                put(c.label("截至 $date 的 $requested 天",17,ink,true))
                val sleep = averageDuration(rows.mapNotNull { it.intOrNull("sleep_min") })
                val steps = averageInt(rows.mapNotNull { it.intOrNull("steps") })
                put(c.label("平均睡眠 $sleep  ·  平均步数 $steps",14,subtle),8)
                trend(days,"sleep_min","睡眠 · 分钟",0xff5a56bb.toInt())
                trend(days,"steps","步数",jade)
                trend(days,"active_kcal","活动热量 · kcal",amber)
                trend(days,"hr_avg","平均心率 · 次/分",0xffbf475b.toInt())
                trend(days,"stress_avg","平均压力",jade)
                trend(days,"spo2_avg","平均血氧 · %",0xff3178ca.toInt())
            },10)
        }
    }

    private fun renderTimeline(host: LinearLayout, o: JSONObject, date: LocalDate) {
        val events = timelineEvents(o).objects()
        host.put(c.panel().apply {
            put(c.label("生活时间轴   ·   ${events.size} 条",17,ink,true))
            put(c.label(if (events.isEmpty()) "当天暂无记录" else "点一条记录，给这个时刻写日记。",13,subtle),6)
            val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            put(list)
            var offset = 0
            val more = c.action("展开更多") {}
            fun appendRows() {
                for (e in events.drop(offset).take(45)) {
                    offset++
                    val at = e.optLong("start_ms")
                    val end = e.optLong("end_ms")
                    val name = e.optString("label")
                    list.put(c.row().apply {
                        put(c.label(clock(at),14,jade,true),width=c.dp(58))
                        put(c.label(name,14,ink),width=0,weight=1f,gap=4)
                        if (end>at) put(c.label(formatUsage(end-at),12,subtle),width=FIT,gap=6)
                        minimumHeight = c.dp(42)
                        setOnClickListener { onNote(date,at) }
                    },4)
                }
                more.visibility = if (offset<events.size) android.view.View.VISIBLE else android.view.View.GONE
            }
            more.setOnClickListener { appendRows() }
            appendRows()
            put(more,10)
            put(c.action("为这一天写日记") { onNote(date,null) },10)
        },10)
    }

    /** Older servers return the source arrays rather than a pre-built events array. */
    private fun timelineEvents(o: JSONObject): JSONArray {
        val rows = mutableListOf<JSONObject>()
        fun collectRaw(raw: Any?, label: String, nameKey: String? = null) {
            val array = when (raw) {
                is JSONArray -> raw
                is JSONObject -> JSONArray().put(raw)
                else -> return
            }
            for (i in 0 until array.length()) {
                val source = array.optJSONObject(i) ?: continue
                val start = source.optLong("start_ms", source.optLong("timestamp_ms", source.optLong("bed_ms", 0L)))
                val end = source.optLong("end_ms", source.optLong("wake_ms", start))
                if (start <= 0L) continue
                val name = nameKey?.takeUnless { source.isNull(it) }?.let { source.optString(it) }.orEmpty()
                val kind = source.optString("seg_type")
                val kindLabel = when (kind) {
                    "stay" -> "停留"
                    "brief_stop" -> "短暂停留"
                    "gap" -> "定位空白"
                    "trip" -> "出行"
                    else -> if (label == "睡眠" && (source.optBoolean("is_nap") || source.optInt("is_nap")==1)) "小憩" else label
                }
                if (label == "睡眠" && end > start) rows.add(JSONObject()
                    .put("start_ms",end).put("label",if (kindLabel=="睡眠") "起床" else "小憩结束"))
                rows += JSONObject().apply {
                    put("start_ms", start)
                    put("end_ms", end)
                    put("label", if (name.isBlank()) kindLabel else "$kindLabel · $name")
                }
            }
        }
        collectRaw(o.opt("sleep"), "睡眠")
        collectRaw(o.opt("workouts"),"运动","sport_name")
        val usage = o.optJSONObject("screen_usage")
        collectRaw(usage?.optJSONArray("phone_timeline"), "手机使用", "app_name")
        collectRaw(usage?.optJSONArray("pc_timeline"), "电脑使用", "app_name")
        collectRaw(o.opt("spatial_segments"), "出行", "place_name")
        rows.sortBy { it.optLong("start_ms") }
        return JSONArray().apply { rows.forEach(::put) }
    }

    private fun renderHistory(host: LinearLayout, o: JSONObject, date: LocalDate) {
        val mine = generation
        val days = o.optJSONArray("days").objects()
        val current = days.lastOrNull() ?: return host.put(c.label("当天暂无数据"),12)
        host.put(metricCard(listOf(
            "手机" to formatUsage(current.optLong("phone_ms")),
            "电脑" to formatUsage(current.optLong("pc_ms")),
            "深夜 0–6 时" to formatUsage(current.optLong("night_ms")),
            "最长连续" to formatUsage(current.optLong("longest_ms"))
        )),10)
        val unlock = c.label("正在读取手机解锁记录…",14,subtle)
        host.put(unlock,8)
        api.local({ LocalUsageInsights.unlockCount(c.applicationContext,date) }) { value ->
            if (generation == mine) unlock.text = c.getString(com.rexy.knowme.R.string.review_unlocks,value?.let { "$it 次" } ?: "系统未提供记录")
        }
        val slot = LinearLayout(c).apply { orientation=LinearLayout.VERTICAL }
        fun render(count: Int) {
            val rows = days.takeLast(count)
            slot.removeAllViews()
            slot.put(c.panel().apply {
                put(c.label("${rows.first().optString("date")} 至 $date",16,ink,true))
                val union = rows.sumOf { it.optLong("screen_union_ms") }
                val phone = rows.sumOf { it.optLong("phone_ms") }
                val pc = rows.sumOf { it.optLong("pc_ms") }
                put(c.label("跨设备去重   ${formatUsage(union)}",18,jade,true),10)
                put(c.label("手机 ${formatUsage(phone)} · 电脑 ${formatUsage(pc)}",14,subtle),6)
                put(c.label("同时使用 ${formatUsage((phone+pc-union).coerceAtLeast(0L))}",13,subtle),4)
                if (count>1) {
                    val series = JSONArray(rows)
                    trend(series,"phone_ms","手机使用 · 分钟",jade,60_000f)
                    trend(series,"pc_ms","电脑使用 · 分钟",0xff5a56bb.toInt(),60_000f)
                }
            },10)
            slot.put(c.panel().apply {
                put(c.label("应用使用对比",17,ink,true))
                val apps = rows.flatMap { it.optJSONArray("phone_apps").objects() }
                    .groupBy { it.optString("app_name") }.mapValues { (_,sessions) -> sessions.sumOf { it.optLong("duration_ms") } }
                    .entries.sortedByDescending { it.value }
                if (apps.isEmpty()) put(c.label("这段时间暂无手机应用记录",14,subtle),8)
                fun addApps(entries: List<Map.Entry<String,Long>>) {
                    for ((name,ms) in entries) {
                        put(c.row().apply {
                            put(c.label(name,14,ink,true),width=0,weight=1f)
                            put(c.label(formatUsage(ms),13,jade),width=FIT)
                        },12)
                        put(android.widget.ProgressBar(c,null,android.R.attr.progressBarStyleHorizontal).apply {
                            progressTintList=android.content.res.ColorStateList.valueOf(jade)
                            max=1000
                            progress=(1000L*ms/maxOf(1L,apps.first().value)).toInt()
                        },3,c.dp(6))
                    }
                }
                addApps(apps.take(10))
                if (apps.size>10) {
                    val expand = c.action("查看其余 ${apps.size-10} 个应用") {}
                    expand.setOnClickListener { removeView(expand); addApps(apps.drop(10)) }
                    put(expand,10)
                }
            },12)
            if (count>1) slot.put(c.panel().apply {
                put(c.label("按天查看   ·   点日期查看明细",16,ink,true))
                for (row in rows.asReversed()) {
                    val day = row.optString("date")
                    put(c.label("$day   ·   去重 ${formatUsage(row.optLong("screen_union_ms"))}",14,jade,true).apply {
                        setOnClickListener { show(host.parent as LinearLayout,"history",LocalDate.parse(day)) }
                    },14)
                    put(c.label("手机 ${formatUsage(row.optLong("phone_ms"))}   电脑 ${formatUsage(row.optLong("pc_ms"))}",13,subtle),4)
                }
            },12)
        }
        host.put(c.row().apply {
            listOf(1,7,30).forEach { count ->
                put(c.action(if (count==1) "当天" else "$count 天") { render(count) },width=0,weight=1f,gap=4)
            }
        },12)
        host.put(slot)
        render(7)
    }

    private fun metricCard(items: List<Pair<String,String>>) = c.panel().apply {
        items.chunked(2).forEachIndexed { index, pair ->
            put(c.row().apply {
                for ((name,value) in pair) put(LinearLayout(c).apply {
                    orientation = LinearLayout.VERTICAL
                    put(c.label(name,13,subtle))
                    put(c.label(value,18,ink,true),3)
                },width=0,weight=1f)
            },if(index>0) 14 else 0)
        }
    }

    private fun heart(o: JSONObject): String {
        val n = o.optInt("hr_latest", o.optInt("hr_avg", 0))
        return if (n > 0) "$n 次/分" else "暂无"
    }

    private fun sleepMinutes(raw: Any?): Int {
        fun one(o: JSONObject): Int {
            val direct = o.optInt("minutes", o.optInt("duration_min", o.optInt("total_min", 0)))
            if (direct > 0) return direct
            val start = o.optLong("bed_ms", o.optLong("start_ms", 0L))
            val end = o.optLong("wake_ms", o.optLong("end_ms", 0L))
            return if (end > start) ((end - start) / 60_000L).toInt() else 0
        }
        return when (raw) {
            is JSONObject -> one(raw)
            is JSONArray -> (0 until raw.length()).sumOf { raw.optJSONObject(it)?.let(::one) ?: 0 }
            else -> 0
        }
    }

    private fun duration(ms: Long): String {
        if (ms <= 0L) return "暂无"
        val min = (ms + 30_000L) / 60_000L
        return if (min < 60) "$min 分钟" else "${min / 60} 小时 ${min % 60} 分钟".replace(" 0 分钟", "")
    }

    private fun averageInt(values: List<Int>): String =
        if (values.isEmpty()) "暂无" else number(values.sum() / values.size)

    private fun averageDuration(values: List<Int>): String =
        if (values.isEmpty()) "暂无" else duration(values.sum().toLong() * 60_000L / values.size)

    private fun JSONObject.intOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun number(n: Int): String = String.format(Locale.CHINA, "%,d", n)
}

/** Reusable month calendar.  A red dot means the server has at least one saved record
 * for that date.  It does not infer a dot from a running collector or a pending upload. */
internal fun showRecordCalendar(
    c: android.content.Context,
    date: LocalDate,
    marked: Set<LocalDate>,
    onSelect: (LocalDate) -> Unit,
): LinearLayout {
    val root = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(c.dp(8), c.dp(4), c.dp(8), c.dp(4))
        background = c.surface(0xF8FFFFFF.toInt(), 16)
    }
    var month = YearMonth.from(date)
    fun draw() {
        root.removeAllViews()
        root.put(c.row().apply {
            val previous = c.action("‹") { month = month.minusMonths(1); draw() }
            val following = c.action("›") { month = month.plusMonths(1); draw() }
            previous.isEnabled = month > YearMonth.of(2000,1)
            following.isEnabled = month < YearMonth.now()
            put(previous, width = c.dp(44))
            put(c.label("${month.year} 年 ${month.monthValue} 月", 15, ink, true), width = 0, weight = 1f, gap = 5)
            put(following, width = c.dp(44), gap = 5)
        }, 0)
        val names = listOf("一", "二", "三", "四", "五", "六", "日")
        root.put(c.row().apply { names.forEach { put(c.label(it, 11, subtle, true), width = 0, weight = 1f, gap = 1) } }, 3)
        val first = month.atDay(1)
        val offset = (first.dayOfWeek.value - DayOfWeek.MONDAY.value + 7) % 7
        val total = offset + month.lengthOfMonth()
        val rows = ((total + 6) / 7).coerceAtLeast(5)
        repeat(rows) { row ->
            root.put(c.row().apply {
                repeat(7) { col ->
                    val number = row * 7 + col - offset + 1
                    if (number !in 1..month.lengthOfMonth()) {
                        put(c.label("", 12), width = 0, weight = 1f, gap = 1)
                    } else {
                        val day = month.atDay(number)
                        val markedDay = day in marked
                        val button = c.action(if (markedDay) "$number  •" else number.toString()) { onSelect(day) }
                        button.textSize = 13f
                        button.setPadding(0,0,0,0)
                        button.isEnabled = day <= LocalDate.now() && day.year >= 2000
                        if (markedDay) {
                            val label = android.text.SpannableString("$number •")
                            label.setSpan(android.text.style.ForegroundColorSpan(0xffd63232.toInt()),label.length-1,label.length,0)
                            button.text = label
                            button.contentDescription = "$day，有记录"
                        }
                        if (day == date) button.background = c.surface(mint, 12)
                        put(button, width = 0, weight = 1f, gap = 1)
                    }
                }
            }, 2)
        }
    }
    draw()
    return root
}
