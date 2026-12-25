package com.rexy.knowme.ui

import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.data.RouteDay
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], qualifiers="zh-rCN-w360dp-h800dp-mdpi")
class OfflineViewsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val host = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
    private val today = LocalDate.now()
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var failure: String? = null
    private val api = MobileApi(app) { _,_,path,body,_ ->
        calls.add(if (body == null) path else "write:$path")
        when {
            failure != null -> null to failure
            path.startsWith("history/") -> JSONObject().put("type","FeatureCollection")
                .put("features",JSONArray().put(JSONObject("""{"type":"Feature","geometry":{"type":"Point","coordinates":[121,31]},"properties":{"seg_type":"stay","place_name":"图书馆","start_ms":1000,"end_ms":121000}}"""))) to null
            path.startsWith("journal/") -> JSONObject().put("ok",true)
                .put("handwritten",body?.getString("handwritten") ?: "同步原文")
                .put("revision",if (body == null) "r1" else "r2").put("auto_block","当天摘要") to null
            else -> null to "未知请求"
        }
    }

    @Before fun setUp() {
        assertTrue(Prefs.saveConnection(app,"https://test.invalid","offline-views-sample"))
        Prefs.mirrorRouteRetention(app,true)
    }

    @After fun tearDown() {
        api.close()
        app.getSharedPreferences("knowme_prefs",0).edit().clear().commit()
        app.getSharedPreferences("diary_drafts",0).edit().clear().commit()
    }

    private fun texts() = host.descendants.filterIsInstance<TextView>()
    private fun has(value: String) = texts().any { it.text.contains(value) }
    private fun click(value: String) = texts().first { it.text.toString() == value }.performClick()
    private fun waitFor(test: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idle()
            if (test()) return
            Thread.sleep(5)
        }
        fail("Unexpected view state after simulated requests $calls")
    }

    @Test fun offlineDiaryPreviewDoesNotReplaceDraftOrSupplyWriteRevision() {
        val diary = Diary(app,api)
        fun editor() = host.descendants.filterIsInstance<EditText>().first()
        diary.show(host,today)
        waitFor { has("已与电脑同步") }
        editor().append("，手机补记")
        failure = "连接失败"
        diary.show(host,today)
        waitFor { has("联网后请重新读取") }
        assertTrue(has("同步日记 · 本机副本"))
        assertTrue(has("当天摘要"))
        assertEquals("同步原文，手机补记",editor().text.toString())
        click("保存到同步日记")
        assertTrue(has("请先读取最新日记"))
        failure = null
        click("重新读取并核对")
        waitFor { has("已恢复草稿") }
        assertFalse(has("同步日记 · 本机副本"))
        assertEquals("同步原文，手机补记",editor().text.toString())
        assertFalse(calls.any { it.startsWith("write:") })
    }

    @Test fun revalidatedDiaryAddsTimestampExactlyOnce() {
        val diary = Diary(app,api)
        diary.show(host,today)
        waitFor { has("已与电脑同步") }
        val now = System.currentTimeMillis()
        diary.show(host,today,now)
        waitFor { has("草稿已保存在手机") }
        assertEquals("同步原文\n${clock(now)}  ",host.descendants.filterIsInstance<EditText>().first().text.toString())
        assertEquals(2,calls.count { it == "journal/$today" })
    }

    @Test fun permissionLossHidesCachedDiaryAndSummaryUntilAuthorizedAgain() {
        val diary = Diary(app,api)
        diary.show(host,today)
        waitFor { has("已与电脑同步") }
        failure = MobileApi.ACCESS_DENIED
        diary.show(host,today)
        waitFor { has(MobileApi.ACCESS_DENIED) }
        assertFalse(has("同步原文") || has("当天摘要") || has("同步日记 · 本机副本"))
        failure = "连接失败"
        click("重新读取并核对")
        waitFor { has("连接失败") }
        assertFalse(has("同步原文") || has("当天摘要"))
    }

    @Test fun confirmedManualSaveIsAvailableOfflineWithoutASecondDownload() {
        val diary = Diary(app,api)
        diary.show(host,today)
        waitFor { has("已与电脑同步") }
        host.descendants.filterIsInstance<EditText>().first().append("，刚刚更新")
        click("保存到同步日记")
        waitFor { has("已与电脑同步") && calls.count { it.startsWith("write:") } == 1 }
        failure = "连接失败"
        diary.show(host,today)
        waitFor { has("联网后请重新读取") }
        assertTrue(has("同步原文，刚刚更新"))
        assertTrue(host.descendants.filterIsInstance<EditText>().first().text.isEmpty())
    }

    @Test fun failedManualRefreshKeepsRouteAndCachedWeekRemainsAvailable() {
        lateinit var page: RoutePage
        page = RoutePage(app,api) { page.loadHistory(it) }
        try {
            page.build(host)
            page.update(List(7) { RouteDay(today.minusDays(it.toLong()),emptyList(),0.0,0,null,null) },true)
            waitFor { has("图书馆") }
            click("七天叠加")
            waitFor { host.descendants.any { it is WeekMap } }
            failure = "连接失败"
            click("刷新")
            waitFor { has("未能更新") }
            assertTrue(has("图书馆"))
            assertEquals(2,calls.count { it == "history/$today" })
            click("热力图")
            waitFor { host.descendants.any { it.contentDescription == "七天停留热力图" } }
            assertEquals(1,host.descendants.count { it is WeekMap })
            assertEquals(1,calls.count { it == "history/$today?days=7" })
            failure = MobileApi.ACCESS_DENIED
            click("刷新")
            waitFor { has(MobileApi.ACCESS_DENIED) }
            assertFalse(has("图书馆"))
            assertFalse(host.descendants.any { it is WeekMap })
        } finally {
            page.destroy()
        }
    }
}
