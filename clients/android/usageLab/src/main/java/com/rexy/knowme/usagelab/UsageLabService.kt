package com.rexy.knowme.usagelab

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.rexy.knowme.shared.XiaomiPage
import com.rexy.knowme.shared.Today
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import java.time.LocalDate

internal const val STORE = "usage_lab"
internal const val PENDING = "pending"
internal const val NOTICE = "notice"

class UsageLabService : AccessibilityService() {
    companion object {
        var connected: UsageLabService? = null
            private set
        const val READ_MS = 25_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(STORE, MODE_PRIVATE) }
    private var trial: Trial? = null
    private var readUntil = 0L
    private var startDate = LocalDate.now()
    private var previous: Today? = null
    private var registered = false
    val timing get() = trial != null
    val reading get() = readUntil != 0L
    val remaining get() = ((trial?.deadline ?: readUntil) - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            when {
                timing -> finishTrial("已在锁屏或熄屏时停止")
                reading -> cancel("屏幕已关闭，请重新读取")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        events(false)
        if (!registered) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
            else registerReceiver(screenOff, filter)
            registered = true
        }
        if (prefs.contains(PENDING)) cancel("上次测试被中断，请重新开始")
    }

    private fun events(on: Boolean) {
        val config = serviceInfo ?: return
        config.eventTypes = if (on) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
        val interactive = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        config.flags = if (on) config.flags or interactive else config.flags and interactive.inv()
        serviceInfo = config
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun beginTrial() {
        if (reading || timing || !unlocked()) return
        val now = SystemClock.elapsedRealtime()
        startDate = LocalDate.now()
        trial = Trial(now).apply { labVisibility(true, now) }
        prefs.edit().putString(PENDING,"trial").remove(NOTICE).apply()
        events(true)
        handler.postDelayed({ finishTrial("5 分钟测试已结束") }, Trial.MAX_MS)
    }

    internal fun labVisibility(visible: Boolean) {
        trial?.labVisibility(visible, SystemClock.elapsedRealtime())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val session = trial ?: return
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (remaining == 0L || !unlocked()) {
            finishTrial("计时已结束")
            return
        }
        // No event text, source node, notification, or window content is read in this mode.
        val age = (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0L)
        val at = SystemClock.elapsedRealtime() - age
        val display = if (Build.VERSION.SDK_INT >= 33) event.displayId else 0
        val window = event.windowId.takeIf { it >= 0 }
        session.change(event.packageName?.toString(), at, window, focusedId(), display)
    }

    /** Only window IDs and focus state, never window titles or view trees. */
    @Suppress("DEPRECATION")
    private fun focusedId(): Int? {
        val current = try { windows } catch (_: SecurityException) { return null }
            catch (_: IllegalStateException) { return null }
        return try {
            current.firstOrNull { it.isFocused }?.id?.takeIf { it >= 0 }
        } finally {
            if (Build.VERSION.SDK_INT < 33) current.forEach { it.recycle() }
        }
    }

    fun finishTrial(message: String = "已停止计时") {
        val session = trial ?: return
        val result = session.finish(SystemClock.elapsedRealtime())
        reset()
        prefs.edit().remove(PENDING).putString(NOTICE, message)
            .putLong("trialAt", System.currentTimeMillis())
            .putLong("wechatMs", result.wechatMs).putLong("douyinMs", result.douyinMs)
            .putInt("switches", result.switches).apply()
    }

    fun beginRead() {
        if (reading || timing || !unlocked()) return
        startDate = LocalDate.now()
        readUntil = SystemClock.elapsedRealtime() + READ_MS
        previous = null
        prefs.edit().putString(PENDING,"read").remove(NOTICE).apply()
        handler.postDelayed(::inspectPage, 650)
    }

    private fun inspectPage() {
        if (!reading) return
        if (remaining == 0L || !unlocked() || startDate != LocalDate.now()) {
            cancel("未读到今日数据，请确认小米统计页停在「日」的顶部后重试")
            Toast.makeText(this, "本次未读到，返回时长实验重试", Toast.LENGTH_SHORT).show()
            return
        }
        val result = try {
            rootInActiveWindow?.let(XiaomiPage::read)
        } catch (_: IllegalStateException) { null }
          catch (_: SecurityException) { null }
        if (result != null && result == previous) {
            reset()
            prefs.edit().remove(PENDING).putString(NOTICE, "已读取小米今天的统计")
                .putLong("readAt", System.currentTimeMillis()).putInt("total", result.totalMin)
                .putInt("wechat", result.wechatMin ?: -1).putInt("douyin", result.douyinMin ?: -1).apply()
            Toast.makeText(this, "已读取，请返回 KnowMe 时长实验", Toast.LENGTH_SHORT).show()
        } else {
            previous = result
            handler.postDelayed(::inspectPage, 480)
        }
    }

    private fun reset() {
        handler.removeCallbacksAndMessages(null)
        if (timing) events(false)
        trial = null
        readUntil = 0L
        previous = null
    }

    fun cancel(message: String = "已取消本次读取") {
        reset()
        prefs.edit().remove(PENDING).putString(NOTICE, message).apply()
    }

    override fun onInterrupt() {
        if (timing || reading) cancel("服务中断，请重新测试")
    }

    private fun disconnect() {
        if (connected !== this) return
        connected = null
        handler.removeCallbacksAndMessages(null)
        if (timing || reading) prefs.edit().remove(PENDING).putString(NOTICE, "服务已断开，本次测试未完成").apply()
        trial = null
        readUntil = 0L
        previous = null
        if (registered) {
            unregisterReceiver(screenOff)
            registered = false
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }
}
