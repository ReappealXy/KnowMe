package com.rexy.knowme.ui

import android.view.View
import android.widget.TextView
import android.widget.SeekBar
import androidx.core.view.descendants
import com.rexy.knowme.collector.UsageEventsTracker.TodayUsage
import com.rexy.knowme.collector.UsageEventsTracker.Comparison
import com.rexy.knowme.collector.UsageTimeline
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.data.RoutePoint
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.shared.Today
import java.time.LocalDate
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], qualifiers="zh-rCN-w360dp-h800dp-mdpi")
class DashboardTest {
    @After fun closeDatabase() { QueueDb.get(RuntimeEnvironment.getApplication()).close() }

    private val controls = object: Controls {
        var paused = false
        override fun pause() { paused = true }
        override fun toggle() {}
        override fun permission(index: Int) {}
        override fun manageAssist() {}
        override fun readToday() {}
        override fun sync() {}
        override fun guide() {}
        override fun save(url: String, token: String) {}
        override fun saveRoute(url: String, token: String) {}
        override fun forgetRoute() {}
        var routeDate: LocalDate? = null
        override fun requestRoute(date: LocalDate?) { routeDate = date }
        override fun retain(enabled: Boolean) {}
        override fun clearHistory() {}
    }

    @Test fun sameRoundingAsDesktop() {
        assertEquals("59 秒",formatUsage(59_999))
        assertEquals("1 分钟",formatUsage(89_999))
        assertEquals("2 分钟",formatUsage(90_000))
        assertEquals("1 小时 0 分钟",formatUsage(3570_000))
    }

    @Test fun preciseLocationReplacesOldSleepStatusAndKeepsPauseControls() {
        val ui = Dashboard(RuntimeEnvironment.getApplication(), controls)
        fun labels(mode: String, until: Long = 0L): List<String> {
            ui.status(true,until,mode,List(5){true})
            return ui.root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        }
        assertFalse(labels("stationary_sleep").any { it.contains("已暂停 GPS") || it.contains("静止省电") })
        for ((mode, seconds) in listOf("idle_precise" to 30, "moving" to 20, "moving_fast" to 8)) {
            val active = labels(mode)
            assertTrue(active.any { it.startsWith("精准模式") && it.contains("每 $seconds 秒定位") })
            assertTrue("暂停 30 分钟" in active)
        }
        val paused = labels("idle_precise",System.currentTimeMillis()+60_000L)
        assertTrue("已暂停" in paused && "恢复记录" in paused)
        assertFalse(paused.any { it.startsWith("精准模式") })
    }

    @Test fun validEmptyUsageDayDisplaysZeroInsteadOfUnavailable() {
        val scan = UsageTimeline.scan(emptyList(),1_000L,2_000L)
        assertTrue(scan.spans.isEmpty())
        assertEquals(2_000L,scan.cursor)
        assertEquals(List(24){0L},UsageTimeline.hourly(scan.spans,java.time.ZoneId.of("Asia/Shanghai")))
        assertEquals(0L,TodayUsage(0,List(0){"" to 0L},List(24){0L}).totalMs)
    }

    @Test fun comparisonClearlySeparatesSystemAndKnowMeSources() {
        val ui = Dashboard(RuntimeEnvironment.getApplication(),controls)
        ui.showComparison(Comparison(
            TodayUsage(322*60_000L,listOf("抖音" to 76*60_000L,"微信" to 42*60_000L),List(24){0L}),
            listOf("抖音" to 90*60_000L,"微信" to 50*60_000L),
            208*60_000L,System.currentTimeMillis()-60*60_000L))
        val texts = ui.root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue(texts.contains("KnowMe 前台记录"))
        assertTrue(texts.contains("系统各应用合计"))
        assertTrue(texts.contains("已解锁时长估算"))
        assertTrue(texts.contains("1 小时 16 分钟"))
        assertTrue(texts.any { it.startsWith("系统数据从") })
        assertTrue(texts.any { it.contains("可能包含桌面、分屏重叠") })
    }

