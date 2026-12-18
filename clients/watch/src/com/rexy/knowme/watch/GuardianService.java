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

import com.rexy.knowme.watch.GuardianRules.Motion;
import com.rexy.knowme.watch.GuardianRules.Scene;
import com.rexy.knowme.watch.GuardianRules.Wear;

import java.util.ArrayList;
import java.util.Calendar;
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

    private final GuardianRules rules = new GuardianRules();
    private Sampler sampler;

    static void startGuardian(Context ctx) {
        Context app = ctx.getApplicationContext();
        WatchStore.setGuardianEnabled(app, true);
        try {
            if (!CardNotifier.canPost(app)
                    || app.startForegroundService(new Intent(app, GuardianService.class)) == null) {
                stopGuardian(app);
            }
        } catch (RuntimeException e) {
            stopGuardian(app);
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
            if (!WatchStore.MODE_SENSITIVE.equals(WatchStore.guardMode(app)) && instance.sampler == null) {
                instance.startSampling(false);
            }
        } else {
            WatchStore.setGuardianEnabled(app, false);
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
                .setContentText(modeDesc + " · 阈值 ≥ " + WatchStore.hrThreshold(this) + " bpm")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            } else {
                startForeground(NOTE_ID, note);
            }
            alive = true;
            cancelAlarm(this);
            stopSamplingAll();
            WatchStore.saveLastCheck(this, 0, "等待首次采样");
            startSampling(WatchStore.MODE_SENSITIVE.equals(WatchStore.guardMode(this)));
        } catch (RuntimeException e) {
            WatchStore.setGuardianEnabled(this, false);
            alive = false;
            Log.w(TAG, "GuardianService start error: " + e.getClass().getSimpleName());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startSampling(boolean continuous) {
        try {
            if (WatchStore.isGuardianEnabled(this) && CardNotifier.canPost(this)) {
                sampler = new Sampler(continuous);
                if (sampler.begin()) return;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "sensor startup failed: " + e.getClass().getSimpleName());
        }
        blocked();
    }

    private void blocked() {
        alive = false;
        WatchStore.setGuardianEnabled(this, false);
        stopSamplingAll();
        cancelAlarm(this);
        stopSelf();
    }

    private void evaluate(Wear wear, Motion motion, int bpm, boolean continuous) {
        if (!alive || !WatchStore.isGuardianEnabled(this)) return;
        if (!CardNotifier.canPost(this)) {
            blocked();
            return;
        }
        int threshold = WatchStore.hrThreshold(this);
        String label;
        if (wear == Wear.OFF) label = "离腕 · 静默中";
        else if (wear != Wear.ON) label = "佩戴状态未知";
        else if (bpm <= 0) label = "在腕 · 等待心率";
        else if (motion == Motion.UNKNOWN) label = "在腕 · 动静未知";
        else if (motion == Motion.ACTIVE) label = "在腕 · 活动中";
        else label = bpm >= threshold ? "在腕 · 静坐心率偏高" : "在腕 · 静坐平稳";
        WatchStore.saveLastCheck(this, wear == Wear.ON ? bpm : 0, label);

        Calendar now = Calendar.getInstance();
        int minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
        boolean night = NightWindow.contains(WatchStore.lateNightMinutes(this), minutes);
        PowerManager pm = getSystemService(PowerManager.class);
        boolean interactive = pm != null && pm.isInteractive();
        boolean nightDue = night && interactive && WatchStore.lateNightEnabled(this)
            && !WatchStore.hasLateNightFiredToday(this) && WatchStore.canTrigger(this, "late_night");
        int previous = rules.previousActiveBpm();
        Scene scene = rules.evaluate(wear, motion, bpm, threshold, continuous, night, interactive,
            nightDue, WatchStore.anxietyEnabled(this));
        String key, theme, kicker;
        switch (scene) {
            case NIGHT:
                key = "late_night";
                theme = WatchStore.THEME_MIDNIGHT;
                kicker = WatchStore.formatMinutes(minutes)
                    + (bpm > 0 ? " · " + bpm + " bpm" : "") + " · 夜深了";
                break;
            case SPIKE:
                key = "hr_spike";
                theme = WatchStore.THEME_DEEP_SEA;
                kicker = bpm + " bpm · 坐着没动，心跳快了";
                break;
            case RECOVERY:
                key = "sunset_rest";
                theme = WatchStore.THEME_SUNSET;
                kicker = bpm + " bpm · 从 " + previous + " 安静下来";
                break;
            default: return;
        }
        if (!WatchStore.canTrigger(this, key)) return;
        WatchStore.Quote q = WatchStore.peekQuoteForTheme(this, theme);
        if (CardNotifier.showCard(this, theme, kicker, q.id, q.text, q.author, bpm,
                scene == Scene.SPIKE, true)) {
            WatchStore.recordTrigger(this, key, theme);
        }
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
        if (sampler != null) sampler.stop();
        rules.reset();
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

    /** A finite window releases everything after 20 s. Continuous mode uses sensor callbacks. */
    private final class Sampler implements SensorEventListener {
        private final boolean continuous;
        private final SensorManager sensors = getSystemService(SensorManager.class);
        private final List<Integer> heartRates = new ArrayList<>();
        private final Runnable timeout = this::onTimeout;
        private PowerManager.WakeLock wakeLock;
        private Wear wear = Wear.UNKNOWN;
        private long validFrom = SystemClock.elapsedRealtimeNanos();
        private long lastHeart, lastAccel, lastMovement;
        private float minMag = Float.MAX_VALUE, maxMag;
        private int accCount;

        Sampler(boolean continuous) { this.continuous = continuous; }

        boolean begin() {
            if (sensors == null) return false;
            if (!continuous) {
                PowerManager pm = getSystemService(PowerManager.class);
                if (pm == null) return false;
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:GuardianWindow");
                wakeLock.acquire((SAMPLE_SECONDS + 8) * 1000L);
            }
            Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true);
            if (hr == null) hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
            Sensor wrist = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, true);
            if (wrist == null) wrist = sensors.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
            if (!register(hr) || !register(wrist)
                    || !register(sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))) return false;
            MAIN.postDelayed(timeout, SAMPLE_SECONDS * 1000L);
            return true;
        }

        private boolean register(Sensor sensor) {
            return sensor != null && sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL);
        }

        @Override public void onSensorChanged(SensorEvent e) {
            if (sampler != this || e.values.length == 0) return;
            float value = e.values[0];
            int type = e.sensor.getType();
            if (type == Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) {
                wear = value == 1f ? Wear.ON : value == 0f ? Wear.OFF : Wear.UNKNOWN;
                if (wear != Wear.ON) {
                    rules.reset();
                    validFrom = SystemClock.elapsedRealtimeNanos();
                    heartRates.clear();
                    lastMovement = lastAccel = 0;
                    minMag = Float.MAX_VALUE;
                    maxMag = accCount = 0;
                    WatchStore.saveLastCheck(GuardianService.this, 0,
                        wear == Wear.OFF ? "离腕 · 静默中" : "佩戴状态未知");
                }
                return;
            }
            if (wear == Wear.OFF || e.timestamp < validFrom) return;
            if (type == Sensor.TYPE_ACCELEROMETER && e.values.length >= 3 && e.timestamp > lastAccel) {
                float mag = (float) Math.sqrt(value * value
                    + e.values[1] * e.values[1] + e.values[2] * e.values[2]);
                if (!Float.isFinite(mag)) return;
                if (continuous && e.timestamp - lastAccel > 2_000_000_000L) accCount = 0;
                lastAccel = e.timestamp;
                accCount++;
                minMag = Math.min(minMag, mag);
                maxMag = Math.max(maxMag, mag);
                if (Math.abs(mag - 9.8f) > 2.4f) lastMovement = e.timestamp;
            } else if (type == Sensor.TYPE_HEART_RATE && e.timestamp > lastHeart) {
                lastHeart = e.timestamp;
                if (e.accuracy <= SensorManager.SENSOR_STATUS_UNRELIABLE
                        || !Float.isFinite(value) || value <= 30f || value >= 220f) {
                    if (continuous) rules.reset();
                    return;
                }
                int bpm = Math.round(value);
                if (continuous) {
                    MAIN.removeCallbacks(timeout);
                    MAIN.postDelayed(timeout, SAMPLE_SECONDS * 1000L);
                    long now = SystemClock.elapsedRealtimeNanos();
                    boolean moving = lastMovement > 0 && now - lastMovement < 12_000_000_000L;
                    int count = now - lastAccel > 2_000_000_000L ? 0 : accCount;
                    evaluate(wear, GuardianRules.motion(count, moving), bpm, true);
                } else {
                    heartRates.add(bpm);
                }
            }
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

        private void onTimeout() {
            if (sampler != this) return;
            if (continuous) {
                // No fresh heart-rate event. A night reminder can still be due.
                MAIN.postDelayed(timeout, SAMPLE_SECONDS * 1000L);
                evaluate(wear, Motion.UNKNOWN, 0, true);
                return;
            }
            stop();
            Motion motion = GuardianRules.motion(accCount, maxMag - minMag > 2.2f);
            Log.i(TAG, "window done samples=" + heartRates.size() + " wear=" + wear + " motion=" + motion);
            evaluate(wear, motion, GuardianRules.median(heartRates), false);
            if (alive && WatchStore.isGuardianEnabled(GuardianService.this)) {
                String mode = WatchStore.guardMode(GuardianService.this);
                scheduleNextAlarm(GuardianService.this, WatchStore.guardIntervalMinutes(mode));
            }
        }

        void stop() {
            MAIN.removeCallbacks(timeout);
            sampler = null;
            if (sensors != null) sensors.unregisterListener(this);
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
    }
}
