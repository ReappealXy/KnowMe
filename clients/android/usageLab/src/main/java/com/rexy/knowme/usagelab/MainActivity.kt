package com.rexy.knowme.usagelab

import com.rexy.knowme.shared.XiaomiPage

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal fun duration(minutes: Int): String = when {
    minutes < 0 -> "未读到"
    minutes < 60 -> "$minutes 分钟"
    minutes % 60 == 0 -> (minutes / 60).toString() + " 小时"
    else -> (minutes / 60).toString() + " 小时 " + (minutes % 60) + " 分钟"
}

internal fun stopwatch(ms: Long): String = when {
    ms < 0L -> "—"
    ms in 1..999 -> "不足 1 秒"
    ms < 60_000 -> (ms / 1000).toString() + " 秒"
    else -> (ms / 60_000).toString() + " 分 " + (ms / 1000 % 60) + " 秒"
}

@Suppress("SetTextI18n")
class MainActivity : Activity() {
    private val ink = Color.rgb(20, 46, 39)
    private val muted = Color.rgb(78, 101, 94)
    private val green = Color.rgb(0, 105, 80)
    private val mint = Color.rgb(221, 244, 234)
    private val prefs by lazy { getSharedPreferences(STORE, MODE_PRIVATE) }
    private val service get() = UsageLabService.connected
    private lateinit var page: LinearLayout
    private lateinit var permission: Button
    private lateinit var status: TextView
    private lateinit var notice: TextView
    private lateinit var stamp: TextView
    private lateinit var total: TextView
    private lateinit var todayApps: Pair<TextView, TextView>
    private lateinit var trialApps: Pair<TextView, TextView>
    private lateinit var detail: TextView
    private lateinit var read: Button
    private lateinit var runTrial: Button
    private lateinit var clear: Button

