package com.rexy.knowme.collector

import android.app.AppOpsManager
import android.os.Process
import com.rexy.knowme.data.QueueDb
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageEventsTrackerTest {
    @After fun closeDatabase() {
        QueueDb.get(RuntimeEnvironment.getApplication()).close()
    }

    @Test fun emptyEventQueryMeansZeroOnlyWithUsagePermission() {
        val context = RuntimeEnvironment.getApplication()
        val ops = shadowOf(requireNotNull(context.getSystemService(AppOpsManager::class.java)))
        fun permission(mode: Int) {
            ops.setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName, mode)
        }

        permission(AppOpsManager.MODE_ALLOWED)
        val comparison = UsageEventsTracker.todayComparison(context)
        assertEquals(UsageEventsTracker.TodayUsage(0L, emptyList(), List(24) { 0L }), comparison.knowMe)
        assertEquals(UsageEventsTracker.todayUsage(context), comparison.knowMe)
        assertNull(comparison.systemApps)
        assertNull(comparison.unlockedMs)

        permission(AppOpsManager.MODE_IGNORED)
        assertNull(UsageEventsTracker.todayComparison(context).knowMe)
    }
}
