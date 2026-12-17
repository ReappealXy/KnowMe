package com.rexy.knowme.collector

import android.app.Notification
import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.amap.api.location.AMapLocation
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener
import com.rexy.knowme.Prefs
import com.rexy.knowme.data.QueueDb
import com.rexy.knowme.util.BatteryHelper
import org.json.JSONObject
import java.util.Calendar

class AmapLocationTracker(
    private val ctx: Context,
    private val onStateChanged: () -> Unit
) : AMapLocationListener {

    // All motion states use continuous high-accuracy location. Older servers
    // interpret any "stationary" heartbeat as a gap due to power saving.
    private enum class Motion(val intervalMs: Long) {
        MOVING(20_000L), MOVING_FAST(8_000L), IDLE_PRECISE(30_000L)
    }

    companion object {
        private const val TAG = "KnowMeLocation"
        private const val HEARTBEAT_INTERVAL_MS = 30 * 60_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var client: AMapLocationClient? = null
    private var motion: Motion? = null
    private var anchor: Pair<Double, Double>? = null
    private var stillCount = 0
    private var fastVehicleCount = 0
    private var lastSavedMs = 0L
    private var lastTrustedFixMs = 0L

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (client == null) return
            emitStatusHeartbeat(if (Prefs.isCurrentlyPaused(ctx)) "paused" else motion?.name?.lowercase() ?: "paused")
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    fun start(notifId: Int, notification: Notification) {
        AMapLocationClient.updatePrivacyShow(ctx.applicationContext, true, true)
        AMapLocationClient.updatePrivacyAgree(ctx.applicationContext, Prefs.isPrivacyAgreed(ctx))

        if (client == null) {
            client = AMapLocationClient(ctx.applicationContext).apply {
                setLocationListener(this@AmapLocationTracker)
                enableBackgroundLocation(notifId, notification)
            }
        }
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)

        if (Prefs.isCurrentlyPaused(ctx)) {
            enterPaused()
        } else {
            applyMotion(Motion.MOVING)
        }
    }

    fun stop() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        val c = client ?: return
        client = null
        motion = null
        try {
            c.disableBackgroundLocation(false)
            c.stopLocation()
            c.onDestroy()
        } catch (_: Exception) {
        }
    }

    fun refreshPauseState() {
        // The periodic service tick runs on a worker. Serialize it with the
        // SDK callbacks so a queued resume cannot restart a stopped client.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { refreshPauseState() }
            return
        }
        if (client == null) return
        if (Prefs.isCurrentlyPaused(ctx)) {
            if (motion != null) enterPaused()
        } else if (motion == null) {
            applyMotion(Motion.MOVING)
            emitStatusHeartbeat("moving")
            onStateChanged()
        }
    }

    private fun enterPaused() {
        motion = null
        anchor = null
        stillCount = 0
        fastVehicleCount = 0
        try {
            client?.stopLocation()
        } catch (_: Exception) {
        }
        Prefs.recordFixSummary(ctx, Prefs.getLastFixMs(ctx), "已手动暂停采集", "paused")
        emitStatusHeartbeat("paused")
        onStateChanged()
    }

    private fun applyMotion(target: Motion) {
        val c = client ?: return
        if (motion == target) return
        motion = target
        val opt = AMapLocationClientOption().apply {
            locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
            isOnceLocation = false
            interval = target.intervalMs
            isNeedAddress = true
            isLocationCacheEnable = false
            isMockEnable = false
            httpTimeOut = 15_000L
        }
        c.setLocationOption(opt)
        c.startLocation()
        val description = if (Prefs.getMotionMode(ctx) == "paused") "等待恢复后的首次定位" else Prefs.getLastFixDesc(ctx)
        Prefs.recordFixSummary(ctx, Prefs.getLastFixMs(ctx), description, target.name.lowercase())
    }

    override fun onLocationChanged(loc: AMapLocation?) {
        if (loc == null || client == null || motion == null) return
        if (Prefs.isCurrentlyPaused(ctx)) {
            enterPaused()
            return
        }
        if (loc.errorCode != 0) {
            Log.w(TAG, "AMap error ${loc.errorCode}: ${loc.errorInfo}")
            Prefs.recordFixSummary(
                ctx,
                Prefs.getLastFixMs(ctx),
                "定位异常 (${loc.errorCode}: ${loc.errorInfo})",
                motion?.name?.lowercase() ?: "paused"
            )
            onStateChanged()
            return
        }

        val lat = loc.latitude
        val lon = loc.longitude
        if (loc.isFixLastLocation || lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) return

        val nowMs = if (loc.time > 946684800000L) loc.time else System.currentTimeMillis()
        // A new fix at identical coordinates still confirms a stay. Only
        // suppress repeated or out-of-order timestamps, not small movements.
        if (nowMs <= lastSavedMs) return
        val acc = loc.accuracy
        val locType = loc.locationType // 1=GPS, 5=Wi-Fi, 6=Cell

        // Drop coarse cell-tower fixes (>80m) when we recently had a trusted GPS or Wi-Fi fix
        if (locType == 6 && acc > 80f && (nowMs - lastTrustedFixMs) in 0..90_000L) {
            return
        }
        if (locType == 1 || locType == 5 || acc <= 25f) {
            lastTrustedFixMs = nowMs
        }

        val poi = loc.poiName?.trim().orEmpty()
        val aoi = loc.aoiName?.trim().orEmpty()
        val floor = loc.floor?.trim().orEmpty()
        val addr = loc.address?.trim().orEmpty()
        val coordSys = if (loc.coordType.equals("WGS84", ignoreCase = true)) "wgs84" else "gcj02"
        updateMotion(loc)
        enqueueFix(loc, nowMs, coordSys, poi, aoi, floor, addr)
    }

    private fun updateMotion(loc: AMapLocation) {
        val speed = if (loc.hasSpeed()) loc.speed else 0f
        val previous = anchor
        val distance = FloatArray(1)
        if (previous != null) {
            Location.distanceBetween(previous.first, previous.second, loc.latitude, loc.longitude, distance)
        }
        if (previous == null || distance[0] >= 28f || speed >= 0.9f) {
            anchor = loc.latitude to loc.longitude
            stillCount = 0
            fastVehicleCount = if (speed > 5.5f) fastVehicleCount + 1 else 0
            applyMotion(if (fastVehicleCount >= 2) Motion.MOVING_FAST else Motion.MOVING)
        } else {
            fastVehicleCount = 0
            stillCount++
            applyMotion(if (stillCount >= 3) Motion.IDLE_PRECISE else Motion.MOVING)
        }
    }

    private fun enqueueFix(
        loc: AMapLocation,
        tsMs: Long,
        coordSys: String,
        poi: String,
        aoi: String,
        floor: String,
        addr: String
    ) {
        val batt = BatteryHelper.read(ctx)
        val payload = JSONObject().apply {
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            put("coord_sys", coordSys)
            put("provider", "amap")
            if (loc.hasAccuracy()) put("acc_m", loc.accuracy.toDouble())
            if (loc.hasAltitude()) put("alt_m", loc.altitude)
            if (loc.hasSpeed()) put("speed_mps", loc.speed.toDouble())
            if (loc.hasBearing()) put("bearing_deg", loc.bearing.toDouble())
            put("loc_type", loc.locationType)
            put("trusted_level", loc.trustedLevel)
            if (poi.isNotEmpty()) put("poi_name", poi)
            if (aoi.isNotEmpty()) put("aoi_name", aoi)
            if (floor.isNotEmpty()) put("floor", floor)
            if (addr.isNotEmpty()) put("address", addr)
            if (batt.pct >= 0) put("batt_pct", batt.pct)
            put("charge_state", batt.chargeState)
        }

        val qdb = QueueDb.get(ctx)
        qdb.enqueueEvent("location.fix", tsMs, payload)
        qdb.incrementTodayFixCount(todayStartMs())

        lastSavedMs = tsMs

        val label = when {
            poi.isNotEmpty() -> poi
            aoi.isNotEmpty() -> aoi
            addr.isNotEmpty() -> addr.takeLast(14)
            else -> String.format("%.4f, %.4f", loc.latitude, loc.longitude)
        }
        Prefs.recordFixSummary(ctx, tsMs, "$label (±${loc.accuracy.toInt()}m)", motion?.name?.lowercase() ?: "paused")
        onStateChanged()
    }

    private fun emitStatusHeartbeat(stateName: String) {
        val qdb = QueueDb.get(ctx)
        val (qCount, _) = qdb.getQueueStats()
        val batt = BatteryHelper.read(ctx)
        val payload = JSONObject().apply {
            put("state", stateName)
            put("queue_depth", qCount)
            val lfm = Prefs.getLastFixMs(ctx)
            if (lfm > 0) put("last_fix_ms", lfm)
            if (batt.pct >= 0) put("batt_pct", batt.pct)
        }
        qdb.enqueueEvent("collector.status", System.currentTimeMillis(), payload)
    }

    private fun todayStartMs(): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }
}
