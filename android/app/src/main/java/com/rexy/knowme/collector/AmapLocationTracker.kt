package com.rexy.knowme.collector

import android.app.Notification
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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

    enum class Mode { MOVING, MOVING_FAST, IDLE_CHECK, STATIONARY_SLEEP, PAUSED }

    companion object {
        private const val TAG = "KnowMeLocation"
        private const val INTERVAL_MOVING_MS = 20_000L
        private const val INTERVAL_FAST_VEHICLE_MS = 8_000L
        private const val INTERVAL_IDLE_CHECK_MS = 60_000L
        private const val DWELL_TO_SLEEP_MS = 5 * 60_000L
        private const val HEARTBEAT_INTERVAL_MS = 30 * 60_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var client: AMapLocationClient? = null
    private var currentMode: Mode = Mode.MOVING

    private var anchorLat = 0.0
    private var anchorLon = 0.0
    private var hasAnchor = false
    private var stillSinceMs = 0L
    private var stillCount = 0
    private var fastVehicleCount = 0

    private var lastSavedLat = 0.0
    private var lastSavedLon = 0.0
    private var lastSavedPoi = ""
    private var lastSavedMs = 0L
    private var lastTrustedFixMs = 0L

    private val sensorManager = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sigMotionSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    private var motionArmed = false

    private val connManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var wifiCallbackRegistered = false

    private val sigMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            motionArmed = false
            mainHandler.post {
                if (currentMode == Mode.STATIONARY_SLEEP && !Prefs.isCurrentlyPaused(ctx)) {
                    Log.i(TAG, "Significant motion detected -> waking AMap location")
                    wakeToMoving("significant_motion")
                }
            }
        }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            mainHandler.post {
                if (currentMode == Mode.STATIONARY_SLEEP && !Prefs.isCurrentlyPaused(ctx)) {
                    Log.i(TAG, "Wi-Fi lost -> waking AMap location")
                    wakeToMoving("wifi_disconnected")
                }
            }
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            emitStatusHeartbeat(
                when {
                    Prefs.isCurrentlyPaused(ctx) -> "paused"
                    currentMode == Mode.STATIONARY_SLEEP -> "stationary_sleep"
                    else -> currentMode.name.lowercase()
                }
            )
            // Fallback periodic location probe if phone hardware has no TYPE_SIGNIFICANT_MOTION sensor
            if (currentMode == Mode.STATIONARY_SLEEP && sigMotionSensor == null && !Prefs.isCurrentlyPaused(ctx)) {
                wakeToMoving("fallback_periodic_probe")
            } else {
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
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
        registerWifiWatcher()
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)

        if (Prefs.isCurrentlyPaused(ctx)) {
            enterPaused()
        } else {
            applyMode(Mode.MOVING)
        }
    }

    fun stop() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        disarmMotionSensor()
        unregisterWifiWatcher()
        try {
            client?.disableBackgroundLocation(false)
            client?.stopLocation()
            client?.onDestroy()
        } catch (_: Exception) {
        }
        client = null
    }

    fun refreshPauseState() {
        if (Prefs.isCurrentlyPaused(ctx)) {
            enterPaused()
        } else if (currentMode == Mode.PAUSED) {
            wakeToMoving("resumed_from_pause")
        }
    }

    private fun enterPaused() {
        currentMode = Mode.PAUSED
        disarmMotionSensor()
        try {
            client?.stopLocation()
        } catch (_: Exception) {
        }
        Prefs.recordFixSummary(ctx, Prefs.getLastFixMs(ctx), "已手动暂停采集", "paused")
        emitStatusHeartbeat("paused")
        onStateChanged()
    }

    private fun wakeToMoving(reason: String) {
        stillCount = 0
        stillSinceMs = 0L
        fastVehicleCount = 0
        disarmMotionSensor()
        applyMode(Mode.MOVING)
        emitStatusHeartbeat("moving_wake:$reason")
        onStateChanged()
    }

    private fun applyMode(target: Mode) {
        currentMode = target
        val c = client ?: return
        if (target == Mode.STATIONARY_SLEEP) {
            c.stopLocation()
            armMotionSensor()
            Prefs.recordFixSummary(ctx, Prefs.getLastFixMs(ctx), Prefs.getLastFixDesc(ctx), "stationary_sleep")
            emitStatusHeartbeat("stationary_sleep")
            onStateChanged()
            return
        }

        val intervalMs = when (target) {
            Mode.MOVING_FAST -> INTERVAL_FAST_VEHICLE_MS
            Mode.MOVING -> INTERVAL_MOVING_MS
            Mode.IDLE_CHECK -> INTERVAL_IDLE_CHECK_MS
            else -> INTERVAL_MOVING_MS
        }

        val opt = AMapLocationClientOption().apply {
            locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
            interval = intervalMs
            isNeedAddress = true
            isLocationCacheEnable = false
            isMockEnable = false
            httpTimeOut = 15_000L
        }
        c.setLocationOption(opt)
        c.startLocation()
        Prefs.recordFixSummary(ctx, Prefs.getLastFixMs(ctx), Prefs.getLastFixDesc(ctx), target.name.lowercase())
    }

    override fun onLocationChanged(loc: AMapLocation?) {
        if (loc == null) return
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
                currentMode.name.lowercase()
            )
            onStateChanged()
            return
        }

        val lat = loc.latitude
        val lon = loc.longitude
        if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) return

        val nowMs = if (loc.time > 946684800000L) loc.time else System.currentTimeMillis()
        val acc = loc.accuracy
        val locType = loc.locationType // 1=GPS, 5=Wi-Fi, 6=Cell
        val trusted = loc.trustedLevel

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
        val hasSpd = loc.hasSpeed()
        val spd = if (hasSpd) loc.speed else 0f

        // Evaluate motion state machine
        val distFromAnchor = if (hasAnchor) distanceMeters(anchorLat, anchorLon, lat, lon) else 999f
        if (!hasAnchor || distFromAnchor >= 28f || (hasSpd && spd >= 0.9f)) {
            anchorLat = lat
            anchorLon = lon
            hasAnchor = true
            stillCount = 0
            stillSinceMs = 0L

            if (hasSpd && spd > 5.5f) {
                fastVehicleCount++
                if (fastVehicleCount >= 2 && currentMode != Mode.MOVING_FAST) {
                    applyMode(Mode.MOVING_FAST)
                }
            } else {
                fastVehicleCount = 0
                if (currentMode == Mode.IDLE_CHECK || currentMode == Mode.MOVING_FAST) {
                    applyMode(Mode.MOVING)
                }
            }
        } else {
            stillCount++
            if (stillSinceMs == 0L) stillSinceMs = nowMs
            val stillDuration = nowMs - stillSinceMs
            if (stillDuration >= DWELL_TO_SLEEP_MS && currentMode != Mode.STATIONARY_SLEEP) {
                // Save one final clean indoor anchor point before going to sleep
                enqueueFix(loc, nowMs, coordSys, poi, aoi, floor, addr)
                applyMode(Mode.STATIONARY_SLEEP)
                return
            } else if (stillCount >= 3 && currentMode == Mode.MOVING) {
                applyMode(Mode.IDLE_CHECK)
            }
        }

        // Deduplicate stationary spam: persist if moved >= 15m, POI changed, or >= 60s elapsed
        val movedSinceSave = if (lastSavedMs > 0) distanceMeters(lastSavedLat, lastSavedLon, lat, lon) else 999f
        val poiChanged = poi.isNotEmpty() && poi != lastSavedPoi
        if (movedSinceSave >= 15f || poiChanged || (nowMs - lastSavedMs) >= 60_000L) {
            enqueueFix(loc, nowMs, coordSys, poi, aoi, floor, addr)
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

        lastSavedLat = loc.latitude
        lastSavedLon = loc.longitude
        if (poi.isNotEmpty()) lastSavedPoi = poi
        lastSavedMs = tsMs

        val label = when {
            poi.isNotEmpty() -> poi
            aoi.isNotEmpty() -> aoi
            addr.isNotEmpty() -> addr.takeLast(14)
            else -> String.format("%.4f, %.4f", loc.latitude, loc.longitude)
        }
        Prefs.recordFixSummary(ctx, tsMs, "$label (±${loc.accuracy.toInt()}m)", currentMode.name.lowercase())
        onStateChanged()
    }

    fun emitStatusHeartbeat(stateName: String) {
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

    private fun armMotionSensor() {
        if (!motionArmed && sigMotionSensor != null) {
            motionArmed = sensorManager?.requestTriggerSensor(sigMotionListener, sigMotionSensor) == true
        }
    }

    private fun disarmMotionSensor() {
        if (motionArmed && sigMotionSensor != null) {
            try {
                sensorManager?.cancelTriggerSensor(sigMotionListener, sigMotionSensor)
            } catch (_: Exception) {
            }
            motionArmed = false
        }
    }

    private fun registerWifiWatcher() {
        if (wifiCallbackRegistered) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connManager?.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterWifiWatcher() {
        if (!wifiCallbackRegistered) return
        try {
            connManager?.unregisterNetworkCallback(wifiCallback)
        } catch (_: Exception) {
        }
        wifiCallbackRegistered = false
    }

    private fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val res = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, res)
        return res[0]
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
