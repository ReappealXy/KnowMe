package com.rexy.knowme

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.service.CollectorService
import com.rexy.knowme.service.WatchdogWorker
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMS_FOREGROUND = 101
        private const val REQ_PERM_BG_LOCATION = 102
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvLastFix: TextView
    private lateinit var tvMetrics: TextView
    private lateinit var tvSyncState: TextView
    private lateinit var btnToggleService: Button
    private lateinit var btnPause30m: Button

    private lateinit var rowFineLoc: TextView
    private lateinit var rowBgLoc: TextView
    private lateinit var rowUsage: TextView
    private lateinit var rowBattery: TextView
    private lateinit var rowNotif: TextView

    private lateinit var etServerUrl: EditText
    private lateinit var etToken: EditText

    private val refreshTick = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 2500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0F172A")
        WatchdogWorker.schedule(this)
        setContentView(buildContentView())

        // Auto-start service immediately if foreground location is already granted & tracking enabled
        if (Prefs.isTrackingEnabled(this) && CollectorService.hasLocationPermission(this) && !CollectorService.isRunning) {
            CollectorService.startSafely(this)
        }
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.isTrackingEnabled(this) && CollectorService.hasLocationPermission(this) && !CollectorService.isRunning) {
            CollectorService.startSafely(this)
        }
        uiHandler.removeCallbacks(refreshTick)
        refreshUi()
        uiHandler.postDelayed(refreshTick, 2500L)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(refreshTick)
        super.onPause()
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            isFillViewport = true
            fitsSystemWindows = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(32))
        }

        // Header
        root.addView(TextView(this).apply {
            text = "KnowMe 知我"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        })
        root.addView(TextView(this).apply {
            text = "单后台全天候生命轨迹与屏幕使用采集器 (免 VPN 直连)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(4), 0, dp(14))
        })

        // Card 1: Live Status
        val statusCard = makeCard()
        tvStatusBadge = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        tvLastFix = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#1E293B"))
            setPadding(0, dp(8), 0, dp(4))
        }
        tvMetrics = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, dp(2), 0, dp(4))
        }
        tvSyncState = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#475569"))
        }
        statusCard.addView(tvStatusBadge)
        statusCard.addView(tvLastFix)
        statusCard.addView(tvMetrics)
        statusCard.addView(tvSyncState)

        // Action Buttons Row
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        val btnSyncNow = makeActionButton("立即上传队列", "#0284C7") {
            if (CollectorService.isRunning) {
                CollectorService.startSafely(this, CollectorService.ACTION_SYNC_NOW)
                Toast.makeText(this, "已触发后台同步与屏幕时长扫描", Toast.LENGTH_SHORT).show()
            } else {
                Thread {
                    UsageEventsTracker.collectIncremental(this)
                    com.rexy.knowme.data.BatchUploader.resetBackoff()
                    com.rexy.knowme.data.BatchUploader.flushQueue(this, forceManual = true)
                    runOnUiThread { refreshUi() }
                }.start()
            }
        }
        btnPause30m = makeActionButton("暂停 30 分钟", "#D97706") {
            if (Prefs.isCurrentlyPaused(this)) {
                Prefs.setPausedUntilMs(this, 0L)
            } else {
                Prefs.setPausedUntilMs(this, System.currentTimeMillis() + 30 * 60_000L)
            }
            if (CollectorService.isRunning) {
                CollectorService.startSafely(this, CollectorService.ACTION_REFRESH_PAUSE)
            }
            refreshUi()
        }
        btnRow.addView(btnSyncNow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        btnRow.addView(btnPause30m, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusCard.addView(btnRow)

        btnToggleService = makeActionButton("启动常驻采集", "#059669") {
            if (CollectorService.isRunning) {
                val stopIntent = Intent(this, CollectorService::class.java).apply { action = CollectorService.ACTION_STOP }
                startService(stopIntent)
                uiHandler.postDelayed({ refreshUi() }, 400L)
            } else {
                if (!CollectorService.hasLocationPermission(this)) {
                    requestForegroundPermissions()
                } else {
                    Prefs.setTrackingEnabled(this, true)
                    Prefs.setPausedUntilMs(this, 0L)
                    CollectorService.startSafely(this)
                    uiHandler.postDelayed({ refreshUi() }, 400L)
                }
            }
        }
        statusCard.addView(btnToggleService, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(statusCard)

        // Card 2: Xiaomi HyperOS 5-Step Permission & Keep-Alive Checklist
        val permCard = makeCard()
        permCard.addView(makeSectionTitle("小米澎湃 OS 权限与过夜保活自检 (全绿即可卸载旧软件)"))

        rowFineLoc = makeCheckRow { requestForegroundPermissions() }
        rowBgLoc = makeCheckRow { requestBackgroundLocation() }
        rowUsage = makeCheckRow { openUsageAccessSettings() }
        rowBattery = makeCheckRow { requestIgnoreBatteryOptimizations() }
        rowNotif = makeCheckRow { requestForegroundPermissions() }

        permCard.addView(rowFineLoc)
        permCard.addView(rowBgLoc)
        permCard.addView(rowUsage)
        permCard.addView(rowBattery)
        permCard.addView(rowNotif)

        val btnHyperOsGuide = makeActionButton("澎湃 OS 锁屏不断连 3 步必设指引 (点此跳转设置)", "#334155") {
            showHyperOsKeepAliveDialog()
        }
        permCard.addView(btnHyperOsGuide, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        root.addView(permCard)

        // Card 3: Server Connection Config (Pre-filled out of the box!)
        val cfgCard = makeCard()
        cfgCard.addView(makeSectionTitle("服务器只写网关配置 (已预填免 VPN 公网地址)"))

        cfgCard.addView(makeLabel("HTTPS 只写网关地址"))
        etServerUrl = EditText(this).apply {
            setText(Prefs.getServerUrl(this@MainActivity))
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        cfgCard.addView(etServerUrl)

        cfgCard.addView(makeLabel("本机独立写入 Token"))
        etToken = EditText(this).apply {
            setText(Prefs.getWriteToken(this@MainActivity))
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        cfgCard.addView(etToken)

        val btnSaveCfg = makeActionButton("保存连接配置并测试上传", "#0F172A") {
            Prefs.setServerUrl(this, etServerUrl.text.toString())
            Prefs.setWriteToken(this, etToken.text.toString())
            Toast.makeText(this, "已保存服务器配置，正在测试同步…", Toast.LENGTH_SHORT).show()
            Thread {
                com.rexy.knowme.data.BatchUploader.resetBackoff()
                com.rexy.knowme.data.BatchUploader.flushQueue(this, forceManual = true)
                runOnUiThread { refreshUi() }
            }.start()
        }
        cfgCard.addView(btnSaveCfg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(cfgCard)

        scroll.addView(root)
        return scroll
    }

    private fun refreshUi() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasBg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasUsage = UsageEventsTracker.isGranted(this)
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(packageName) == true
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        val running = CollectorService.isRunning
        val paused = Prefs.isCurrentlyPaused(this)
        val mode = Prefs.getMotionMode(this)

        when {
            !running -> {
                tvStatusBadge.text = "⚪ 服务未运行 (请先完成下方绿灯授权后启动)"
                tvStatusBadge.setTextColor(Color.parseColor("#DC2626"))
                btnToggleService.text = "启动 KnowMe 常驻采集"
            }
            paused -> {
                val untilStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(Prefs.getPausedUntilMs(this)))
                tvStatusBadge.text = "⏸️ 已暂停记录 (将于 $untilStr 自动恢复)"
                tvStatusBadge.setTextColor(Color.parseColor("#D97706"))
                btnToggleService.text = "停止常驻服务"
            }
            mode == "stationary_sleep" -> {
                tvStatusBadge.text = "🌙 静止省电休眠中 (GPS 已挂起，移动/断 Wi-Fi 秒级唤醒)"
                tvStatusBadge.setTextColor(Color.parseColor("#0284C7"))
                btnToggleService.text = "停止常驻服务"
            }
            else -> {
                tvStatusBadge.text = "🟢 正在运行采集 ($mode)"
                tvStatusBadge.setTextColor(Color.parseColor("#059669"))
                btnToggleService.text = "停止常驻服务"
            }
        }

        btnPause30m.text = if (paused) "立即恢复采集" else "暂停 30 分钟"

        val fixMs = Prefs.getLastFixMs(this)
        val fixTimeStr = if (fixMs > 0) SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(fixMs)) else "--:--:--"
        tvLastFix.text = "最近位置 ($fixTimeStr)：${Prefs.getLastFixDesc(this)}"

        val qdb = QueueDb.get(this)
        val todayPts = qdb.getTodayFixCount(todayStartMs())
        val (qCount, oldestMs) = qdb.getQueueStats()
        val oldestStr = if (qCount > 0 && oldestMs > 0) {
            " (最早 " + SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(oldestMs)) + ")"
        } else ""
        val usageStr = UsageEventsTracker.getTodaySummaryText(this)
        tvMetrics.text = "今日已采定位：$todayPts 点  |  本地待传队列：$qCount 条$oldestStr\n$usageStr"

        val syncOkMs = Prefs.getLastSyncOkMs(this)
        val syncTimeStr = if (syncOkMs > 0) SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(syncOkMs)) else "无"
        tvSyncState.text = "同步状态：${Prefs.getLastSyncMsg(this)} (最近成功: $syncTimeStr)"

        setRowState(rowFineLoc, hasFine, "1. 前台精确定位权限 (高德 Wi-Fi 认店与 GPS 必需)", "点击授权")
        setRowState(rowBgLoc, hasBg, "2. 后台定位「始终允许」 (锁屏持续记录路线必需)", "点击去选始终允许")
        setRowState(rowUsage, hasUsage, "3. 使用情况访问权限 (统计微信等 App 时长必需)", "点击去开启")
        setRowState(rowBattery, ignoringBattery, "4. 省电策略「无限制」 (防止夜间睡眠被杀后台)", "点击一键豁免")
        setRowState(rowNotif, hasNotif, "5. 常驻状态栏通知权限 (显示实时点数与队列)", "点击授权")
    }

    private fun setRowState(tv: TextView, ok: Boolean, title: String, actionHint: String) {
        if (ok) {
            tv.text = "✅ $title"
            tv.setTextColor(Color.parseColor("#059669"))
        } else {
            tv.text = "🔴 $title  → [$actionHint]"
            tv.setTextColor(Color.parseColor("#DC2626"))
        }
    }

    private fun requestForegroundPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(perms.toTypedArray(), REQ_PERMS_FOREGROUND)
    }

    private fun requestBackgroundLocation() {
        if (!CollectorService.hasLocationPermission(this)) {
            Toast.makeText(this, "请先开启第 1 项前台精确定位，再开启始终允许", Toast.LENGTH_SHORT).show()
            requestForegroundPermissions()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_PERM_BG_LOCATION)
        }
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {
                openAppDetails()
            }
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm?.isIgnoringBatteryOptimizations(packageName) != true) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
        } catch (_: Exception) {
            openAppDetails()
        }
    }

    private fun showHyperOsKeepAliveDialog() {
        AlertDialog.Builder(this)
            .setTitle("小米澎湃 OS 锁屏 8 小时不断连设置")
            .setMessage(
                "完成以下 3 个开关，以后哪怕重启或锁屏睡一晚也稳如磐石：\n\n" +
                "① 应用设置页 →「省电策略」选【无限制】\n" +
                "② 应用设置页 → 开启【后台自启动】\n" +
                "③ 上滑调出多任务卡片 → 长按或下拉 KnowMe 卡片点击【小锁图标加锁】"
            )
            .setPositiveButton("去 KnowMe 应用详情页设置") { _, _ -> openAppDetails() }
            .setNegativeButton("我知道了", null)
            .show()
    }

    private fun openAppDetails() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (CollectorService.hasLocationPermission(this) && Prefs.isTrackingEnabled(this) && !CollectorService.isRunning) {
            CollectorService.startSafely(this)
        }
        refreshUi()
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#E2E8F0"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
    }

    private fun makeSectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#0F172A"))
        setPadding(0, 0, 0, dp(8))
    }

    private fun makeLabel(label: String): TextView = TextView(this).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.parseColor("#64748B"))
        setPadding(0, dp(6), 0, dp(2))
    }

    private fun makeCheckRow(onClick: () -> Unit): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        setPadding(dp(8), dp(9), dp(8), dp(9))
        setOnClickListener { onClick() }
    }

    private fun makeActionButton(title: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = title
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(hexColor))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun todayStartMs(): Long {
        return Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}
