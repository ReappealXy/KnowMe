package com.rexy.knowme.usagelab

internal data class Reading(val wechatMs: Long, val douyinMs: Long, val switches: Int)

/** Only two aggregate counters survive a trial. Never keep a list of other apps or windows. */
internal class Trial(val start: Long) {
    companion object {
        const val MAX_MS = 5 * 60_000L
        const val WECHAT = "com.tencent.mm"
        const val DOUYIN = "com.ss.android.ugc.aweme"
    }
    private var cursor = start
    private var active: String? = null
    private var activeWindow: Int? = null
    private var inLab = false
    private var wechat = 0L
    private var douyin = 0L
    private var switches = 0
    val deadline = start + MAX_MS

    // A late window from the previous task (e.g. a floating video) may report its
    // package again after the user is already back. An Activity boundary takes priority.
    fun labVisibility(visible: Boolean, at: Long) {
        advance(at)
        active = null
        activeWindow = null
        inLab = visible
    }

    fun change(pkg: String?, at: Long, window: Int? = null, focused: Int? = null, display: Int = 0) {
        if (inLab || at < cursor || at >= deadline) return
        // Ignore the rear display and background windows while our last target
        // is still focused. A real focus transfer to another app ends the span.
        if (display > 0) return
        if (activeWindow != null && focused == activeWindow && window != activeWindow) return
        val target = pkg?.takeIf { it == WECHAT || it == DOUYIN }
        if (target != active && target != null) switches++
        advance(at)
        active = target
        activeWindow = if (target == null) null else window
    }

    private fun advance(at: Long) {
        val end = at.coerceIn(cursor, deadline)
        when (active) {
            WECHAT -> wechat += end - cursor
            DOUYIN -> douyin += end - cursor
        }
        cursor = end
    }

    fun finish(at: Long): Reading {
        advance(at)
        active = null
        return Reading(wechat, douyin, switches)
    }
}