    @Test fun supplementRequiresAccessAndXiaomiReadingStaysSeparate() {
        val ui = Dashboard(RuntimeEnvironment.getApplication(),controls)
        fun label(prefix: String) = ui.root.descendants.filterIsInstance<TextView>()
            .first { it.text.startsWith(prefix) }
        ui.assist(false,true,true,false,null)
        label("开启双开时长")
        assertEquals(View.GONE,label("读取小米今日统计").visibility)
        ui.assist(true,false,true,false,null)
        label("服务已连接，请先开启")
        ui.assist(true,true,true,true,null)
        label("记录已暂停")
        ui.assist(true,true,false,false,null)
        label("记录已停止")
        ui.showComparison(Comparison(
            TodayUsage(60_000L,listOf("微信" to 60_000L),List(24){0L}),
            null,null,null,16_000L))
        ui.assist(true,true,true,false,System.currentTimeMillis() to Today(120,33,null))
        label("全天补计已开启")
        label("关闭双开时长")
        label("已含双开补计 16 秒")
        assertEquals(View.VISIBLE,label("读取小米今日统计").visibility)
        val reference = label("小米今日统计").text
        assertTrue(reference.contains("2 小时 0 分钟"))
        assertTrue(reference.contains("微信 33 分钟  ·  抖音 未读到"))
        label("1 分钟")
        ui.assist(true,true,true,false,null)
        assertFalse(ui.root.descendants.filterIsInstance<TextView>().any { it.text.startsWith("小米今日统计") })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun tabsUsageRouteAndPause() {
        val ui = Dashboard(RuntimeEnvironment.getApplication(),controls)
        fun text(value:String) = ui.root.descendants.filterIsInstance<TextView>().first { it.text.toString() == value }
        ui.status(true,0L,"moving",List(5){true})
        ui.showUsage(TodayUsage(3600000, listOf("办公" to 3600000L),List(24){ if (it == 9) 3600000L else 0L }))
        val today = LocalDate.now()
        val point = RoutePoint(System.currentTimeMillis(),31.0,121.0,"gcj02")
        val segment = listOf(point.copy(timeMs=point.timeMs-100000),point.copy(lat=31.001,label="图书馆"))
        val day = RouteDay(today,listOf(segment),111.0,2,segment.first().timeMs,point.timeMs)
        ui.details("家","两条","无","暂无",listOf(day,RouteDay(today.minusDays(1),emptyList(),0.0,0,null,null)),true)
        text("1 小时 0 分钟")
        text("暂停 30 分钟").performClick()
        assertTrue(controls.paused)
        ui.root.descendants.filterIsInstance<android.widget.Button>().first { it.text == "轨迹" }.performClick()
        assertEquals(1,ui.selected)
        text("111 米")
        assertEquals(1,ui.root.descendants.filterIsInstance<SeekBar>().first().max)
        text("前一天").performClick()
        text("当天暂无有效定位")
        text("后一天").performClick()
        ui.root.descendants.filterIsInstance<android.widget.Button>().first { it.text == "设置" }.performClick()
        assertEquals(2,ui.selected)
        assertFalse(ui.token.isSaveEnabled)
        assertNotNull(ui.token.transformationMethod)
        val minutes = listOf(14,3,0,0,0,0,0,5,11,45,24,16,30,4,36,19,18,4,0,0,0,0,0,0)
        ui.showUsage(TodayUsage(minutes.sum()*60000L, listOf("微信" to 7000000L,"音乐" to 4500000L,"阅读" to 2200000L,"其他" to 400000L),minutes.map { it*60000L }))
        for (page in 0..2) {
            ui.select(page)
            for (width in listOf(320,390,640)) {
                ui.root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(640,View.MeasureSpec.EXACTLY))
                ui.root.layout(0,0,width,640)
                val nav = ui.root.getChildAt(1)
                assertTrue(nav.bottom < 640 && nav.height >= 48)
                assertTrue(ui.root.getChildAt(0).bottom < nav.top)
                if (width == 390) {
                    val bitmap = android.graphics.Bitmap.createBitmap(width,640,android.graphics.Bitmap.Config.ARGB_8888)
                    ui.root.draw(android.graphics.Canvas(bitmap))
                    val output = java.io.File("build/reports/dashboard-$page.png")
                    output.parentFile?.mkdirs()
                    output.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                }
            }
        }
    }

