package com.rexy.knowme

import com.rexy.knowme.collector.UsageEventsTracker

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val FILE = "knowme_prefs"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var serverUrl: String = ""
        private set

    fun getServerUrl(ctx: Context): String {
        val saved = sp(ctx).getString("server_url", null)
        return (if (!saved.isNullOrBlank()) saved else BuildConfig.DEFAULT_SERVER_URL).trim().trimEnd('/')
    }

    fun setServerUrl(ctx: Context, url: String) {
        sp(ctx).edit().putString("server_url", url.trim().trimEnd('/')).apply()
    }

    fun getWriteToken(ctx: Context): String {
        return sp(ctx).getString("write_token", "").orEmpty().trim()
    }

    fun setWriteToken(ctx: Context, token: String) {
        sp(ctx).edit().putString("write_token", token.trim()).apply()
    }

    // Bind a grant to its original server. Editing the uploader must never redirect it.
    fun routeUrl(ctx: Context): String =
        sp(ctx).getString("route_url", null) ?: getServerUrl(ctx)

    fun routeToken(ctx: Context): String = sp(ctx).getString("route_token", null).orEmpty()

    fun saveRoute(ctx: Context, url: String, token: String) {
        sp(ctx).edit().putString("route_url", url).putString("route_token", token).apply()
    }

    fun forgetRoute(ctx: Context) {
        sp(ctx).edit().remove("route_url").remove("route_token").apply()
    }

    fun isTrackingEnabled(ctx: Context): Boolean =
        sp(ctx).getBoolean("tracking_enabled", true)

    fun setTrackingEnabled(ctx: Context, enabled: Boolean) {
        if (enabled != isTrackingEnabled(ctx)) UsageEventsTracker.recordTracking(ctx, enabled)
        sp(ctx).edit().putBoolean("tracking_enabled", enabled).apply()
    }

    fun getPausedUntilMs(ctx: Context): Long =
        sp(ctx).getLong("paused_until_ms", 0L)

    fun setPausedUntilMs(ctx: Context, untilMs: Long) {
        if (untilMs != getPausedUntilMs(ctx)) UsageEventsTracker.recordPause(ctx, untilMs)
        sp(ctx).edit().putLong("paused_until_ms", untilMs).apply()
    }

    fun isCurrentlyPaused(ctx: Context): Boolean {
        val until = getPausedUntilMs(ctx)
        return until > System.currentTimeMillis()
    }

    fun isPrivacyAgreed(ctx: Context): Boolean =
        sp(ctx).getBoolean("amap_privacy_agreed", true)

    fun setPrivacyAgreed(ctx: Context, agreed: Boolean) {
        sp(ctx).edit().putBoolean("amap_privacy_agreed", agreed).apply()
    }

    // Loading street tiles is a separate choice from collecting location fixes.
    fun mapEnabled(ctx: Context) = sp(ctx).getBoolean("street_map_enabled", false)

    fun setMapEnabled(ctx: Context, enabled: Boolean) {
        sp(ctx).edit().putBoolean("street_map_enabled", enabled).apply()
    }

    fun recordFixSummary(ctx: Context, tsMs: Long, desc: String, mode: String) {
        sp(ctx).edit()
            .putLong("last_fix_ms", tsMs)
            .putString("last_fix_desc", desc)
            .putString("motion_mode", mode)
            .apply()
    }

    fun getLastFixMs(ctx: Context): Long = sp(ctx).getLong("last_fix_ms", 0L)
    fun getLastFixDesc(ctx: Context): String = sp(ctx).getString("last_fix_desc", "等待首次定位") ?: "等待首次定位"
    fun getMotionMode(ctx: Context): String = sp(ctx).getString("motion_mode", "initializing") ?: "initializing"

    fun recordSyncResult(ctx: Context, ok: Boolean, msg: String) {
        val ed = sp(ctx).edit().putString("last_sync_msg", msg)
        if (ok) ed.putLong("last_sync_ok_ms", System.currentTimeMillis())
        ed.apply()
    }

    fun getLastSyncOkMs(ctx: Context): Long = sp(ctx).getLong("last_sync_ok_ms", 0L)
    fun getLastSyncMsg(ctx: Context): String = sp(ctx).getString("last_sync_msg", "尚未同步") ?: "尚未同步"
}
