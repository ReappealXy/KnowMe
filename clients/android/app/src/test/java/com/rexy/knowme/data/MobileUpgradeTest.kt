package com.rexy.knowme.data

import android.content.Context
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Start with the persisted preferences of an older APK. No network calls or UI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class MobileUpgradeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val old = context.getSharedPreferences("knowme_prefs", Context.MODE_PRIVATE)
    private val grants = context.getSharedPreferences("mobile_access", Context.MODE_PRIVATE)
    private val server = "https://upload.invalid:8443"
    private val upload = "example-phone-" + "a".repeat(43)
    private val route = "km_route_" + "b".repeat(43)
    private val health = "km_health_" + "c".repeat(43)
    private val life = "km_life_" + "d".repeat(43)
    private val journal = "journal/2026-01-15"
    private val note = JSONObject().put("handwritten", "测试").put("expected_revision", "missing")

    private data class Call(
        val origin: String, val key: String, val path: String,
        val body: String? = null, val delete: Boolean = false
    )

    private val calls = CopyOnWriteArrayList<Call>()
    private val clients = mutableListOf<MobileApi>()

    private fun client() = MobileApi(context) { origin, key, path, body, delete ->
        calls.add(Call(origin, key, path, body?.toString(), delete))
        JSONObject().put("ok", true).put("sync", JSONObject()) to null
    }.also { clients.add(it) }

    @After fun cleanUp() {
        clients.forEach { it.close() }
        old.edit().clear().commit()
        grants.edit().clear().commit()
    }

    private fun saveUpload(url: String = server, key: String = upload) {
        old.edit().putString("server_url", url).putString("write_token", key).apply()
    }

    private fun request(allowed: Boolean = true, send: ((JSONObject?, String?) -> Unit) -> Unit) {
        var finished = false
        send { data, error ->
            if (allowed) {
                assertNull(error)
                assertTrue(data?.optBoolean("ok") == true)
            } else {
                assertNull(data)
                assertFalse(error.isNullOrBlank())
            }
            finished = true
        }
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (finished) return
            Thread.sleep(5)
        }
        fail("Mobile API callback timed out")
    }

    @Test fun upgradeFrom151NeedsOnlySavedUploadPreferences() {
        saveUpload("$server/")
        assertEquals(setOf("server_url", "write_token"), old.all.keys)
        val api = client()
        assertTrue(api.configured)
        assertTrue(api.life)
        assertEquals(server, api.origin)
        assertTrue(api.status().first?.optBoolean("ok") == true)
        val reads = listOf("health/status", "health/dates", "health/2026-01-15",
            "health/trends/2026-01-15?days=7", "dates", "day/2026-01-15",
            "trends/2026-01-15?days=30", "history/2026-01-15?days=7", journal, "places")
        reads.forEach { path -> request { api.get(path, it) } }
        request { api.post(journal, note, it) }
        val place = JSONObject().put("label", "图书馆")
        request { api.post("places", place, it) }
        request { api.removePlace(7, it) }
        assertEquals((listOf("status") + reads).map { Call(server, upload, it) } + listOf(
            Call(server, upload, journal, note.toString()),
            Call(server, upload, "places", place.toString()),
            Call(server, upload, "places/7", delete = true)
        ), calls)
        assertFalse(grants.all.containsValue(upload))
        assertEquals(upload, old.getString("write_token", null))
    }

    @Test fun oldSevenDayMapCannotRedirectUploadsOrSupplyLifeAccess() {
        old.edit().putString("route_url", "https://map.invalid").putString("route_token", route).apply()
        assertFalse(client().configured)
        saveUpload()
        val api = client()
        assertTrue(api.life)
        api.status()
        request { api.get("day/2026-01-15", it) }
        assertEquals(listOf(Call(server, upload, "status"), Call(server, upload, "day/2026-01-15")), calls)
        assertEquals(route, old.getString("route_token", null))
        assertFalse(grants.all.containsValue(upload))
    }

    @Test fun dedicatedGrantsAndInvalidHeaderValuesAreNeverUploaderCredentials() {
        old.edit().putString("write_token", upload).apply()
        assertFalse(client().configured)
        for (key in listOf(
            "", route, health, life, "km_route_short", "km_health_short", "km_life_short",
            "bad token", "bad\r\nheader", "a\tb", "不合法"
        )) {
            saveUpload(key = key)
            val api = client()
            assertFalse(api.configured)
            assertFalse(api.life)
            assertNull(api.status().first)
        }
        for (url in listOf("http://upload.invalid", "$server/path", "$server?key=unused")) {
            saveUpload(url)
            val api = client()
            assertFalse(api.configured)
            assertNull(api.status().first)
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun savedHealthGrantStaysOnItsOwnOriginAndCannotReadOrWriteLifeData() {
        val original = "https://health.invalid"
        grants.edit().putString("origin", original).putString("access", health).apply()
        old.edit().putString("server_url", server).apply()
        val api = client()
        assertTrue(api.configured)
        assertFalse(api.life)
        assertEquals(original, api.origin)
        api.status()
        request { api.get("health/dates", it) }
        request(false) { api.get(journal, it) }
        request(false) { api.post(journal, note, it) }
        request(false) { api.removePlace(7, it) }
        assertEquals(listOf(Call(original, health, "health/status"), Call(original, health, "health/dates")), calls)
    }

    @Test fun savedLifeGrantStaysOnItsOwnOriginAfterUploadServerChanges() {
        val original = "https://records.invalid"
        grants.edit().putString("origin", original).putString("access", life).apply()
        old.edit().putString("server_url", server).apply()
        val api = client()
        assertTrue(api.life)
        assertEquals(original, api.origin)
        api.status()
        request { api.post(journal, note, it) }
        assertEquals(listOf(Call(original, life, "status"), Call(original, life, journal, note.toString())), calls)
    }

    @Test fun explicitGrantsTakePrecedenceEvenWithAValidPhoneUploadToken() {
        saveUpload()
        val original = "https://explicit.invalid"
        for (key in listOf(health, life)) {
            grants.edit().putString("origin", original).putString("access", key).apply()
            val api = client()
            assertEquals(original, api.origin)
            assertEquals(key == life, api.life)
            api.status()
            request(allowed = key == life) { api.get(journal, it) }
            assertEquals(upload, old.getString("write_token", null))
            assertEquals(key, grants.getString("access", null))
        }
        assertEquals(listOf(
            Call(original, health, "health/status"),
            Call(original, life, "status"),
            Call(original, life, journal)
        ), calls)
    }
}
