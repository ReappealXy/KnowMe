package com.rexy.knowme.collector

import android.app.AppOpsManager
import android.os.Process
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageTimeline.Span
import com.rexy.knowme.data.QueueDb
import java.time.LocalDate
import java.time.ZoneId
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
@Config(sdk = [35])
class UsageIntegrationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val queue get() = QueueDb.get(app)
    private val now get() = System.currentTimeMillis()
    private val cursor = "android_usage_cursor_v2_ms"
    private val wx = UsageSupplement.WECHAT

    @Before fun start() {
        shadowOf(app.getSystemService(AppOpsManager::class.java)!!).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,Process.myUid(),app.packageName,AppOpsManager.MODE_ALLOWED)
        val ms = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).plusHours(12).toInstant().toEpochMilli()
        android.os.SystemClock.setCurrentTimeMillis(ms)
    }

    @After fun close() { queue.close() }

    @Test fun existingQueueAndRouteSurviveUpgrade() {
        val n=now
        queue.enqueueEvent("location.fix",n,JSONObject().put("lat",31.0).put("lon",121.0).put("coord_sys","gcj02"))
        queue.enqueueEventsWithCursor(emptyList(),emptyList(),cursor,n-12_000)
        val batch=queue.claimOrGetNextBatch()!!
        val db=queue.writableDatabase
        db.execSQL("DROP TABLE usage_windows")
        db.version=2
        queue.close()
        assertEquals(3,queue.readableDatabase.version)
        assertEquals(n-12_000,queue.getCursor(cursor))
        assertEquals(batch,queue.claimOrGetNextBatch())
        assertEquals(1,queue.getRouteDays().first().pointCount)
        assertTrue(queue.usageWindows(0,n).isEmpty())
    }

    @Test fun localAndSealedBatchMatchAndReplayOnce() {
        val n=now
        val rows=listOf(Span(wx,n-16_000,n-10_000),Span(UsageSupplement.DOUYIN,n-9000,n-3000))
        queue.saveWindows(rows+rows)
        val c = UsageEventsTracker.todayComparison(app)
        assertEquals(12000L,c.supplementMs)
        assertEquals(12000L,c.knowMe!!.totalMs)
        assertEquals(c.knowMe,UsageEventsTracker.todayUsage(app))
        assertEquals(2,UsageEventsTracker.collectIncremental(app))
        val batch = queue.claimOrGetNextBatch()!!
        val events = JSONObject(batch.requestBodyJson).getJSONArray("events")
        assertEquals(2,events.length())
        rows.forEachIndexed { i,s ->
            val e=events.getJSONObject(i)
            assertEquals("phone.usage",e.getString("kind"))
            assertEquals(s.eventId(),e.getString("event_id"))
            assertEquals(s.pkg,e.getJSONObject("payload").getString("package"))
            assertEquals(s.end,e.getJSONObject("payload").getLong("end_ms"))
        }
        assertEquals(0,UsageEventsTracker.collectIncremental(app))
        assertEquals(batch,queue.claimOrGetNextBatch())
        queue.confirmBatchDelivered(batch.batchId)
        assertNull(queue.claimOrGetNextBatch())
        assertEquals(12000L,UsageEventsTracker.todayComparison(app).supplementMs)
    }

    @Test fun revokedPermissionAndPauseDoNotUpload() {
        val n=now
        queue.saveWindows(listOf(Span(wx,n-10000,n-4000)))
        Prefs.setPausedUntilMs(app,n+500_000)
        assertEquals(0,UsageEventsTracker.collectIncremental(app))
        assertEquals(0L,queue.getCursor(cursor))
        Prefs.setPausedUntilMs(app,0L)
        shadowOf(app.getSystemService(AppOpsManager::class.java)!!).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,Process.myUid(),app.packageName,AppOpsManager.MODE_IGNORED)
        assertNull(UsageEventsTracker.todayComparison(app).knowMe)
        assertEquals(0,UsageEventsTracker.collectIncremental(app))
        assertNull(queue.claimOrGetNextBatch())
    }

    @Test fun retainedWindowsNeverReplaceQueueHistory() {
        val n=now
        queue.saveWindows(listOf(Span(wx,n-20000,n-12000),Span(wx,n-9000,n-3000)))
        assertEquals(2,UsageEventsTracker.collectIncremental(app))
        queue.pruneWindows(n-12000)
        assertEquals(1,queue.usageWindows(n-20000,n).size)
        assertEquals(2,queue.getQueueStats().first)
    }
}
