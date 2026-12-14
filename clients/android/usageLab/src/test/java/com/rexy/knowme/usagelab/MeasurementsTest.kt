package com.rexy.knowme.usagelab

import com.rexy.knowme.shared.XiaomiPage

import com.rexy.knowme.shared.XiaomiPage.Label
import com.rexy.knowme.shared.Today
import org.junit.Assert.*
import org.junit.Test

class MeasurementsTest {
    private val page = listOf(
        Label("屏幕使用时长统计",199,274,386),
        Label("今日屏幕使用时长",543,601,193),
        Label("1小时57分钟",657,757,87),
        Label("较昨日减少2小时7分钟",763,822,87),
        Label("今日应用使用情况",1769,1840,87),
        Label("微信",1954,2012,261), Label("35分钟",1958,2008,1012),
        Label("抖音",2178,2236,261), Label("34分钟",2182,2232,1012),
        Label("15分钟",2406,2456,1012)
    )

    @Test fun readsTodayByPositionNotViewOrder() {
        assertEquals(Today(117,35,34),XiaomiPage.parse(page.reversed()))
    }

    @Test fun hiddenRowsAreUnknown() {
        assertEquals(Today(117,null,null),XiaomiPage.parse(page.take(5)))
        assertEquals(Today(117,null,34),XiaomiPage.parse(page.filterNot { it.text=="35分钟" }))
    }

    @Test fun rejectsYesterdayAndCollapsedPage() {
        assertNull(XiaomiPage.parse(page.filterNot { it.text==XiaomiPage.TITLE }))
        assertNull(XiaomiPage.parse(page.filterNot { it.text==XiaomiPage.RANKING }))
        assertNull(XiaomiPage.parse(page.filterNot { it.text=="1小时57分钟" }))
    }

    @Test fun onlyAcceptPlausibleDurations() {
        assertEquals(125,XiaomiPage.minutes("2 小时 5 分"))
        assertEquals(60,XiaomiPage.minutes("1小时"))
        assertEquals(0,XiaomiPage.minutes("0分钟"))
        assertEquals(1440,XiaomiPage.minutes("24小时"))
        listOf("","分","25小时","24小时1分钟","2小时72分","较昨日减少2小时","2:04","-5分钟","1450分钟")
            .forEach { assertNull(it, XiaomiPage.minutes(it)) }
    }

    @Test fun neverAttachAnAmbiguousOrImpossibleValue() {
        assertNull(XiaomiPage.parse(page+Label("22分钟",1958,2008,906))!!.wechatMin)
        assertNull(XiaomiPage.parse(page.map { if (it.text=="35分钟") it.copy(text="3小时") else it })!!.wechatMin)
    }

    @Test fun repeatedEventsAndChangingAppsDoNotDoubleCount() {
        val t = Trial(100)
        t.change(Trial.WECHAT, 200)
        t.change(Trial.WECHAT, 900)
        t.change(Trial.DOUYIN, 1_200)
        t.change("launcher", 3_200)
        t.change(Trial.WECHAT, 5_500)
        t.change(null, 6_000)
        assertEquals(Reading(1_500,2_000,3),t.finish(9_000))
    }

    @Test fun leavingAgainDiscardsStaleEventsButAllowsNewVisits() {
        val t = Trial(0)
        t.labVisibility(true,0)
        t.change(Trial.WECHAT,100)
        t.labVisibility(false,200)
        t.change(Trial.DOUYIN,300)
        t.labVisibility(true,1300)
        t.change(Trial.DOUYIN,1500)
        t.labVisibility(false,8000)
        t.change(Trial.DOUYIN,7999)
        t.change(Trial.WECHAT,8100)
        assertEquals(Reading(2000,1000,2),t.finish(10100))
    }

    @Test fun staleEventsCannotReviveAnOldApp() {
        val t = Trial(1_000)
        t.change(Trial.DOUYIN,999)
        t.change(Trial.WECHAT,2_000)
        t.change(Trial.DOUYIN,1_999)
        assertEquals(Reading(2_000,0,1),t.finish(4_000))
    }

    @Test fun rearDisplayAndUnfocusedOverlayCannotEndForegroundVisit() {
        val t = Trial(0)
        t.change(Trial.WECHAT, 100, window = 42, focused = 42)
        t.change("overlay", 2100, window = 80, focused = 42)
        t.change(Trial.DOUYIN, 3100, window = 33, focused = 33, display = 1)
        t.change("home", 9100, window = 99, focused = 99)
        assertEquals(Reading(9000,0,1),t.finish(12000))
    }

    @Test fun clampsToTheSessionAndNeverCountsAfterStop() {
        val t = Trial(50)
        t.change(Trial.WECHAT,50)
        t.change(Trial.DOUYIN,t.deadline)
        assertEquals(Reading(300_000,0,1),t.finish(900_000))
        assertEquals(Reading(300_000,0,1),t.finish(990_000))
    }

    @Test fun noTargetMeansNoEvidence() {
        val t = Trial(0)
        t.change("other", 5)
        assertEquals(Reading(0,0,0), t.finish(2_000))
    }

    @Test fun distinguishesMissingDataFromZero() {
        assertEquals("未读到",duration(-1))
        assertEquals("0 分钟",duration(0))
        assertEquals("1 小时 57 分钟",duration(117))
        assertEquals("不足 1 秒",stopwatch(900))
        assertEquals("1 分 2 秒",stopwatch(62_200))
    }
}