    @Test fun onlineRouteSurvivesLocalRefreshButNotDateChangesOrRevocation() {
        val ui = Dashboard(RuntimeEnvironment.getApplication(),controls)
        fun find(value: String) = ui.root.descendants.filterIsInstance<TextView>().first { it.text.toString() == value }
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val here = RoutePoint(1_000,31.0,121.0,"gcj02")
        val day = RouteDay(today,listOf(listOf(here)),0.0,1,1_000,1_000)
        val online = RouteDay(today,listOf(listOf(here,here.copy(timeMs=2_000,lat=31.001))),111.0,2,1_000,2_000)
        val local = listOf(day,day.copy(date=yesterday))
        ui.route.update(local,true)
        assertNull(controls.routeDate)
        ui.select(1)
        assertEquals(today,controls.routeDate)
        ui.route.remote(today,online,"电脑同步路线")
        ui.route.update(local,true)
        find("111 米")
        find("电脑同步路线")
        find("前一天").performClick()
        assertEquals(yesterday,controls.routeDate)
        ui.route.remote(today,online,"电脑同步路线")
        find("0 米")
        find("本机预览")
        find("后一天").performClick()
        ui.route.remote(today,online,"电脑同步路线")
        ui.route.remote(today,null,"授权已撤销")
        find("本机预览 · 授权已撤销")
        find("0 米")
        ui.route.remote(today,online,"电脑同步路线")
        ui.route.update(listOf(day.copy(date=today.plusDays(1))) + local,true)
        assertEquals(today.plusDays(1),controls.routeDate)
        find("本机预览")
        ui.select(2)
        assertNull(controls.routeDate)
        ui.routeSettings("https://test.invalid",true)
        assertFalse(ui.routeToken.isSaveEnabled)
        assertTrue(ui.routeToken.text.isEmpty())
        assertNotNull(ui.routeToken.transformationMethod)
    }

