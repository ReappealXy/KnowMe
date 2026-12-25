package com.rexy.knowme.data

import com.rexy.knowme.Prefs
import java.time.LocalDate
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MobileTrackTest {
    private val date = LocalDate.of(2026,12,13)
    private val origin = "https://test.invalid"
    private val token = "km_route_" + "a".repeat(43)

    @Test fun readUsesOnlyIndependentHeaderWithHttpsAndDate() {
        val request = MobileTrack.newCall("$origin/",token,date).request()
        assertEquals("$origin/api/v1/mobile/track/$date",request.url.toString())
        assertEquals("GET",request.method)
        assertEquals("Bearer $token",request.header("Authorization"))
        assertEquals("no-store",request.header("Cache-Control"))
        for (url in listOf("http://test.invalid","https://u:p@test.invalid","$origin/a","$origin?x=a","$origin#v")) {
            assertNull(MobileTrack.origin(url))
        }
        for (bad in listOf("","synthetic-write",token + "a",token.dropLast(1) + "\n")) {
            assertThrows(IllegalArgumentException::class.java) { MobileTrack.newCall(origin,bad,date) }
        }
    }

    @Test fun changingUploadConfigurationCannotRedirectOrRevokeExistingGrant() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(Prefs.saveConnection(context,origin,"example-write"))
        assertEquals("",Prefs.routeToken(context))
        Prefs.saveRoute(context,origin,token)
        assertTrue(Prefs.saveConnection(context,"$origin/",""))
        assertEquals("example-write",Prefs.getWriteToken(context))
        assertFalse(Prefs.saveConnection(context,"https://other.invalid",""))
        assertFalse(Prefs.saveConnection(context,"https://other.invalid",token))
        assertEquals(origin,Prefs.getServerUrl(context))
        assertTrue(Prefs.saveConnection(context,"https://other.invalid","different-write"))
        assertEquals(token,Prefs.routeToken(context))
        assertEquals(origin,Prefs.routeUrl(context))
        Prefs.forgetRoute(context)
        assertEquals("",Prefs.routeToken(context))
        assertEquals("different-write",Prefs.getWriteToken(context))
    }

    private fun decode(code: Int, body: String): MobileTrack.Result {
        val response = Response.Builder().request(MobileTrack.newCall(origin,token,date).request())
            .protocol(Protocol.HTTP_1_1).code(code).message("sample")
            .body(body.toResponseBody()).build()
        return response.use { MobileTrack.decode(date,it) }
    }

    @Test fun noOnlineDataOrInvalidResponseLeavesLocalPreviewAvailable() {
        assertTrue(decode(401,"").message.contains("授权"))
        assertNull(decode(302,"").day)
        assertNull(decode(200,"<html>error</html>").day)
        assertNull(decode(200,"""{"type":"FeatureCollection","features":[]}""").day)
        assertNull(decode(200,"x".repeat(4*1024*1024+1)).day)
    }

    @Test fun twoMatchedSegmentsReplaceTheSingleLocalDot() {
        fun segment(size:Int, start:Int) = """
          {"type":"Feature","geometry":{"type":"LineString","coordinates":[
              ${(1..size).joinToString(",") { "[${120 + it * 0.0001},30]" }}
          ]},"properties":{"seg_type":"trip","start_ms":$start,"end_ms":${start+180000}}}
        """
        val day = decode(200,"""{"type":"FeatureCollection","coord_sys":"gcj02","features":[
            ${segment(146,1000)},${segment(179,200000)}]}""").day!!
        assertEquals(date,day.date)
        assertEquals(325,day.pointCount)
        assertEquals(2,day.segments.size)
    }
}
