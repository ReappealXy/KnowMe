package com.rexy.knowme.usagelab

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServiceTest {
    private lateinit var lab: UsageLabService
    private val prefs get() = lab.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    @Before fun connect() {
        lab = Robolectric.buildService(UsageLabService::class.java).create().get()
        prefs.edit().clear().commit()
        // The framework normally binds the service. Robolectric supplies no real binder.
        UsageLabService::class.java.getDeclaredMethod("onServiceConnected").apply {
            isAccessible = true
            invoke(lab)
        }
    }

    @After fun disconnect() { lab.onDestroy() }

    private fun report(pkg: String, type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
        val event = AccessibilityEvent(type)
        event.packageName = pkg
        event.eventTime = SystemClock.uptimeMillis()
        lab.onAccessibilityEvent(event)
    }

    @Test fun offByDefaultAndOnlySavesTotals() {
        report(Trial.WECHAT)
        assertTrue(prefs.all.isEmpty())
        lab.beginTrial()
        assertTrue(lab.timing)
        lab.labVisibility(false)
        report(Trial.DOUYIN)
        shadowOf(Looper.getMainLooper()).idleFor(2,TimeUnit.SECONDS)
        report(Trial.WECHAT, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        shadowOf(Looper.getMainLooper()).idleFor(1,TimeUnit.SECONDS)
        report("other.app")
        lab.finishTrial()
        assertEquals(3_000L,prefs.getLong("douyinMs",-1))
        assertEquals(0L,prefs.getLong("wechatMs",-1))
        assertEquals(1,prefs.getInt("switches",-1))
        assertFalse(prefs.all.toString().contains("other.app"))
    }

    @Test fun screenOffClosesSession() {
        lab.beginTrial()
        lab.labVisibility(false)
        report(Trial.WECHAT)
        shadowOf(Looper.getMainLooper()).idleFor(5,TimeUnit.SECONDS)
        lab.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(lab.timing)
        assertEquals(5_000L,prefs.getLong("wechatMs",-1))
        assertFalse(prefs.contains(PENDING))
    }

    @Test fun realActivityReturnBeatsLateVideoEvents() {
        lab.beginTrial()
        lab.labVisibility(false)
        report(Trial.DOUYIN)
        shadowOf(Looper.getMainLooper()).idleFor(13,TimeUnit.SECONDS)
        lab.labVisibility(true)
        report(Trial.DOUYIN)
        shadowOf(Looper.getMainLooper()).idleFor(70,TimeUnit.SECONDS)
        lab.finishTrial()
        assertEquals(13_000L,prefs.getLong("douyinMs",-1))
        assertEquals(1,prefs.getInt("switches",-1))
    }

    @Test fun unbindDropsInFlightExperiment() {
        lab.beginTrial()
        lab.onUnbind(Intent())
        assertNull(UsageLabService.connected)
        assertFalse(lab.timing)
        assertFalse(prefs.contains(PENDING))
        assertFalse(prefs.contains("trialAt"))
    }

    @Test fun testCannotStartDuringAReadAndCancellationPreservesLastGoodSnapshot() {
        prefs.edit().putInt("total",117).commit()
        lab.beginRead()
        lab.beginTrial()
        assertTrue(lab.reading)
        assertFalse(lab.timing)
        lab.cancel()
        assertEquals(117,prefs.getInt("total",-1))
        assertFalse(lab.reading)
        assertFalse(prefs.contains(PENDING))
    }

    @Test fun autoStopWithoutAWindowEvent() {
        lab.beginTrial()
        shadowOf(Looper.getMainLooper()).idleFor(5,TimeUnit.MINUTES)
        assertFalse(lab.timing)
        assertEquals(0,prefs.getInt("switches",-1))
    }
}
