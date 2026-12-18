package com.rexy.knowme.watchtest;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Bounded periodic wakeup + short-window sensor probe using a single lightweight health FGS.
 * Between sampling windows, all sensors are unregistered and no wake lock is held.
 * Stores ONLY technical telemetry (wakeup drift, battery %, sensor event counts, on/off body).
 * Never stores, displays, or transmits any health numeric values (e.g. BPM).
 */
final class CycleProbe {
    static final String TAG = "KnowMeCycle";
    static final String EXTRA_ROUND = "round";
    static final String EXTRA_SCHEDULED = "scheduled_elapsed";
    private static final String PREFS = "knowme_cycle_test";
    private static final int ALARM_REQ = 3001;
    private static final int SAMPLE_SECONDS = 20;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static ActiveWindow activeWindow;

    static void start(Context context, int intervalMinutes, int totalRounds, boolean popupOnLast) {
        Context app = context.getApplicationContext();
        stop(app, null);

        String fgsStart = "fgs_on";
        try {
            Intent svc = new Intent(app, CycleService.class).setAction(CycleService.ACTION_HOLD);
            app.startForegroundService(svc);
        } catch (RuntimeException e) {
            fgsStart = "fgs_err:" + e.getClass().getSimpleName();
            Log.w(TAG, "foreground start failed: " + e.getClass().getSimpleName());
        }

        int startBatt = batteryLevel(app);
        String alarmKind = canExact(app) ? "exact" : "inexact";
        SharedPreferences sp = prefs(app);
        sp.edit()
            .putBoolean("running", true)
            .putInt("interval_min", intervalMinutes)
            .putInt("total_rounds", totalRounds)
            .putInt("completed", 0)
            .putBoolean("popup_last", popupOnLast)
            .putInt("start_batt", startBatt)
            .putLong("start_wall", System.currentTimeMillis())
            .putString("status", "运行中 · 等待第 1/" + totalRounds + " 轮（每 " + intervalMinutes + " 分钟）")
            .putString("log", "开始 " + clockNow() + " · 电量 " + startBatt + "% · 闹钟=" + alarmKind + " · " + fgsStart)
            .apply();

        scheduleNext(app, 1, intervalMinutes);
        Log.i(TAG, "started intervalMin=" + intervalMinutes + " rounds=" + totalRounds
            + " batt=" + startBatt + "% alarm=" + alarmKind + " " + fgsStart);
    }

    static void stop(Context context, String reason) {
        Context app = context.getApplicationContext();
        cancelAlarm(app);
        if (activeWindow != null) {
            activeWindow.abort();
            activeWindow = null;
        }
        try {
            app.stopService(new Intent(app, CycleService.class));
        } catch (RuntimeException ignored) {}

        SharedPreferences sp = prefs(app);
        if (reason != null) {
            int endBatt = batteryLevel(app);
            String prev = sp.getString("log", "");
            String line = "结束 " + clockNow() + " · " + reason + " · 电量 " + endBatt + "%";
            sp.edit()
                .putBoolean("running", false)
                .putString("status", reason + "（电量 " + endBatt + "%）")
                .putString("log", prev.isEmpty() ? line : prev + "\n" + line)
                .apply();
            Log.i(TAG, "stopped reason=" + reason + " batt=" + endBatt + "%");
        } else {
            sp.edit().putBoolean("running", false).apply();
        }
    }

    static void onAlarmFired(Context context, int round, long scheduledElapsed) {
        Context app = context.getApplicationContext();
        SharedPreferences sp = prefs(app);
        if (!sp.getBoolean("running", false)) {
            Log.i(TAG, "ignoring stale alarm round=" + round);
            return;
        }

        long nowElapsed = SystemClock.elapsedRealtime();
        long driftSec = scheduledElapsed > 0 ? Math.round((nowElapsed - scheduledElapsed) / 1000.0) : 0;
        PowerManager pm = app.getSystemService(PowerManager.class);
        boolean interactive = pm != null && pm.isInteractive();
        int batt = batteryLevel(app);
        String svcState = CycleService.alive ? "svc_alive" : "svc_gone";

        Log.i(TAG, "alarm fired round=" + round + " drift=" + driftSec + "s interactive="
            + interactive + " batt=" + batt + "% " + svcState);

        if (activeWindow != null) {
            activeWindow.abort();
        }
        activeWindow = new ActiveWindow(app, round, driftSec, interactive, batt, svcState);
        activeWindow.begin();
    }

