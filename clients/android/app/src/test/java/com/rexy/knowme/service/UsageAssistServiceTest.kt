package com.rexy.knowme.service

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.collector.UsageSupplement
import com.rexy.knowme.collector.WindowHistory
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.shared.Today
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageAssistServiceTest {
    private lateinit var service: UsageAssistService
    private val looper get() = shadowOf(Looper.getMainLooper())

    private fun access(mode: Int) {
        shadowOf(service.getSystemService(AppOpsManager::class.java)!!).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,Process.myUid(),service.packageName,mode)
    }

    @Before fun connect() {
        service = Robolectric.buildService(UsageAssistService::class.java).create().get()
        // The Android binder normally opens the connection after the user opts in.
        UsageAssistService::class.java.getDeclaredMethod("onServiceConnected").apply {
            isAccessible = true
            invoke(service)
        }
        UsageAssistService.dashboard(service,true)
        UsageAssistService.dashboard(service,false)
        access(AppOpsManager.MODE_ALLOWED)
    }

    @After fun disconnect() {
        service.onDestroy()
        UsageAssistService.dashboard(service,false)
        QueueDb.get(service).close()
    }

    private fun report(pkg: String = UsageSupplement.WECHAT,
                       type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
        service.onAccessibilityEvent(AccessibilityEvent(type).apply {
            packageName = pkg
            eventTime = SystemClock.uptimeMillis()
        })
    }

    @Test fun timingRequiresUsagePermissionAndActiveTracking() {
        access(AppOpsManager.MODE_IGNORED)
        report()
        assertFalse(WindowHistory.active())
        access(AppOpsManager.MODE_ALLOWED)
        report()
        assertTrue(WindowHistory.active())
        access(AppOpsManager.MODE_IGNORED)
        report()
        assertFalse(WindowHistory.active())
        access(AppOpsManager.MODE_ALLOWED)
        Prefs.setPausedUntilMs(service,System.currentTimeMillis()+60_000)
        report()
        assertFalse(WindowHistory.active())
        Prefs.setPausedUntilMs(service,0)
        report()
        assertTrue(WindowHistory.active())
        Prefs.setTrackingEnabled(service,false)
        report()
        assertFalse(WindowHistory.active())
    }

    @Test fun dashboardClosesVisitAndIgnoresLateEvents() {
        report(UsageSupplement.REAR)
        report("other.app")
        report(UsageSupplement.DOUYIN,AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertFalse(WindowHistory.active())
        report(UsageSupplement.DOUYIN)
        assertTrue(WindowHistory.active())
        assertFalse(service.reading)
        UsageAssistService.dashboard(service,true)
        report(UsageSupplement.DOUYIN)
        assertFalse(WindowHistory.active())
    }

    @Test fun screenOffAndUnbindStopBothModes() {
        report()
        service.startRead()
        assertTrue(service.reading)
        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        looper.idle()
        assertFalse(WindowHistory.active())
        assertFalse(service.reading)
        service.startRead()
        service.onUnbind(Intent())
        assertNull(UsageAssistService.connected)
        assertFalse(service.reading)
        report()
        assertFalse(WindowHistory.active())
    }

    @Test fun manualReadingExpiresWithoutChangingStatsOrEnqueuingTotals() {
        val prefs = service.getSharedPreferences("knowme_xiaomi_today",Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        prefs.edit().putString("date",LocalDate.now().toString()).putLong("readAt",now)
            .putInt("total",95).putInt("wechat",31).apply()
        service.startRead()
        looper.idleFor(26,TimeUnit.SECONDS)
        assertFalse(service.reading)
        assertEquals(now to Today(95,31,null),UsageAssistService.snapshot(service))
        assertEquals(0L,UsageEventsTracker.todayComparison(service).knowMe!!.totalMs)
        assertEquals(0,UsageEventsTracker.collectIncremental(service))
        assertNull(QueueDb.get(service).claimOrGetNextBatch())
        prefs.edit().putString("date",LocalDate.now().minusDays(1).toString()).apply()
        assertNull(UsageAssistService.snapshot(service))
    }
}
