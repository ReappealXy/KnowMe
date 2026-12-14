package com.rexy.knowme.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.rexy.knowme.Prefs
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.collector.UsageSupplement
import com.rexy.knowme.collector.WindowHistory
import com.rexy.knowme.shared.Today
import com.rexy.knowme.shared.XiaomiPage
import java.time.LocalDate

/** The native usage permission is still required. The user explicitly enables
 * this service in Android settings and can turn it off at any time. */
class UsageAssistService : AccessibilityService() {
    companion object {
        @Volatile var connected: UsageAssistService? = null
            private set
        private const val FILE = "knowme_xiaomi_today"
        private const val CHECK_MS = 15_000L
        private var dashboardVisible = false

        fun dashboard(ctx: Context, visible: Boolean) {
            dashboardVisible = visible
            if (visible) WindowHistory.close(ctx)
        }

        internal fun snapshot(ctx: Context): Pair<Long,Today>? {
            val p = ctx.getSharedPreferences(FILE,MODE_PRIVATE)
            val time = p.getLong("readAt",0)
            if (time <= 0L || p.getString("date","") != LocalDate.now().toString()) return null
            return time to Today(p.getInt("total",0),
                p.getInt("wechat",-1).takeIf { it >= 0 }, p.getInt("douyin",-1).takeIf { it >= 0 })
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var readDeadline = 0L
    private var readDate = LocalDate.now()
    private var previous: Today? = null
    val reading get() = readDeadline > 0L

    private val check = object : Runnable {
        override fun run() {
            if (!WindowHistory.active()) return
            if (!canTime()) WindowHistory.close(this@UsageAssistService)
            else WindowHistory.checkpoint(this@UsageAssistService, System.currentTimeMillis(), focusedId())
            if (WindowHistory.active()) handler.postDelayed(this, CHECK_MS)
        }
    }

    private val off = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            WindowHistory.close(this@UsageAssistService)
            cancelRead()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        serviceInfo?.let {
            it.flags = it.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            serviceInfo = it
        }
        if (!registered) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(off, filter, RECEIVER_NOT_EXPORTED)
            else registerReceiver(off, filter)
            registered = true
        }
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun canTime() = !dashboardVisible && Prefs.isTrackingEnabled(this) &&
        !Prefs.isCurrentlyPaused(this) && unlocked() && UsageEventsTracker.isGranted(this)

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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || connected !== this) return
        val display = if (Build.VERSION.SDK_INT >= 33) event.displayId else 0
        if (display > 0) return
        val pkg = event.packageName?.toString()
        if (pkg == UsageSupplement.REAR) return
        val wasActive = WindowHistory.active()
        if (!wasActive && !UsageSupplement.supports(pkg)) return
        if (!canTime()) {
            WindowHistory.close(this)
            return
        }
        val age = (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0)
        if (age > CHECK_MS) return
        val at = System.currentTimeMillis() - age
        // Do not access event.text, event.source or any view while timing.
        WindowHistory.window(this, pkg, at, event.windowId.takeIf { it >= 0 }, focusedId(), display)
        if (!wasActive && WindowHistory.active()) {
            handler.removeCallbacks(check)
            handler.postDelayed(check, CHECK_MS)
        }
    }

    private val poll = Runnable { inspectPage() }

    internal fun startRead() {
        cancelRead()
        readDate = LocalDate.now()
        readDeadline = SystemClock.elapsedRealtime() + 25_000
        handler.postDelayed(poll, 650)
    }

    internal fun cancelRead() {
        handler.removeCallbacks(poll)
        readDeadline = 0
        previous = null
    }

    private fun inspectPage() {
        if (!reading) return
        if (SystemClock.elapsedRealtime() >= readDeadline || readDate != LocalDate.now() || !unlocked()) {
            cancelRead()
            Toast.makeText(this,"未读到，请在小米「今日屏幕使用时长」顶部重试",Toast.LENGTH_SHORT).show()
            return
        }
        val data = try {
            rootInActiveWindow?.let(XiaomiPage::read)
        } catch (_: SecurityException) { null } catch (_: IllegalStateException) { null }
        if (data != null && data == previous) {
            getSharedPreferences(FILE,MODE_PRIVATE).edit()
                .putLong("readAt", System.currentTimeMillis()).putString("date",readDate.toString())
                .putInt("total",data.totalMin).putInt("wechat",data.wechatMin ?: -1)
                .putInt("douyin",data.douyinMin ?: -1).apply()
            cancelRead()
            Toast.makeText(this,"已读取小米统计，请返回 KnowMe",Toast.LENGTH_SHORT).show()
        } else {
            previous = data
            handler.postDelayed(poll,480)
        }
    }

    override fun onInterrupt() {
        WindowHistory.close(this)
        cancelRead()
    }

    private fun disconnect() {
        if (connected === this) {
            connected = null
            onInterrupt()
        }
        handler.removeCallbacksAndMessages(null)
        if (registered) {
            unregisterReceiver(off)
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