    @Test fun upgradeShowsOneConnectionAndNeverPrefillsSavedSecrets() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("knowme_prefs", 0)
        prefs.edit().putString("server_url","https://phone.invalid")
            .putString("write_token","original-phone-code").apply()
        val ui = Dashboard(app,controls)
        try {
            ui.select(2)
            fun find(label: String) = ui.root.descendants.filterIsInstance<TextView>().first { it.text.toString() == label }
            fun visible(view: View): Boolean = view.visibility == View.VISIBLE &&
                ((view.parent as? View)?.let { visible(it) } ?: true)
            assertTrue(visible(find("已沿用手机上传码")))
            assertFalse(visible(ui.token))
            assertFalse(visible(ui.routeToken))
            assertFalse(visible(find("独立授权（可选）")))
            find("更改连接").performClick()
            assertTrue(visible(ui.token))
            assertEquals("https://phone.invalid",ui.url.text.toString())
            assertFalse(ui.token.isSaveEnabled)
            assertTrue(ui.token.text.isEmpty())
            assertTrue(ui.root.descendants.filterIsInstance<TextView>().none { it.text.contains("original-phone-code") })
            find("高级设置 · 兼容旧授权").performClick()
            assertTrue(visible(ui.routeToken))
        } finally {
            ui.api.close()
            prefs.edit().clear().commit()
        }
    }

    @Test fun routeControlsRespectTimeStopsAndDayChanges() {
        val app = RuntimeEnvironment.getApplication()
        val ui = Dashboard(app,controls)
        val now = System.currentTimeMillis()
        val date = LocalDate.now()
        val point = RoutePoint(now-600_000,31.0,121.0,"gcj02")
        val day = RouteDay(date,listOf(listOf(point,point.copy(timeMs=now-420_000,lat=31.001)),
            listOf(point.copy(timeMs=now-300_000,label="示例公园",stayEndMs=now))),111.0,3,point.timeMs,now)
        val empty = RouteDay(date.minusDays(1),emptyList(),0.0,0,null,null)
        fun find(label: String) = ui.root.descendants.filterIsInstance<TextView>().first { it.text == label }
        ui.route.update(listOf(empty.copy(date=date),empty),true)
        ui.select(1)
        ui.setForeground(true)
        ui.route.remote(date,day,"服务器路线")
        assertFalse(com.rexy.knowme.Prefs.mapEnabled(app))
        find("停留地点  ·  1")
        find("示例公园")
        find("5 分钟")
        val slider = ui.root.descendants.filterIsInstance<SeekBar>().first()
        val main = shadowOf(Looper.getMainLooper())
        find("播放").performClick()
        assertEquals(0,slider.progress)
        main.idleFor(1,TimeUnit.SECONDS)
        find("暂停").performClick()
        main.idleFor(3,TimeUnit.SECONDS)
        assertEquals(0,slider.progress)
        find("播放").performClick()
        main.idleFor(1300,TimeUnit.MILLISECONDS)
        assertEquals(2,slider.progress)
        find("暂停").performClick()
        find("播放").performClick()
        assertEquals(2,slider.progress)
        ui.setForeground(false)
        find("播放")
        ui.setForeground(true)
        find("播放").performClick()
        find("前一天").performClick()
        assertEquals(View.GONE,find("播放").visibility)
        main.idleFor(10,TimeUnit.SECONDS)
        find("当天暂无有效定位")
        assertFalse(ui.root.descendants.filterIsInstance<TextView>().any { it.text.contains("示例公园") })
        ui.route.destroy()
    }

    @Test fun mapChoiceIsIndependentOfLocationAndOfflineReplay() {
        org.junit.Assume.assumeTrue(com.rexy.knowme.BuildConfig.AMAP_CONFIGURED)
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        try {
            val ui = Dashboard(activity,controls)
            activity.setContentView(ui.root)
            val cm = activity.getSystemService(android.net.ConnectivityManager::class.java)!!
            shadowOf(cm).setActiveNetworkInfo(null)
            val date = LocalDate.now()
            val a = RoutePoint(1000,31.0,121.0,"gcj02")
            val day = RouteDay(date,listOf(listOf(a,a.copy(lat=31.002,timeMs=10000))),222.0,2,1000,10000)
            ui.route.update(listOf(day),true)
            ui.select(1)
            ui.setForeground(true)
            fun find(value: String) = ui.root.descendants.filterIsInstance<TextView>().first { it.text == value }
            fun consent(which: Int) {
                find("启用高德地图").performClick()
                org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().getButton(which).performClick()
                shadowOf(Looper.getMainLooper()).idle()
            }
            val locationChoice = com.rexy.knowme.Prefs.isPrivacyAgreed(activity)
            consent(android.content.DialogInterface.BUTTON_NEGATIVE)
            assertFalse(com.rexy.knowme.Prefs.mapEnabled(activity))
            consent(android.content.DialogInterface.BUTTON_POSITIVE)
            assertTrue(com.rexy.knowme.Prefs.mapEnabled(activity))
            find("当前离线，显示示意图")
            find("播放").performClick()
            find("切回示意图").performClick()
            find("暂停")
            assertFalse(com.rexy.knowme.Prefs.mapEnabled(activity))
            assertEquals(locationChoice,com.rexy.knowme.Prefs.isPrivacyAgreed(activity))
            ui.route.destroy()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun retentionAndOutboxAreIndependent() {
        val db = QueueDb.get(RuntimeEnvironment.getApplication())
        val now = System.currentTimeMillis()
        val sample = JSONObject().put("lat",31).put("lon",121).put("coord_sys","gcj02")
        db.enqueueEvent("location.fix",now,sample)
        val batch = db.claimOrGetNextBatch(10)!!
        db.confirmBatchDelivered(batch.batchId)
        assertEquals(1,db.getRouteDays().first().pointCount)
        db.setRouteHistoryEnabled(false)
        db.enqueueEvent("location.fix",now+1,sample)
        db.clearRouteHistory()
        assertEquals(0,db.getRouteDays().first().pointCount)
        assertEquals(1,db.getQueueStats().first)
    }
}
