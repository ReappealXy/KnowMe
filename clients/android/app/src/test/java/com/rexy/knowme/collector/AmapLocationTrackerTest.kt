package com.rexy.knowme.collector

import android.app.Notification
import android.os.Looper
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.QueueDb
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.TimeUnit

// Exercise the tracker and SQLite queue without starting the real network/GPS client.
@Implements(AMapLocationClient::class, isInAndroidSdk = false, callThroughByDefault = false)
class TestLocationClient {
    companion object {
        val options = mutableListOf<AMapLocationClientOption>()
        var running = false
        var stops = 0
    }

    @Implementation fun setLocationOption(option: AMapLocationClientOption) { options.add(option) }
    @Implementation fun startLocation() { running = true }
    @Implementation fun stopLocation() { running = false; stops++ }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TestLocationClient::class], instrumentedPackages = ["com.amap.api.location"])
class AmapLocationTrackerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val db get() = QueueDb.get(app)
    private val base = System.currentTimeMillis() - 3_600_000L
    private lateinit var tracker: AmapLocationTracker

    @Before fun setup() {
        TestLocationClient.options.clear()
        TestLocationClient.running = false
        TestLocationClient.stops = 0
        tracker = AmapLocationTracker(app) {}
    }

    @After fun close() {
        tracker.stop()
        db.close()
    }

    private fun fix(offset: Long, speed: Float = 0f, lat: Double = 31.0) =
        AMapLocation("gps").apply {
            time = base + offset
            latitude = lat
            longitude = 121.0
            accuracy = 6f
            this.speed = speed
            locationType = 1
        }

    private fun events(kind: String): List<JSONObject> =
        db.readableDatabase.rawQuery("SELECT payload FROM events_queue WHERE kind=? ORDER BY seq", arrayOf(kind))
            .use { rows -> buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) } }

    @Test fun identicalCoordinatesRemainInUploadBatchPastFiveMinutesAndHeartbeat() {
        Prefs.recordFixSummary(app, base-1000L, "旧定位", "stationary_sleep")
        tracker.start(1,Notification())
        assertEquals("moving",Prefs.getMotionMode(app))
        repeat(4) { tracker.onLocationChanged(fix(it * 20_000L)) }
        repeat(62) { tracker.onLocationChanged(fix(60_000L + (it+1) * 29_950L)) }
        shadowOf(Looper.getMainLooper()).idleFor(30,TimeUnit.MINUTES)
        assertTrue(TestLocationClient.running)
        assertEquals(0,TestLocationClient.stops)
        assertEquals(listOf(20_000L,30_000L),TestLocationClient.options.map { it.interval })
        assertTrue(TestLocationClient.options.all {
            it.locationMode == AMapLocationClientOption.AMapLocationMode.Hight_Accuracy &&
                !it.isOnceLocation && !it.isLocationCacheEnable
        })
        assertEquals("idle_precise",Prefs.getMotionMode(app))
        assertEquals("idle_precise",events("collector.status").single().getString("state"))
        val batch = JSONObject(db.claimOrGetNextBatch()!!.requestBodyJson).getJSONArray("events")
        assertEquals(66,(0 until batch.length()).count { batch.getJSONObject(it).getString("kind") == "location.fix" })
    }

    @Test fun speedAndDisplacementChangeIntervalsWithoutStoppingLocation() {
        tracker.start(1,Notification())
        repeat(4) { tracker.onLocationChanged(fix(it * 20_000L)) }
        tracker.onLocationChanged(fix(90_000L, lat=31.001))
        tracker.onLocationChanged(fix(110_000L, 10f))
        tracker.onLocationChanged(fix(130_000L, 10f))
        tracker.onLocationChanged(fix(138_000L, 1.2f))
        assertEquals(listOf(20_000L,30_000L,20_000L,8_000L,20_000L), TestLocationClient.options.map { it.interval })
        assertEquals(0,TestLocationClient.stops)
        assertEquals(8,events("location.fix").size)
    }

    @Test fun repeatsOldFallbackAndCoarseCellFixesDoNotFillGaps() {
        tracker.start(1,Notification())
        tracker.onLocationChanged(fix(30_000))
        tracker.onLocationChanged(fix(30_000))
        tracker.onLocationChanged(fix(20_000))
        tracker.onLocationChanged(fix(40_000).apply { isFixLastLocation = true })
        tracker.onLocationChanged(fix(50_000).apply { locationType = 6; accuracy = 180f })
        tracker.onLocationChanged(fix(60_000,lat=Double.NaN))
        tracker.onLocationChanged(fix(70_000).apply { errorCode = 4 })
        tracker.onLocationChanged(fix(80_000))
        assertEquals(2,events("location.fix").size)
        assertEquals(base+80_000,Prefs.getLastFixMs(app))
    }

    @Test fun manualPauseAndStopRejectLateCallbacksAndResumeRestartsOnce() {
        tracker.start(1,Notification())
        tracker.onLocationChanged(fix(0))
        Prefs.setPausedUntilMs(app,System.currentTimeMillis()+30*60_000L)
        tracker.refreshPauseState()
        tracker.refreshPauseState()
        tracker.onLocationChanged(fix(30_000))
        assertFalse(TestLocationClient.running)
        assertEquals(1,TestLocationClient.stops)
        assertEquals(1,events("location.fix").size)
        Prefs.setPausedUntilMs(app,0L)
        tracker.refreshPauseState()
        tracker.onLocationChanged(fix(60_000))
        assertTrue(TestLocationClient.running)
        tracker.stop()
        tracker.refreshPauseState()
        tracker.onLocationChanged(fix(90_000))
        assertFalse(TestLocationClient.running)
        assertEquals(2,events("location.fix").size)
    }
}