    private static void scheduleNext(Context app, int nextRound, int intervalMinutes) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        long triggerAt = SystemClock.elapsedRealtime() + intervalMinutes * 60_000L;
        PendingIntent pi = alarmPendingIntent(app, nextRound, triggerAt);
        try {
            if (canExact(app)) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
            Log.i(TAG, "scheduled round=" + nextRound + " in " + intervalMinutes
                + "m exact=" + canExact(app));
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            Log.w(TAG, "exact alarm fallback to inexact round=" + nextRound);
        }
    }

    private static void cancelAlarm(Context app) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        PendingIntent pi = PendingIntent.getBroadcast(
            app, ALARM_REQ, new Intent(app, CycleReceiver.class),
            PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi != null) {
            am.cancel(pi);
            pi.cancel();
        }
    }

    private static PendingIntent alarmPendingIntent(Context app, int round, long scheduledElapsed) {
        Intent intent = new Intent(app, CycleReceiver.class)
            .putExtra(EXTRA_ROUND, round)
            .putExtra(EXTRA_SCHEDULED, scheduledElapsed);
        return PendingIntent.getBroadcast(
            app, ALARM_REQ, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static boolean canExact(Context context) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = context.getSystemService(AlarmManager.class);
        return am != null && am.canScheduleExactAlarms();
    }

    static int batteryLevel(Context context) {
        BatteryManager bm = context.getSystemService(BatteryManager.class);
        if (bm == null) return -1;
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
    }

    static boolean isRunning(Context context) {
        return prefs(context).getBoolean("running", false);
    }

    static String statusText(Context context) {
        return prefs(context).getString("status", "未启动（请选择下方快测或长测）");
    }

    static String logText(Context context) {
        return prefs(context).getString("log", "暂无周期唤醒记录");
    }

    static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String clockNow() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    private static final class ActiveWindow implements SensorEventListener {
        private final Context app;
        private final int round;
        private final long driftSec;
        private final boolean interactive;
        private final int batt;
        private final String svcState;
        private final long startNanos = SystemClock.elapsedRealtimeNanos();
        private SensorManager sensors;
        private PowerManager.WakeLock wakeLock;
        private boolean finished;

        private int hrEvents, hrValid;
        private String offbody = "未知";
        private int accelCount;
        private float minMag = Float.MAX_VALUE, maxMag = 0f;

        private final Runnable endTask = this::complete;

        ActiveWindow(Context app, int round, long driftSec, boolean interactive,
                     int batt, String svcState) {
            this.app = app;
            this.round = round;
            this.driftSec = driftSec;
            this.interactive = interactive;
            this.batt = batt;
            this.svcState = svcState;
        }

        void begin() {
            PowerManager pm = app.getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:CycleSample");
                wakeLock.acquire((SAMPLE_SECONDS + 8) * 1000L);
            }
            sensors = app.getSystemService(SensorManager.class);
            if (sensors != null) {
                Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true);
                if (hr == null) hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
                if (hr != null) {
                    try {
                        sensors.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL);
                    } catch (RuntimeException ignored) {}
                }
                Sensor ob = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
                if (ob != null) {
                    try {
                        sensors.registerListener(this, ob, SensorManager.SENSOR_DELAY_NORMAL);
                    } catch (RuntimeException ignored) {}
                }
                Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (acc != null) {
                    try {
                        sensors.registerListener(this, acc, SensorManager.SENSOR_DELAY_NORMAL);
                    } catch (RuntimeException ignored) {}
                }
            }
            MAIN.postDelayed(endTask, SAMPLE_SECONDS * 1000L);
        }

        @Override public void onSensorChanged(SensorEvent e) {
            if (finished || e == null || e.sensor == null || e.values == null || e.values.length == 0) return;
            int type = e.sensor.getType();
            if (type == Sensor.TYPE_HEART_RATE) {
                if (e.timestamp < startNanos) return;
                hrEvents++;
                if (e.accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE
                        && Float.isFinite(e.values[0]) && e.values[0] > 0) {
                    hrValid++;
                }
            } else if (type == Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) {
                offbody = e.values[0] != 0f ? "在腕" : "离腕";
            } else if (type == Sensor.TYPE_ACCELEROMETER && e.values.length >= 3) {
                float mag = (float) Math.sqrt(
                    e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
                if (Float.isFinite(mag)) {
                    accelCount++;
                    if (mag < minMag) minMag = mag;
                    if (mag > maxMag) maxMag = mag;
                }
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        void abort() {
            if (finished) return;
            finished = true;
            MAIN.removeCallbacks(endTask);
            cleanup();
        }

        private void complete() {
            if (finished) return;
            finished = true;
            cleanup();
            activeWindow = null;

            String motion = accelCount == 0 ? "无" : ((maxMag - minMag) > 2.0f ? "活动" : "静止");
            SharedPreferences sp = prefs(app);
            int total = sp.getInt("total_rounds", 1);
            int intervalMin = sp.getInt("interval_min", 2);
            boolean popupLast = sp.getBoolean("popup_last", false);
            int startBatt = sp.getInt("start_batt", batt);
            int endBatt = batteryLevel(app);

            boolean popped = false;
            if (round >= total && popupLast && !"离腕".equals(offbody)) {
                popped = CardTestActivity.postCardNotification(
                    app,
                    "知我 · 周期唤醒闭环",
                    "息屏后台刚读到你的心跳，\n一切平稳如常，\n继续安心忙吧。",
                    "cycle_round_" + round
                );
            }

            String line = "#" + round + " " + clockNow()
                + " 偏" + (driftSec >= 0 ? "+" : "") + driftSec + "s"
                + " " + (interactive ? "亮屏" : "息屏")
                + " 电" + endBatt + "%"
                + " " + svcState
                + " 心率" + hrValid + "/" + hrEvents
                + " " + offbody + "/" + motion
                + (popped ? " 已弹卡" : "");

            String prev = sp.getString("log", "");
            boolean more = round < total && sp.getBoolean("running", false);
            String nextStatus;
            if (more) {
                nextStatus = "运行中 · 已完成 " + round + "/" + total + " 轮（电量 " + endBatt + "%）";
            } else {
                int drop = (startBatt >= 0 && endBatt >= 0) ? (startBatt - endBatt) : 0;
                nextStatus = "测试完成 " + round + "/" + total + " 轮 · 掉电 " + drop + "%（"
                    + startBatt + "%→" + endBatt + "%）";
            }

            sp.edit()
                .putInt("completed", round)
                .putBoolean("running", more)
                .putString("status", nextStatus)
                .putString("log", prev.isEmpty() ? line : prev + "\n" + line)
                .apply();

            Log.i(TAG, "roundDone " + line);

            if (more) {
                scheduleNext(app, round + 1, intervalMin);
            } else {
                cancelAlarm(app);
                try {
                    app.stopService(new Intent(app, CycleService.class));
                } catch (RuntimeException ignored) {}
            }
        }

        private void cleanup() {
            if (sensors != null) {
                try {
                    sensors.unregisterListener(this);
                } catch (RuntimeException ignored) {}
                sensors = null;
            }
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) wakeLock.release();
                } catch (RuntimeException ignored) {}
                wakeLock = null;
            }
        }
    }
}
