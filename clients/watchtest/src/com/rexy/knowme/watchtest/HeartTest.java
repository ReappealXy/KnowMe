package com.rexy.knowme.watchtest;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.*;
import android.os.*;
import android.util.Log;

/** Single, bounded trial. All callbacks, including sensor events, run on the main thread. */
public final class HeartTest extends Service implements SensorEventListener {
    static final String TAG = "KnowMeTrial";
    static final int FOREGROUND_SECONDS = 20, TOTAL_SECONDS = 60;
    static boolean running, visible;
    static long start, hiddenSince;
    static int bpm, front, back, screenOff;
    static String status = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager power;
    private PowerManager.WakeLock cpu;
    private SensorManager sensors;
    private long lastSample;
    private int events;

    static int elapsed() {
        return (int) ((SystemClock.elapsedRealtime() - start) / 1000);
    }

    static void setVisible(boolean value) {
        visible = value;
        hiddenSince = value ? 0 : SystemClock.elapsedRealtimeNanos();
        if (running) Log.i(TAG, "visible=" + value + " t=" + elapsed());
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (running) return START_NOT_STICKY;
        start = SystemClock.elapsedRealtime();
        front = back = screenOff = bpm = events = 0;
        lastSample = 0;
        status = "";
        running = true;
        try {
            String channel = "trial";
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(channel, "心率测试", NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
            Notification note = new Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("知我 · 心率测试")
                .setContentText("60 秒内自动停止，点此返回").setContentIntent(open)
                .setOngoing(true).build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            } else {
                startForeground(1, note);
            }
            handler.postDelayed(() -> end("测试结束"), TOTAL_SECONDS * 1000L);
            power = getSystemService(PowerManager.class);
            cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:Trial");
            cpu.acquire(TOTAL_SECONDS * 1000L + 2000);
            sensors = getSystemService(SensorManager.class);
            Sensor hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE, true);
            if (hr == null) hr = sensors.getDefaultSensor(Sensor.TYPE_HEART_RATE);
            if (hr == null || !sensors.registerListener(this, hr, SensorManager.SENSOR_DELAY_NORMAL)) {
                end("传感器不可用");
            } else {
                Log.i(TAG, "registered wakeup=" + hr.isWakeUpSensor());
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "start blocked: " + e.getClass().getSimpleName());
            end("系统限制了测量");
        }
        return START_NOT_STICKY;
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (!running) return;
        if (elapsed() >= TOTAL_SECONDS) { end("测试结束"); return; }
        events++;
        if (events == 1) Log.i(TAG, "first event accuracy=" + e.accuracy);
        if (e.accuracy <= SensorManager.SENSOR_STATUS_UNRELIABLE || e.values.length == 0
                || !Float.isFinite(e.values[0]) || e.values[0] <= 0
                || e.timestamp < start * 1000000L || e.timestamp <= lastSample) return;
        lastSample = e.timestamp;
        bpm = Math.round(e.values[0]);
        // Exclude old measurements delivered in a batch after the UI goes away.
        if (visible) {
            if (++front == 1) Log.i(TAG, "fresh foreground sample t=" + elapsed());
        } else if (e.timestamp >= hiddenSince + 2_000_000_000L) {
            if (++back == 1) Log.i(TAG, "fresh background sample t=" + elapsed());
            if (!power.isInteractive() && ++screenOff == 1)
                Log.i(TAG, "background delivery while noninteractive t=" + elapsed());
        }
    }

    private void end(String message) {
        if (!running) return;
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (sensors != null) sensors.unregisterListener(this);
        if (cpu != null && cpu.isHeld()) cpu.release();
        bpm = 0;
        status = message;
        Log.i(TAG, "stopped t=" + elapsed() + " events=" + events + " foreground=" + front
            + " background=" + back + " noninteractive=" + screenOff);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override public void onDestroy() { end("测试已停止"); super.onDestroy(); }
    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    @Override public IBinder onBind(Intent intent) { return null; }
}
