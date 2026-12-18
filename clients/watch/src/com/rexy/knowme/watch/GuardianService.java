package com.rexy.knowme.watch;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;

/**
 * Single lightweight foreground health guardian service.
 * - Balanced/Saver mode: zero sensors and zero WakeLock between 20s periodic AlarmManager windows.
 * - Sensitive mode: continuous wake-up heart-rate listener for rapid emotion spike detection.
 */
public final class GuardianService extends Service {
    private static final String TAG = CardNotifier.TAG;
    private static final String CHANNEL = "knowme_guardian";
    private static final int NOTE_ID = 4001;
    private static final int ALARM_REQ = 4002;
    private static final int SAMPLE_SECONDS = 20;

    static volatile boolean alive;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static GuardianService instance;

    private WindowSampler activeSampler;
    private ContinuousMonitor continuousMonitor;
    private boolean prevWindowActive;
    private int prevWindowBpm;

    static void startGuardian(Context ctx) {
        Context app = ctx.getApplicationContext();
        WatchStore.setGuardianEnabled(app, true);
        try {
            app.startForegroundService(new Intent(app, GuardianService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "startGuardian blocked: " + e.getClass().getSimpleName());
        }
    }

    static void stopGuardian(Context ctx) {
        Context app = ctx.getApplicationContext();
        WatchStore.setGuardianEnabled(app, false);
        cancelAlarm(app);
        try {
            app.stopService(new Intent(app, GuardianService.class));
        } catch (RuntimeException ignored) {}
    }

    static void restartIfRunning(Context ctx) {
        if (alive && WatchStore.isGuardianEnabled(ctx)) {
            startGuardian(ctx);
        }
    }

    static void onPeriodicAlarm(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!WatchStore.isGuardianEnabled(app)) return;
        if (instance != null && alive) {
            instance.runSingleWindow();
        } else {
            Log.w(TAG, "periodic alarm arrived while service inactive");
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "知我后台守护", NotificationManager.IMPORTANCE_LOW));
            }
            PendingIntent open = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
            String modeDesc = WatchStore.guardModeLabel(WatchStore.guardMode(this));
            Notification note = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_knowme_watch)
                .setContentTitle("知我 · 守护中")
                .setContentText(modeDesc + " · 阈值 > " + WatchStore.hrThreshold(this) + " bpm")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            } else {
                startForeground(NOTE_ID, note);
            }
            alive = true;
            configureMode();
        } catch (RuntimeException e) {
            alive = false;
            Log.w(TAG, "GuardianService start error: " + e.getClass().getSimpleName());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void configureMode() {
        stopSamplingAll();
        String mode = WatchStore.guardMode(this);
        Log.i(TAG, "GuardianService active mode=" + mode);
        if (WatchStore.MODE_SENSITIVE.equals(mode)) {
            cancelAlarm(this);
            continuousMonitor = new ContinuousMonitor(this);
            continuousMonitor.start();
        } else {
            runSingleWindow();
        }
    }

    private void runSingleWindow() {
        if (!WatchStore.isGuardianEnabled(this)) return;
        if (activeSampler != null) activeSampler.abort();
        activeSampler = new WindowSampler(this);
        activeSampler.begin();
    }

    private void evaluateWindowResult(int medianBpm, int sampleCount, String offbody, boolean activeMotion) {
        boolean onBody = !"离腕".equals(offbody);
        String motionLabel = !onBody ? "离腕 · 静默中" : (activeMotion ? "在腕 · 活动中" : "在腕 · 静坐平稳");
        if (onBody && medianBpm > 0) {
            if (!activeMotion && medianBpm >= WatchStore.hrThreshold(this)) {
                motionLabel = "在腕 · 静坐心率偏高";
            }
            WatchStore.saveLastCheck(this, medianBpm, motionLabel);
        } else {
            WatchStore.saveLastCheck(this, WatchStore.lastBpm(this), motionLabel);
        }

        Log.i(TAG, "window done samples=" + sampleCount + " onBody=" + onBody + " active=" + activeMotion);

        if (onBody) {
            PowerManager pm = getSystemService(PowerManager.class);
            boolean interactive = pm != null && pm.isInteractive();

            // 1) Resting heart-rate spike / anxiety detection
            if (WatchStore.anxietyEnabled(this) && !activeMotion
                    && medianBpm >= WatchStore.hrThreshold(this)
                    && WatchStore.canTrigger(this, "hr_spike")) {
                WatchStore.recordTrigger(this, "hr_spike");
                WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, WatchStore.THEME_DEEP_SEA);
                CardNotifier.showCard(
                    this,
                    WatchStore.THEME_DEEP_SEA,
                    medianBpm + " bpm · 坐着没动，心跳快了",
                    q.id,
                    q.text,
                    q.author,
                    medianBpm,
                    true,
                    true
                );
            }
            // 2) Late-night awake gentle reminder (only when active or interactive -> never wake sleeper!)
            else if (WatchStore.lateNightEnabled(this)
                    && isLateNightWindow(WatchStore.lateNightMinutes(this))
                    && (activeMotion || interactive)
                    && !WatchStore.hasLateNightFiredToday(this)
                    && WatchStore.canTrigger(this, "late_night")) {
                WatchStore.markLateNightFiredToday(this);
                WatchStore.recordTrigger(this, "late_night");
                WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, WatchStore.THEME_MIDNIGHT);
                Calendar cal = Calendar.getInstance();
                String hhmm = String.format(java.util.Locale.US, "%02d:%02d",
                    cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
                String kicker = medianBpm > 0
                    ? (hhmm + " · " + medianBpm + " bpm 还未入眠")
                    : (hhmm + " · 深夜还未入眠");
                CardNotifier.showCard(
                    this,
                    WatchStore.THEME_MIDNIGHT,
                    kicker,
                    q.id,
                    q.text,
                    q.author,
                    medianBpm,
                    false,
                    true
                );
            }
            // 3) Post-activity calm down
            else if (prevWindowActive && !activeMotion && medianBpm > 0
                    && medianBpm < WatchStore.hrThreshold(this)
                    && WatchStore.canTrigger(this, "sunset_rest")) {
                WatchStore.recordTrigger(this, "sunset_rest");
                WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, WatchStore.THEME_SUNSET);
                String kicker = prevWindowBpm > medianBpm + 8
                    ? (medianBpm + " bpm · 从 " + prevWindowBpm + " 安静下来")
                    : (medianBpm + " bpm · 刚刚静下来");
                CardNotifier.showCard(
                    this,
                    WatchStore.THEME_SUNSET,
                    kicker,
                    q.id,
                    q.text,
                    q.author,
                    medianBpm,
                    false,
                    true
                );
            }
        }
        prevWindowActive = activeMotion;
        if (medianBpm > 0) prevWindowBpm = medianBpm;

        // Schedule next low-power wakeup
        if (WatchStore.isGuardianEnabled(this)
                && !WatchStore.MODE_SENSITIVE.equals(WatchStore.guardMode(this))) {
            int intervalMin = WatchStore.guardIntervalMinutes(WatchStore.guardMode(this));
            scheduleNextAlarm(this, intervalMin);
        }
    }

    private static boolean isLateNightWindow(int startMinutes) {
        Calendar cal = Calendar.getInstance();
        int nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        int endMin = 4 * 60; // 04:00 AM cutoff
        if (startMinutes >= 12 * 60) {
            return nowMin >= startMinutes || nowMin <= endMin;
        }
        return nowMin >= startMinutes && nowMin <= endMin;
    }

    private static void scheduleNextAlarm(Context app, int intervalMinutes) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        long triggerAt = SystemClock.elapsedRealtime() + intervalMinutes * 60_000L;
        PendingIntent pi = PendingIntent.getBroadcast(
            app, ALARM_REQ, new Intent(app, GuardianReceiver.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        try {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
            }
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi);
        }
    }

    private static void cancelAlarm(Context app) {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        if (am == null) return;
        PendingIntent pi = PendingIntent.getBroadcast(
            app, ALARM_REQ, new Intent(app, GuardianReceiver.class),
            PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi != null) {
            am.cancel(pi);
            pi.cancel();
        }
    }

    private void stopSamplingAll() {
        if (activeSampler != null) {
            activeSampler.abort();
            activeSampler = null;
        }
        if (continuousMonitor != null) {
            continuousMonitor.stop();
            continuousMonitor = null;
        }
    }

    @Override public void onDestroy() {
        alive = false;
        instance = null;
        cancelAlarm(this);
        stopSamplingAll();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException ignored) {}
        Log.i(TAG, "GuardianService destroyed");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    /** 20-second low-power sampling window; releases all sensors and WakeLock immediately upon finish. */
    private final class WindowSampler implements SensorEventListener {
        private final Context app;
        private final long startNanos = SystemClock.elapsedRealtimeNanos();
        private final List<Integer> hrSamples = new ArrayList<>();
        private SensorManager sensors;
        private PowerManager.WakeLock wakeLock;
        private String offbody = "未知";
        private float minMag = Float.MAX_VALUE, maxMag = 0f;
        private int accCount;
        private boolean done;
        private final Runnable finishTask = this::finish;

        WindowSampler(Context app) { this.app = app; }

        void begin() {
            PowerManager pm = app.getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:GuardianWindow");
                wakeLock.acquire((SAMPLE_SECONDS + 8) * 1000L);
            }
            sensors = app.getSystemService(SensorManager.class);
            if (sensors != null) {
                Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true);
                if (hr == null) hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
                if (hr != null) tryRegister(hr);
                Sensor ob = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
                if (ob != null) tryRegister(ob);
                Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (acc != null) tryRegister(acc);
            }
            MAIN.postDelayed(finishTask, SAMPLE_SECONDS * 1000L);
        }

        private void tryRegister(Sensor s) {
            try {
                sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
            } catch (RuntimeException ignored) {}
        }

        @Override public void onSensorChanged(SensorEvent e) {
            if (done || e == null || e.sensor == null || e.values == null || e.values.length == 0) return;
            int type = e.sensor.getType();
            if (type == Sensor.TYPE_HEART_RATE) {
                if (e.timestamp < startNanos) return;
                if (e.accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE
                        && Float.isFinite(e.values[0]) && e.values[0] > 30f && e.values[0] < 220f) {
                    hrSamples.add(Math.round(e.values[0]));
                }
            } else if (type == Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) {
                offbody = e.values[0] != 0f ? "在腕" : "离腕";
            } else if (type == Sensor.TYPE_ACCELEROMETER && e.values.length >= 3) {
                float mag = (float) Math.sqrt(
                    e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
                if (Float.isFinite(mag)) {
                    accCount++;
                    if (mag < minMag) minMag = mag;
                    if (mag > maxMag) maxMag = mag;
                }
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        void abort() {
            if (done) return;
            done = true;
            MAIN.removeCallbacks(finishTask);
            cleanup();
        }

        private void finish() {
            if (done) return;
            done = true;
            cleanup();
            activeSampler = null;

            int median = 0;
            if (!hrSamples.isEmpty()) {
                Collections.sort(hrSamples);
                median = hrSamples.get(hrSamples.size() / 2);
            }
            boolean activeMotion = accCount > 0 && (maxMag - minMag) > 2.2f;
            evaluateWindowResult(median, hrSamples.size(), offbody, activeMotion);
        }

        private void cleanup() {
            if (sensors != null) {
                try { sensors.unregisterListener(this); } catch (RuntimeException ignored) {}
                sensors = null;
            }
            if (wakeLock != null) {
                try { if (wakeLock.isHeld()) wakeLock.release(); } catch (RuntimeException ignored) {}
                wakeLock = null;
            }
        }
    }

    /** Continuous wake-up HR monitor for "Sensitive" mode (seconds-level spike detection). */
    private final class ContinuousMonitor implements SensorEventListener {
        private final Context app;
        private SensorManager sensors;
        private boolean onBody = true;
        private int consecutiveHigh;
        private long lastMotionSpikeMs;

        ContinuousMonitor(Context app) { this.app = app; }

        void start() {
            sensors = app.getSystemService(SensorManager.class);
            if (sensors == null) return;
            Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true);
            if (hr == null) hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
            if (hr != null) tryReg(hr);
            Sensor ob = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
            if (ob != null) tryReg(ob);
            Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc != null) tryReg(acc);
        }

        private void tryReg(Sensor s) {
            try {
                sensors.registerListener(this, s, SensorManager.SENSOR_DELAY_NORMAL);
            } catch (RuntimeException ignored) {}
        }

        void stop() {
            if (sensors != null) {
                try { sensors.unregisterListener(this); } catch (RuntimeException ignored) {}
                sensors = null;
            }
        }

        @Override public void onSensorChanged(SensorEvent e) {
            if (e == null || e.sensor == null || e.values == null || e.values.length == 0) return;
            int type = e.sensor.getType();
            if (type == Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) {
                onBody = e.values[0] != 0f;
                if (!onBody) {
                    consecutiveHigh = 0;
                    WatchStore.saveLastCheck(app, WatchStore.lastBpm(app), "离腕 · 静默中");
                }
            } else if (type == Sensor.TYPE_ACCELEROMETER && e.values.length >= 3) {
                float mag = (float) Math.sqrt(
                    e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
                if (Math.abs(mag - 9.8f) > 2.4f) {
                    lastMotionSpikeMs = SystemClock.elapsedRealtime();
                }
            } else if (type == Sensor.TYPE_HEART_RATE) {
                if (!onBody || e.accuracy <= SensorManager.SENSOR_STATUS_UNRELIABLE) return;
                if (!Float.isFinite(e.values[0]) || e.values[0] <= 30f || e.values[0] >= 220f) return;
                int bpm = Math.round(e.values[0]);
                boolean recentlyMoving = (SystemClock.elapsedRealtime() - lastMotionSpikeMs) < 12_000L;
                int threshold = WatchStore.hrThreshold(app);
                WatchStore.saveLastCheck(app, bpm, recentlyMoving ? "在腕 · 活动中" : "在腕 · 敏锐守护");
                if (!recentlyMoving && bpm >= threshold && WatchStore.anxietyEnabled(app)) {
                    consecutiveHigh++;
                    if (consecutiveHigh >= 3 && WatchStore.canTrigger(app, "hr_spike")) {
                        consecutiveHigh = 0;
                        WatchStore.recordTrigger(app, "hr_spike");
                        WatchStore.Quote q = WatchStore.pickQuoteForTheme(app, WatchStore.THEME_DEEP_SEA);
                        CardNotifier.showCard(
                            app,
                            WatchStore.THEME_DEEP_SEA,
                            bpm + " bpm · 坐着没动，心跳快了",
                            q.id,
                            q.text,
                            q.author,
                            bpm,
                            true,
                            true
                        );
                    }
                } else {
                    consecutiveHigh = 0;
                }
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    }
}