    private fun dp(px: Int) = (px * resources.displayMetrics.density).roundToInt()
    private fun shape(bg: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(bg)
    }
    private fun <T : View> LinearLayout.place(view: T, gap: Int = 0, weight: Float = 0f): T {
        addView(view, LinearLayout.LayoutParams(if (weight > 0) 0 else -1, -2, weight).apply {
            topMargin = dp(gap)
        })
        return view
    }
    private fun LinearLayout.label(value: String, size: Int, color: Int = ink, bold: Boolean = false, gap: Int = 0) =
        place(TextView(this@MainActivity).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setLineSpacing(dp(3).toFloat(), 1f)
        }, gap)
    private fun LinearLayout.action(value: String, primary: Boolean = false, gap: Int = 12, click: () -> Unit) =
        place(Button(this@MainActivity).apply {
            text = value
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            minimumHeight = dp(48)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            setTextColor(if (primary) Color.WHITE else green)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x28409E81),
                shape(if (primary) green else mint, 14), null)
            elevation = 0f
            stateListAnimator = null
            setOnClickListener { click() }
        }, gap)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun panel(bg: Int = Color.WHITE) = page.place(column().apply {
        background = shape(bg, 22)
        setPadding(dp(18), dp(17), dp(18), dp(18))
    }, 14)
    private fun LinearLayout.apps(dark: Boolean): Pair<TextView, TextView> {
        val grid = place(LinearLayout(this@MainActivity), 14)
        fun cell(app: String): TextView {
            val c = grid.place(column(), weight = 1f)
            c.label(app, 13, if (dark) 0xffbbded1.toInt() else muted)
            return c.label("—", 19, if (dark) Color.WHITE else ink, true, 3)
        }
        val left = cell("微信")
        grid.addView(View(this@MainActivity).apply {
            setBackgroundColor(if (dark) 0xff487268.toInt() else 0xffdaebe5.toInt())
        }, LinearLayout.LayoutParams(dp(1), dp(40)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginEnd = dp(16)
        })
        return left to cell("抖音")
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page = column()
        val outer = ScrollView(this).apply {
            isFillViewport = true
            addView(page)
            setOnApplyWindowInsetsListener { _, insets ->
                @Suppress("DEPRECATION")
                setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }
        page.setPadding(dp(18), dp(20), dp(18), dp(28))
        page.label("KnowMe    /    单应用实验", 13, green, true)
        page.label("屏幕使用时长", 28, ink, true, 5)
        status = page.label("", 14, muted, gap = 8)
        permission = page.action("设置无障碍服务") { authorize() }
        notice = page.label("", 14, green, true, 10)
        panel(0xff123e35.toInt()).apply {
            stamp = label("小米统计", 14, 0xffbfead9.toInt(), true)
            total = label("—", 32, Color.WHITE, true, 6)
            todayApps = apps(true)
            label("打开小米统计后，停在「日」顶部约 2 秒，再返回这里。只读取页面上可见的数字。",
                13, 0xffc5e6dc.toInt(), gap = 14)
            read = action("读取小米今日统计") { openToday() }
        }
        panel().apply {
            label("双开计时测试", 19, ink, true)
            label("开始后切到双开微信或抖音，用一会儿再返回并结束。只估算本次前台时间，同名应用合并计时。",
                14, muted, gap = 8)
            trialApps = apps(false)
            detail = label("", 13, muted, gap = 12)
            runTrial = action("开始计时", true) { toggleTrial() }
        }
        page.label("两组数字分别显示，不能相加。无网络和定位权限。仅保留最近一次成功读取和最近一次计时结果。",
            13, muted, gap = 16)
        clear = page.action("清除本机结果") {
            AlertDialog.Builder(this).setTitle("清除两组实验结果？")
                .setMessage("只清除实验版数据，不影响小米或正式版的统计。")
                .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ ->
                    prefs.edit().clear().apply()
                    render()
                }.show()
        }
        setContentView(outer)
    }

    private fun authorize() {
        if (service != null) {
            AlertDialog.Builder(this).setTitle("关闭时长实验的无障碍服务？")
                .setMessage("正在进行的测试将取消，之前的结果保留在本机。")
                .setNegativeButton("取消", null).setPositiveButton("关闭服务") { _, _ ->
                    service?.disableSelf()
                }.show()
            return
        }
        AlertDialog.Builder(this).setTitle("先了解这项权限")
            .setMessage("系统会授予读取窗口内容的能力。只有点「读取小米今日统计」后，实验版才会检查小米统计页面，最多 25 秒。\n\n计时测试只根据应用切换和时间估算微信、抖音用时，不读聊天文字，不截图，不上传。熄屏或满 5 分钟自动结束。\n\n同意后，在系统无障碍设置中找到「KnowMe 时长实验」并手动开启。")
            .setNegativeButton("暂不开启", null)
            .setPositiveButton("同意，去设置") { _, _ ->
                if (!launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
                    prefs.edit().putString(NOTICE, "请手动打开系统设置中的「无障碍」").apply()
                }
            }.show()
    }

    private fun launch(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) { false }
      catch (_: SecurityException) { false }

    private fun openToday() {
        val lab = service ?: return authorize()
        if (lab.reading) {
            lab.cancel()
        } else {
            lab.beginRead()
            if (lab.reading && !launch(Intent(XiaomiPage.ACTION).setPackage(XiaomiPage.PACKAGE)) &&
                !launch(Intent("miui.action.usagestas.MAIN").setPackage(XiaomiPage.PACKAGE))) {
                lab.cancel("未找到小米的屏幕使用时长页面，本机可能不支持")
            }
        }
        render()
    }

    private fun toggleTrial() {
        val lab = service ?: return authorize()
        if (lab.timing) lab.finishTrial() else lab.beginTrial()
        render()
    }

    private fun Button.available(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
    }

    private fun render() {
        val lab = service
        val timing = lab?.timing == true
        val reading = lab?.reading == true
        val busy = reading || timing
        val seconds = ((lab?.remaining ?: 0L) + 999) / 1000
        status.text = when {
            lab == null -> "先开启「KnowMe 时长实验」，再选择下方测试。"
            timing -> "计时中  ·  剩余 $seconds 秒，熄屏自动结束"
            reading -> "等待读取小米统计  ·  剩余 $seconds 秒"
            else -> "服务已就绪  ·  等待你开始测试"
        }
        permission.text = if (lab == null) "设置无障碍服务" else "关闭无障碍服务"
        notice.text = when {
            busy -> ""
            prefs.contains(PENDING) -> "上次测试未完成，请重新开始"
            else -> prefs.getString(NOTICE, "")
        }
        notice.visibility = if (notice.text.isBlank()) View.GONE else View.VISIBLE
        fun dateAt(key: String): String {
            val zoned = Instant.ofEpochMilli(prefs.getLong(key, 0)).atZone(ZoneId.systemDefault())
            val pattern = if (zoned.toLocalDate() == LocalDate.now()) "今天 HH:mm" else "yyyy/MM/dd HH:mm"
            return zoned.format(DateTimeFormatter.ofPattern(pattern, Locale.CHINA))
        }
        val hasRead = prefs.contains("readAt")
        stamp.text = if (hasRead) "小米统计   /   " + dateAt("readAt") else "小米统计   /   暂无快照"
        total.text = if (hasRead) duration(prefs.getInt("total", -1)) else "等待读取"
        todayApps.first.text = if (hasRead) duration(prefs.getInt("wechat", -1)) else "—"
        todayApps.second.text = if (hasRead) duration(prefs.getInt("douyin", -1)) else "—"
        read.text = if (reading) "取消本次读取" else "读取小米今日统计"
        read.available(!timing)
        runTrial.text = if (timing) "结束并查看结果" else "开始 5 分钟测试"
        runTrial.available(!reading)
        val hasTrial = prefs.contains("trialAt")
        val count = prefs.getInt("switches", 0)
        trialApps.first.text = if (timing || count == 0) "—" else stopwatch(prefs.getLong("wechatMs", -1))
        trialApps.second.text = if (timing || count == 0) "—" else stopwatch(prefs.getLong("douyinMs", -1))
        detail.text = when {
            timing -> "正在测试，可随时提前结束。"
            !hasTrial -> "只计开始后的用时，无法补回之前的记录。"
            count == 0 -> dateAt("trialAt") + "  ·  未检测到目标应用切换，请重试。"
            else -> dateAt("trialAt") + "  ·  检测到 $count 次进入目标应用"
        }
        clear.available(!busy && (hasRead || hasTrial || notice.text.isNotBlank()))
    }
    private val tick = object : Runnable {
        override fun run() {
            render()
            page.postDelayed(this, 1000)
        }
    }
    override fun onResume() {
        super.onResume()
        service?.labVisibility(true)
        tick.run()
    }
    override fun onPause() {
        service?.labVisibility(false)
        page.removeCallbacks(tick)
        super.onPause()
    }
}
