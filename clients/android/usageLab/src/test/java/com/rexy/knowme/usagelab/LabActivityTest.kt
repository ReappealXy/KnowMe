package com.rexy.knowme.usagelab

import android.app.AlertDialog
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp-mdpi")
class LabActivityTest {
    private val prefs get() = RuntimeEnvironment.getApplication()
        .getSharedPreferences(STORE, Context.MODE_PRIVATE)

    @Before fun cleanLab() { prefs.edit().clear().commit() }

    private fun texts(): List<TextView> {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val found = mutableListOf<TextView>()
        fun walk(v: View) {
            if (v is TextView) found.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(activity.window.decorView)
        return found
    }

    @Test fun firstLaunchHasNoFabricatedResultsAndRequiresConsent() {
        val views = texts()
        assertTrue(views.any { it.text == "等待读取" })
        val button = views.first { it.text == "读取小米今日统计" }
        button.performClick()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.all.isEmpty())
        assertNull(UsageLabService.connected)
    }

    @Test fun neverCallsOldResultTodayOrAddsTrialToTotal() {
        prefs.edit().putLong("readAt",1L).putInt("total",117).putInt("wechat",35)
            .putLong("trialAt",System.currentTimeMillis()).putInt("switches",1)
            .putLong("wechatMs",54_000L).putLong("douyinMs",0L).commit()
        val lines = texts().map { it.text.toString() }
        assertTrue(lines.any { it.startsWith("小米统计") && !it.contains("今天") })
        assertTrue(lines.containsAll(listOf("1 小时 57 分钟", "35 分钟", "未读到", "54 秒")))
    }

    @Test fun clearingCanBeCancelledThenConfirmed() {
        prefs.edit().putLong("readAt",System.currentTimeMillis()).putInt("total",0).commit()
        val button = texts().first { it.text=="清除本机结果" }
        button.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.contains("readAt"))
        button.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun interruptedSessionIsNeverResumedOnLaunch() {
        prefs.edit().putString(PENDING,"read").commit()
        assertTrue(texts().any { it.text.contains("上次测试未完成") })
        assertNull(UsageLabService.connected)
    }
}
