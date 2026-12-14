package com.rexy.knowme.data

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** An independent HTTPS client. No uploader credentials, redirects or disk cache. */
internal object MobileTrack {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private const val MAX_BYTES = 4L * 1024 * 1024
    private val grant = Regex("km_route_[A-Za-z0-9_-]{43}")

    fun validToken(token: String) = grant.matches(token)

    fun origin(input: String): String? {
        val url = input.trim().toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.encodedPath != "/" || url.query != null || url.fragment != null ||
            url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.toString().removeSuffix("/")
    }

    fun newCall(url: String, token: String, date: LocalDate): Call {
        val base = requireNotNull(origin(url))
        require(validToken(token))
        return client.newCall(Request.Builder()
            .url("$base/api/v1/mobile/track/$date")
            .header("Authorization", "Bearer $token")
            .header("Cache-Control", "no-store")
            .build())
    }

    class Result(val day: RouteDay?, val message: String)

    fun decode(date: LocalDate, response: Response): Result {
        return when (response.code) {
            401, 403 -> Result(null, "只读授权无效或已撤销，请在设置中更新")
            429 -> Result(null, "请求较多，请稍后刷新")
            200 -> {
                val body = response.body ?: return Result(null, "电脑路线数据不完整")
                if (body.source().request(MAX_BYTES + 1)) return Result(null, "电脑路线数据过大")
                val day = try {
                    RemoteRoute.parse(date, body.string())
                } catch (_: IllegalArgumentException) {
                    return Result(null, "电脑路线格式异常")
                }
                if (day.pointCount == 0) Result(null, "电脑当天暂无路线")
                else Result(day, "服务器路线")
            }
            else -> Result(null, "暂时无法读取电脑路线（${response.code}）")
        }
    }

    fun fetch(call: Call, date: LocalDate, done: (Result) -> Unit) {
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                done(Result(null, "未能连接电脑轨迹服务"))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use { decode(date, it) }
                } catch (_: IOException) {
                    Result(null, "网络中断，请稍后刷新")
                }
                done(result)
            }
        })
    }
}
