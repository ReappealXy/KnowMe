package com.rexy.knowme.data

import android.os.Looper
import com.rexy.knowme.Prefs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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
class MobileLocalFirstTest {
    private val app = RuntimeEnvironment.getApplication()
    private val base = "https://localfirst.invalid"
    private val path = "health/2026-01-15"
    private val tag = "W/\"" + "a".repeat(64) + "\""
    private val clients = mutableListOf<MobileApi>()
    private val clock = AtomicLong(1_700_000_000_000L)
    private val calls = CopyOnWriteArrayList<String?>()
    private val emptyGate = CountDownLatch(0)
    @Volatile private var gate = emptyGate
    @Volatile private var answer = data(100)

    private fun data(steps: Int) = MobileApi.Wire(JSONObject().put("steps",steps),etag=tag)
    private fun client() = MobileApi(app, conditional = { _,_,_,etag ->
        calls.add(etag)
        check(gate.await(5,TimeUnit.SECONDS))
        answer
    }, now=clock::get).also { clients.add(it) }

    @Before fun initialize() {
        MobileCache(app).clear()
        assertTrue(Prefs.saveConnection(app,base,"example-phone-code"))
    }

    @After fun clean() {
        gate.countDown()
        clients.forEach { it.close() }
    }

    private fun until(done: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(5)
        }
        fail("Timed out waiting for cache callback")
    }

    @Test fun persistentCopyAppearsBeforeANetworkFailureAndFreshCopySkipsNetwork() {
        val first = client()
        val result = mutableListOf<MobileApi.Read>()
        first.observe(path) { result.add(it) }
        until { result.size == 1 }
        assertEquals(100,result.single().data!!.getInt("steps"))
        assertFalse(result.single().cached)
        first.close()

        val next = client()
        result.clear()
        next.observe(path) { result.add(it) }
        until { result.size == 1 }
        assertTrue(result.single().cached)
        assertFalse(result.single().refreshing)
        assertEquals(1,calls.size)

        clock.addAndGet(31 * 60_000L)
        gate = CountDownLatch(1)
        answer = MobileApi.Wire(error="模拟断网")
        result.clear()
        next.observe(path) { result.add(it) }
        until { result.size == 1 && calls.size == 2 }
        assertTrue(result.single().refreshing)
        assertEquals(100,result.single().data!!.getInt("steps"))
        gate.countDown()
        until { result.size == 2 }
        assertSame(result[0].data,result[1].data)
        assertTrue(result[1].cached)
        assertEquals("模拟断网",result[1].error)
    }

    @Test fun simultaneousViewsShareConditionalCheckAndUpdateOnlyForChangedContent() {
        val api = client()
        val observations = mutableListOf<MobileApi.Read>()
        api.observe(path) { observations.add(it) }
        until { observations.size == 1 }
        val checked = observations.single().checkedMs
        clock.addAndGet(31 * 60_000L)
        answer = MobileApi.Wire(unchanged=true)
        gate = CountDownLatch(1)
        val left = mutableListOf<MobileApi.Read>()
        val right = mutableListOf<MobileApi.Read>()
        api.observe(path) { left.add(it) }
        api.observe(path) { right.add(it) }
        until { left.size == 1 && right.size == 1 && calls.size == 2 }
        assertEquals(tag,calls.last())
        gate.countDown()
        until { left.size == 2 && right.size == 2 }
        assertSame(left[0].data,left[1].data)
        assertSame(left[1].data,right[1].data)
        assertTrue(left[1].checkedMs > checked)
        assertFalse(left[1].cached)
        assertEquals(2,calls.size)

        val updated = mutableListOf<MobileApi.Read>()
        answer = data(150)
        api.observe(path,force=true) { updated.add(it) }
        until { updated.size == 2 }
        assertEquals(100,updated[0].data!!.getInt("steps"))
        assertEquals(150,updated[1].data!!.getInt("steps"))
    }

    @Test fun rejectionClearsTheOldCopyAndChangingTheCredentialCannotRevealIt() {
        val api = client()
        val readings = mutableListOf<MobileApi.Read>()
        api.observe(path) { readings.add(it) }
        until { readings.size == 1 }
        answer = MobileApi.Wire(error=MobileApi.ACCESS_DENIED,denied=true)
        readings.clear()
        api.observe(path,force=true) { readings.add(it) }
        until { readings.size == 2 }
        assertNull(readings.last().data)
        assertTrue(readings.last().denied)

        readings.clear()
        answer = data(200)
        api.observe(path) { readings.add(it) }
        until { readings.size == 1 }
        assertEquals(200,readings.single().data!!.getInt("steps"))
        assertFalse(readings.single().cached)

        readings.clear()
        assertTrue(Prefs.saveConnection(app,base,"different-phone-code"))
        api.connectionChanged()
        answer = MobileApi.Wire(error="模拟断网")
        api.observe(path) { readings.add(it) }
        until { readings.size == 1 }
        assertNull(readings.single().data)
        assertNull(calls.last())
    }

    @Test fun clearPreventsAnAlreadyRunningRefreshFromRestoringTheDownloadedCopy() {
        val api = client()
        val initial = mutableListOf<MobileApi.Read>()
        api.observe(path) { initial.add(it) }
        until { initial.size == 1 }
        gate = CountDownLatch(1)
        val stale = mutableListOf<MobileApi.Read>()
        api.observe(path,force=true) { stale.add(it) }
        until { calls.size == 2 && stale.size == 1 }
        var cleared = false
        api.clearOffline { cleared = it }
        until { cleared }
        gate.countDown()

        val latest = mutableListOf<MobileApi.Read>()
        answer = MobileApi.Wire(error="模拟断网")
        api.observe(path) { latest.add(it) }
        until { latest.size == 1 }
        assertNull(latest.single().data)
        assertNull(calls.last())
        assertEquals(1,stale.size)
    }

    @Test fun disablingLocalRouteRetentionClearsOnlyLocationSnapshots() {
        val api = client()
        val route = "history/2026-01-15"
        Prefs.mirrorRouteRetention(app,true)
        val first = mutableListOf<MobileApi.Read>()
        api.observe(path) { first.add(it) }
        api.observe(route) { first.add(it) }
        until { first.size == 2 }
        Prefs.mirrorRouteRetention(app,false)
        api.clearOfflineRoutes()
        answer = MobileApi.Wire(error="模拟断网")
        val location = mutableListOf<MobileApi.Read>()
        val health = mutableListOf<MobileApi.Read>()
        api.observe(route) { location.add(it) }
        api.observe(path) { health.add(it) }
        until { location.size == 1 && health.size == 1 }
        assertNull(location.single().data)
        assertTrue(health.single().cached)
        assertEquals(100,health.single().data?.getInt("steps"))
    }
}
