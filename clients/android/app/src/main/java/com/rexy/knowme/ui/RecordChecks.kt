package com.rexy.knowme.ui

import android.content.Context
import android.os.SystemClock
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.MobileApi
import com.rexy.knowme.service.CollectorService
import org.json.JSONObject

internal fun healthIssue(data: JSONObject?, now: Long): String? {
    val sync = data?.optJSONObject("sync")
    val last = data?.optLong("health_ms") ?: 0L
    return when {
        sync?.optString("state") == "failed" -> sync.optString("error").takeIf { it.isNotBlank() && it != "null" }
            ?.take(100) ?: "同步失败，请检查小米登录"
        last > 0 && now - last > 48 * 3600_000L -> "超过两天没有新健康记录"
        else -> null
    }
}

@Suppress("SetTextI18n")
internal class RecordChecks(private val c: Context, private val api: MobileApi) {
    private val gps = c.label("定位  ·  正在检查",14)
    private val phone = c.label("手机使用  ·  正在检查",14)
    private val queue = c.label("上传  ·  正在检查",14)
    private val server = c.label("服务器  ·  等待检查",14)
    private val pc = c.label("电脑  ·  等待检查",14)
    private val health = c.label("小米健康  ·  等待检查",14)
    private var updated = -100_000L
    private var busy = false
    private var last: JSONObject? = null
    val panel = c.panel().apply {
        put(c.row().apply {
            put(c.label("记录检查",18,ink,true),width=0,weight=1f)
            put(c.action("检查") { checkServer() },width=FIT)
        })
        listOf(gps,phone,queue,server,pc,health).forEach { put(it,7) }
    }
    fun reset() {
        updated = -100_000L
        busy = false
        last = null
        listOf(server,pc,health).forEach { it.setTextColor(ink) }
        checkServer()
    }
    private fun checkServer() {
        if (busy) return
        updated = SystemClock.elapsedRealtime()
        if (!api.configured) {
            server.text = "服务器  ·  请在设置中检查服务器连接"
            pc.text = "电脑  ·  未连接"
            health.text = "小米健康  ·  未连接"
            return
        }
        busy = true
        server.text = "服务器  ·  检查中…"
        api.get(if (api.life) "status" else "health/status") { data, err ->
            busy = false
            last = data
            server.text = "服务器  ·  " + (err ?: if (api.life) "已连接 · 生活记录" else "已连接 · 仅健康")
            server.setTextColor(if (data == null) errorInk else jade)
            pc.text = "电脑  ·  " + when {
                !api.life -> "需要生活记录授权"
                data == null -> "未能读取"
                else -> stamp(data.optLong("pc_ms"))
            }
            val issue = healthIssue(data,System.currentTimeMillis())
            health.text = "小米健康  ·  " + (issue ?: if(data == null) "未能读取" else stamp(data.optLong("health_ms")))
            health.setTextColor(if (issue != null) errorInk else ink)
        }
    }

    private fun stamp(ms: Long) = if (ms > 0L) "最近记录 " + clock(ms,"M/d HH:mm") else "暂无记录"

    fun refresh(count: Int, oldest: Long, fix: Long, access: Boolean) {
        val now = System.currentTimeMillis()
        val idle = when {
            !Prefs.isTrackingEnabled(c) -> "已停止"
            Prefs.isCurrentlyPaused(c) -> "已暂停"
            !CollectorService.isRunning -> "采集未运行"
            else -> null
        }
        val delayed = idle == null && fix > 0 && now - fix > 10*60_000L
        gps.text = "定位  ·  " + (idle ?: if(delayed) "超过 10 分钟未更新" else stamp(fix))
        gps.setTextColor(if (delayed) amber else ink)
        phone.text = "手机使用  ·  " + (idle ?: when {
            !access -> "缺少使用情况权限"
            api.life && last != null -> stamp(last!!.optLong("phone_ms"))
            else -> "已开启采集"
        })
        val blocked = count > 0 && oldest > 0 && now-oldest >= 30*60_000L
        queue.text = when {
            Prefs.upload(c) == null -> "上传  ·  请检查手机上传码和地址"
            blocked -> "积压 $count 条  ·  " + Prefs.getLastSyncMsg(c)
            else -> "待上传 $count 条  ·  上次成功 " + clock(Prefs.getLastSyncOkMs(c),"M/d HH:mm")
        }
        queue.setTextColor(if (blocked) errorInk else ink)
        if (SystemClock.elapsedRealtime()-updated > 90_000L) checkServer()
    }
}
