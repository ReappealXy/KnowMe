package com.rexy.knowme

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.rexy.knowme.collector.UsageEventsTracker
import com.rexy.knowme.data.BatchUploader
import com.rexy.knowme.data.MobileTrack
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.service.CollectorService
import com.rexy.knowme.service.UsageAssistService
import com.rexy.knowme.shared.XiaomiPage
import com.rexy.knowme.service.WatchdogWorker
import com.rexy.knowme.ui.Controls
import com.rexy.knowme.ui.Dashboard
import com.rexy.knowme.ui.clock
import okhttp3.Call
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors

class MainActivity : Activity(), Controls {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var screen: Dashboard
    private var reading = false
    private var lastUsageCheck = -60_000L
    private var visible = false
    private var routeCall: Call? = null
    private var starting = false
    private var warmedDate: LocalDate? = null
    private val warmHealth = Runnable {
        val today = LocalDate.now()
        if (visible && warmedDate != today && screen.api.configured) {
            warmedDate = today
            screen.api.observe("health/$today") {}
        }
    }
    private val refreshTick = object : Runnable {
        override fun run() {
            if (!visible) return
            refreshUi()
            uiHandler.postDelayed(this, 5000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchdogWorker.schedule(this)
        WindowCompat.setDecorFitsSystemWindows(window,false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        screen = Dashboard(this,this)
        screen.routeSettings(Prefs.routeUrl(this),Prefs.routeToken(this).isNotBlank())
        ViewCompat.setOnApplyWindowInsetsListener(screen.root) { view, insets ->
            val gap = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(gap.left,gap.top,gap.right,gap.bottom)
            insets
        }
        setContentView(screen.root)
        screen.select(savedInstanceState?.getInt("page") ?: 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page",screen.selected)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        UsageAssistService.dashboard(this, true)
        UsageAssistService.connected?.cancelRead()
        visible = true
        screen.setForeground(true)
        if (screen.selected == 1) requestRoute(screen.route.selectedDate)
        if (Prefs.isTrackingEnabled(this) && CollectorService.hasLocationPermission(this) && !CollectorService.isRunning) {
            CollectorService.startSafely(this)
        }
        lastUsageCheck = -60_000L
        uiHandler.removeCallbacks(refreshTick)
        refreshTick.run()
        uiHandler.postDelayed(warmHealth,1500L)
    }

    override fun onPause() {
        screen.setForeground(false)
        UsageAssistService.dashboard(this, false)
        visible = false
        requestRoute(null)
        if (screen.selected == 1) screen.route.reset()
        uiHandler.removeCallbacks(refreshTick)
        uiHandler.removeCallbacks(warmHealth)
        super.onPause()
    }

    override fun onDestroy() {
        screen.api.close()
        screen.route.destroy()
        uiHandler.removeCallbacksAndMessages(null)
        worker.shutdown()
        super.onDestroy()
    }

    private fun toast(value:String) = Toast.makeText(this,value,Toast.LENGTH_SHORT).show()

    private fun refreshUi() {
        if (!visible || isDestroyed) return
        fun granted(key:String) = ContextCompat.checkSelfPermission(this,key) == PackageManager.PERMISSION_GRANTED
        val access = UsageEventsTracker.isGranted(this)
        screen.assist(UsageAssistService.connected != null, access, Prefs.isTrackingEnabled(this),
            Prefs.isCurrentlyPaused(this), UsageAssistService.snapshot(this))
        screen.status(CollectorService.isRunning,Prefs.getPausedUntilMs(this),Prefs.getMotionMode(this),listOf(
            granted(Manifest.permission.ACCESS_FINE_LOCATION),
            Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            access,
            getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true,
            Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
        ))
        if (reading) return
        reading = true
        val scan = access && SystemClock.elapsedRealtime() - lastUsageCheck >= 30_000L
        if (scan) lastUsageCheck = SystemClock.elapsedRealtime()
        worker.execute {
            try {
                val db = QueueDb.get(this)
                val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val count = db.getTodayFixCount(midnight)
                val (pending,oldest) = db.getQueueStats()
                val fix = Prefs.getLastFixMs(this)
                val ok = Prefs.getLastSyncOkMs(this)
                val days = db.getRouteDays()
                val retain = db.isRouteHistoryEnabled()
                Prefs.mirrorRouteRetention(this,retain)
                val usage = if (scan) UsageEventsTracker.todayComparison(this) else null
                val backlog = if (pending > 0) "待上传 $pending 条  ·  最早 ${clock(oldest,"MM-dd HH:mm")}" else "没有待上传的记录"
                runOnUiThread {
                    if (visible && !isDestroyed) {
                        if (usage != null && UsageEventsTracker.isGranted(this)) screen.showComparison(usage)
                        screen.checks.refresh(pending,oldest,fix,access)
                        screen.details(Prefs.getLastFixDesc(this),
                            "今日定位 $count 次  ·  最近 ${clock(fix,"MM-dd HH:mm")}",backlog,
                            if (Prefs.upload(this) == null) "请在设置的「服务器连接」中检查手机上传码和地址，待上传记录会保留"
                            else "${Prefs.getLastSyncMsg(this)}\n上次成功  ${clock(ok,"MM-dd HH:mm")}",days,retain)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("KnowMe","Dashboard refresh failed",e)
            } finally {
                uiHandler.post { reading = false }
            }
        }
    }

    override fun toggle() {
        if (CollectorService.isRunning) {
            startService(Intent(this,CollectorService::class.java).setAction(CollectorService.ACTION_STOP))
        } else if (!CollectorService.hasLocationPermission(this)) {
            starting = true
            requestForegroundPermissions()
        } else {
            Prefs.setTrackingEnabled(this,true)
            Prefs.setPausedUntilMs(this,0L)
            CollectorService.startSafely(this)
        }
        uiHandler.postDelayed({ refreshUi() },500L)
    }

    override fun pause() {
        val until = if (Prefs.isCurrentlyPaused(this)) 0L else System.currentTimeMillis() + 30*60_000L
        Prefs.setPausedUntilMs(this,until)
        if (CollectorService.isRunning) CollectorService.startSafely(this,CollectorService.ACTION_REFRESH_PAUSE)
        lastUsageCheck = -60_000L
        refreshUi()
    }

    override fun sync() {
        toast("正在同步，结果会显示在今天页")
        lastUsageCheck = -60_000L
        if (CollectorService.isRunning) {
            CollectorService.startSafely(this,CollectorService.ACTION_SYNC_NOW)
        } else {
            worker.execute {
                if (Prefs.isTrackingEnabled(this)) UsageEventsTracker.collectIncremental(this)
                BatchUploader.resetBackoff()
                BatchUploader.flushQueue(this, forceManual=true)
                uiHandler.post { refreshUi() }
            }
        }
    }

    override fun save(url:String, token:String) {
        if (!Prefs.saveConnection(this,url,token)) {
            toast(if (token.isBlank() && Prefs.upload(this) != null) "更换服务器地址时请重新填写手机上传码"
                else "请填写有效的 HTTPS 服务地址和手机上传码")
            return
        }
        screen.api.connectionChanged()
        warmedDate = null
        screen.resetAccess()
        if (Prefs.routeToken(this).isBlank()) screen.routeSettings(Prefs.routeUrl(this),false)
        screen.select(0)
        sync()
    }

    override fun saveRoute(url: String, token: String) {
        val address = MobileTrack.origin(url)
        if (address == null || !MobileTrack.validToken(token.trim())) {
            toast("请填写 HTTPS 服务地址和电脑生成的轨迹只读授权码")
            return
        }
        Prefs.saveRoute(this,address,token.trim())
        screen.routeSettings(address,true)
        screen.select(1)
    }

    override fun forgetRoute() {
        AlertDialog.Builder(this).setTitle("移除旧版轨迹码？")
            .setMessage("只移除本机保存的七天轨迹码，手机上传码和服务器授权保持不变。")
            .setNegativeButton("取消",null).setPositiveButton("移除") { _,_ ->
                requestRoute(null)
                Prefs.forgetRoute(this)
                screen.route.reset()
                screen.routeSettings(Prefs.routeUrl(this),false)
            }.show()
    }

    override fun requestRoute(date: LocalDate?) {
        routeCall?.cancel()
        routeCall = null
        if (date == null || !visible || screen.selected != 1) return
        if (screen.api.life) {
            screen.route.loadHistory(date) {
                if (visible && screen.selected == 1 && !screen.api.dedicated &&
                    !date.isBefore(LocalDate.now().minusDays(6)) &&
                    MobileTrack.origin(Prefs.routeUrl(this)) == screen.api.origin &&
                    MobileTrack.validToken(Prefs.routeToken(this))) {
                    requestLegacyRoute(date)
                }
            }
            return
        }
        requestLegacyRoute(date)
    }

    private fun requestLegacyRoute(date: LocalDate) {
        val token = Prefs.routeToken(this)
        val address = MobileTrack.origin(Prefs.routeUrl(this))
        if (address == null || !MobileTrack.validToken(token)) {
            screen.route.remote(date,null,"可在设置中检查服务器连接")
            return
        }
        screen.route.remote(date,null,"正在读取电脑路线…")
        val call = MobileTrack.newCall(address,token,date)
        routeCall = call
        MobileTrack.fetch(call,date) { result ->
            uiHandler.post {
                if (routeCall === call && visible && !isDestroyed && screen.selected == 1) {
                    routeCall = null
                    screen.route.remote(date,result.day,result.message)
                }
            }
        }
    }

    override fun retain(enabled: Boolean) {
        worker.execute {
            QueueDb.get(this).setRouteHistoryEnabled(enabled)
            Prefs.mirrorRouteRetention(this,enabled)
            uiHandler.post {
                if (!enabled && !isDestroyed) screen.api.clearOfflineRoutes()
                refreshUi()
            }
        }
    }

    override fun clearHistory() {
        AlertDialog.Builder(this).setTitle("清空本机轨迹？")
            .setMessage("将删除本机采集的最近 7 天轨迹和下载的路线、含位置的时间轴副本。不会删除待上传或服务器上的数据。")
            .setNegativeButton("取消",null).setPositiveButton("清空") { _,_ ->
                worker.execute {
                    QueueDb.get(this).clearRouteHistory()
                    uiHandler.post {
                        if (!isDestroyed) screen.api.clearOfflineRoutes()
                        if (visible) {
                            toast("已清空本机轨迹")
                            refreshUi()
                        }
                    }
                }
            }.show()
    }

    override fun permission(index: Int) {
        when (index) {
            0 -> requestForegroundPermissions()
            1 -> requestBackgroundLocation()
            2 -> openUsageAccessSettings()
            3 -> requestIgnoreBatteryOptimizations()
            4 -> if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),101)
                else openAppDetails()
        }
    }

    override fun manageAssist() {
        val current = UsageAssistService.connected
        if (current != null) {
            AlertDialog.Builder(this).setTitle("关闭双开时长？")
                .setMessage("将停止补计微信和抖音，已记录的时间不变。Android 常规统计和定位不受影响。")
                .setNegativeButton("取消",null)
                .setPositiveButton("关闭服务") { _, _ -> current.disableSelf() }.show()
            return
        }
        AlertDialog.Builder(this).setTitle("开启双开时长")
            .setMessage("开启后，KnowMe 会在记录期间全天接收应用切换，补计主屏上微信和抖音的使用时间。系统会授予读取窗口的能力。计时只看应用包名、时间和窗口焦点，不查看聊天、不截图。\n\n合并后的应用名、包名和起止时间会按现有设置同步到电脑。只有点「读取小米今日统计」才会检查小米设置页面，最多 25 秒，读数仅存本机。\n\n请在无障碍设置中选择「KnowMe 知我 · 双开时长」。可随时暂停或关闭。")
            .setNegativeButton("暂不开启",null)
            .setPositiveButton("同意，去设置") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                catch (_: Exception) { toast("请手动在系统设置里打开「无障碍」") }
            }.show()
    }

    override fun readToday() {
        val service = UsageAssistService.connected ?: return manageAssist()
        fun open(action: String) = try {
            startActivity(Intent(action).setPackage(XiaomiPage.PACKAGE))
            true
        } catch (_: android.content.ActivityNotFoundException) { false }
          catch (_: SecurityException) { false }
        service.startRead()
        if (!open(XiaomiPage.ACTION) && !open("miui.action.usagestas.MAIN")) {
            service.cancelRead()
            toast("未找到小米统计页，本机可能不支持")
        }
    }

    override fun guide() {
        AlertDialog.Builder(this)
            .setTitle("小米澎湃 OS 后台运行")
            .setMessage("1. 打开应用详情，将省电策略设为「无限制」。\n\n2. 在应用设置里允许后台自启动。\n\n3. 打开最近任务，长按 KnowMe 并锁定卡片。")
            .setPositiveButton("打开应用详情") { _,_ -> openAppDetails() }
            .setNegativeButton("知道了", null).show()
    }

    private fun requestForegroundPermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(perms.toTypedArray(), 101)
    }

    private fun requestBackgroundLocation() {
        if (!CollectorService.hasLocationPermission(this)) {
            Toast.makeText(this, "请先开启精确定位，再选择始终允许", Toast.LENGTH_SHORT).show()
            requestForegroundPermissions()
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            toast("在定位权限里选择「始终允许」")
            openAppDetails()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 102)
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
        if (CollectorService.hasLocationPermission(this) && !CollectorService.isRunning) {
            if (starting) toggle()
            else if (Prefs.isTrackingEnabled(this)) CollectorService.startSafely(this)
        }
        starting = false
        refreshUi()
    }

}
