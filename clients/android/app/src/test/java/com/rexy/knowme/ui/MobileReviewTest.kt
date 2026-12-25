package com.rexy.knowme.ui

import android.content.Context
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.data.RouteDay
import com.rexy.knowme.data.RoutePoint
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="zh-rCN-w360dp-h800dp-mdpi")
class MobileReviewTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val host = LinearLayout(context)
    private val day = LocalDate.of(2025,12,19)
    private var saved = ""
    private var revision = "r1"
    private val api = MobileApi(context) { url,_,path,body,_ ->
        val ok = JSONObject().put("ok",true)
        when {
            url != "https://test.invalid" -> null to "wrong server"
            path.endsWith("status") -> ok.put("sync",JSONObject().put("state","succeeded")) to null
            path.startsWith("history/") -> JSONObject().put("type","FeatureCollection")
                .put("features",JSONArray().put(JSONObject("""{"type":"Feature","geometry":{"type":"Point","coordinates":[121,31]},"properties":{"seg_type":"stay","place_name":"美术馆","start_ms":1000,"end_ms":121000}}""")))
                .put("gaps",JSONArray().put(JSONObject().put("start_ms",300000).put("end_ms",800000))) to null
            path.startsWith("journal/") -> {
                if (body != null && body.optString("expected_revision") != revision) null to "日记已在别处修改"
                else {
                    if (body != null) {
                        saved = body.getString("handwritten")
                        revision += "x"
                    }
                    ok.put("handwritten",saved).put("revision",revision).put("auto_block","简要记录") to null
                }
            }
            path == "health/dates" -> ok.put("dates",JSONArray().put(day)) to null
            path.contains("trends/") -> ok.put("days",JSONArray().put(JSONObject()
                .put("date",day).put("night_ms",60000).put("phone_ms",180000).put("pc_ms",120000)
                .put("screen_union_ms",240000).put("steps",5231).put("longest_ms",120000)
                .put("phone_apps",JSONArray().put(JSONObject().put("app_name","阅读").put("duration_ms",120000))))) to null
            path.startsWith("health/") -> ok.put("sleep",JSONArray().put(JSONObject().put("total_min",90)
                .put("deep_min",31).put("is_nap",true))).put("health_summary",JSONObject()
                .put("steps",1000).put("hr_series",JSONArray().put(JSONArray().put(12345).put(85))))
                .put("workouts",JSONArray().put(JSONObject().put("sport_name","游泳"))) to null
            path.startsWith("day/") -> ok.put("sleep",JSONArray().put(JSONObject().put("bed_ms",1000).put("wake_ms",2000)))
                .put("screen_usage",JSONObject().put("phone_timeline",JSONArray().put(JSONObject()
                    .put("app_name","阅读").put("start_ms",3000))).put("pc_timeline",JSONArray()
                    .put(JSONObject().put("app_name","画图").put("start_ms",4000))))
                .put("spatial_segments",JSONArray().put(JSONObject().put("start_ms",2500)
                    .put("seg_type","stay").put("place_name","公园"))) to null
            else -> null to "unexpected request"
        }
    }
    private fun waitFor(condition: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Timed out while waiting for simulated API. Labels: ${labels()}")
    }
    private fun labels() = host.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
    private fun click(title:String) = host.descendants.filterIsInstance<TextView>().first { it.text.toString() == title }.performClick()
    private fun connect(scope: String = "life") {
        var ready = false
        api.connect("https://test.invalid","km_${scope}_"+"x".repeat(43)) { ready = it == null }
        waitFor { ready }
    }
    @After fun close() {
        api.forget()
        api.close()
        context.getSharedPreferences("diary_drafts",0).edit().clear().commit()
    }

    @Test fun badReplacementKeepsThePreviousGrantAndScope() {
        connect("health")
        assertTrue(api.configured)
        assertFalse(api.life)
        var rejected = false
        api.connect("https://offline.invalid","km_life_"+"a".repeat(43)) { rejected = it!=null }
        waitFor { rejected }
        assertEquals("https://test.invalid",api.origin)
        assertFalse(api.life)
        assertFalse(MobileApi.valid("km_route_"+"x".repeat(43)))
        Insights(context,api) { _,_-> }.show(host,"history",day)
        assertTrue("需要生活记录授权" in labels())
    }

    @Test fun diaryPersistsOfflineAndProtectsConflictingNotes() {
        val page = Diary(context,api)
        page.show(host,day)
        fun editor() = host.descendants.filterIsInstance<EditText>().first()
        editor().setText("离线记录")
        page.show(host,day)
        assertEquals("离线记录",editor().text.toString())
        connect()
        saved="电脑日记"
        page.show(host,day)
        waitFor { labels().any { it.startsWith("两份日记") } }
        assertEquals("离线记录",editor().text.toString())
        click("在电脑版本后追加手机草稿")
        click("保存到同步日记")
        waitFor { "已与电脑同步" in labels() }
        assertEquals("电脑日记\n\n离线记录",saved)
        revision = "new-remote"
        editor().append("补记")
        click("保存到同步日记")
        waitFor { labels().any { it.contains("在别处修改") } }
        assertFalse(saved.contains("补记"))
        assertTrue(editor().text.endsWith("补记"))
    }

    @Test fun healthUsesRealArraysAndRendersTrends() {
        connect("health")
        Insights(context,api) { _,_-> }.show(host,"health",day)
        waitFor { labels().any { it.startsWith("平均睡眠") } }
        assertTrue(labels().any { it.contains("深睡 31 分") })
        assertTrue(labels().any { it.contains("小憩") })
        assertTrue(labels().any { it.contains("游泳") })
        assertTrue(host.descendants.filterIsInstance<RecordCurve>().count() >= 2)
        click("30 天")
        waitFor { labels().any { it.endsWith("30 天") && it.startsWith("截至") } }
    }

    @Test fun timelineOrdersAllFourSourcesAndHistoryUsesUnion() {
        connect()
        val insights = Insights(context,api) { _,_-> }
        insights.show(host,"timeline",day)
        waitFor { "电脑使用 · 画图" in labels() }
        val lines = labels()
        assertEquals(listOf("睡眠","停留 · 公园","手机使用 · 阅读","电脑使用 · 画图"),
            lines.filter { it in listOf("睡眠","停留 · 公园","手机使用 · 阅读","电脑使用 · 画图") })
        insights.show(host,"history",day)
        waitFor { "阅读" in labels() }
        assertTrue(labels().any { it.contains("跨设备去重") && it.endsWith("4 分钟") })
        assertTrue(labels().any { it.contains("同时使用 1 分钟") })
    }

    @Test fun gapAlertsDoNotTreatNoHistoryAsAnOutage() {
        val now = 500_000_000L
        assertNull(healthIssue(JSONObject(),now))
        assertNotNull(healthIssue(JSONObject().put("health_ms",1),now))
        assertEquals("登录失效",healthIssue(JSONObject().put("sync",
            JSONObject().put("state","failed").put("error","登录失效")),now))
    }

    @Test fun rankingUsesStopsOnlyAndDoesNotMergeDistantLocations() {
        val p = RoutePoint(0,31.1,121.1,"gcj02",label="公园",stayEndMs=1000L)
        val segments = listOf(listOf(p),listOf(p.copy(timeMs=2000,stayEndMs=3000)),
            listOf(p.copy(lat=33.1)),listOf(p.copy(stayEndMs=null)))
        val day = RouteDay(day,segments,0.0,4,0,3000)
        assertEquals(listOf(2,1),rankedStays(day).map { it.size })
        for (heat in listOf(true,false)) {
            val map = WeekMap(context,day,heat)
            map.layout(0,0,360,230)
            map.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(360,230,android.graphics.Bitmap.Config.ARGB_8888)))
        }
    }

    @Test fun authorizedRoutesBeyondSevenDaysSurviveLocalRefreshAndShowGaps() {
        connect()
        lateinit var route: RoutePage
        val today = LocalDate.now()
        route = RoutePage(context,api) { route.loadHistory(it) }
        host.orientation = LinearLayout.VERTICAL
        route.build(host)
        val days = List(7) { RouteDay(today.minusDays(it.toLong()),emptyList(),0.0,0,null,null) }
        route.update(days,true)
        repeat(9) { click("前一天") }
        waitFor { "美术馆" in labels() && labels().any { it.startsWith("定位中断") } }
        route.update(days,true)
        assertEquals(today.minusDays(9),route.selectedDate)
        click("七天叠加")
        waitFor { host.descendants.any { it is WeekMap } }
        click("热力图")
        waitFor { host.descendants.any { it.contentDescription == "七天停留热力图" } }
        route.destroy()
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun narrowScreenRendersEachReviewPage() {
        connect()
        val insights = Insights(context,api) { _,_-> }
        for ((tab, marker) in listOf("timeline" to "起床","history" to "阅读","health" to "平均睡眠","diary" to "已与电脑同步")) {
            if (tab == "diary") Diary(context,api).show(host,day)
            else insights.show(host,tab,day)
            waitFor { labels().any { it.startsWith(marker) } }
            host.setBackgroundColor(0xffe8f4f2.toInt())
            host.orientation = LinearLayout.VERTICAL
            host.measure(android.view.View.MeasureSpec.makeMeasureSpec(288,android.view.View.MeasureSpec.EXACTLY),0)
            host.layout(0,0,288,host.measuredHeight)
            assertTrue(host.measuredHeight>100)
            val bitmap = android.graphics.Bitmap.createBitmap(288,host.height.coerceAtMost(1800),android.graphics.Bitmap.Config.ARGB_8888)
            host.draw(android.graphics.Canvas(bitmap))
            val out = java.io.File("build/reports/review-$tab.png")
            out.parentFile?.mkdirs()
            out.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
        }
    }
}
