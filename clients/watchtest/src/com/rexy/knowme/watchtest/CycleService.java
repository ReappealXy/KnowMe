package com.rexy.knowme.watchtest;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Lightweight bounded health foreground service.
 * Holds zero sensors and zero wake locks between periodic 20-second sampling windows,
 * and stops itself automatically when all rounds complete.
 */
public final class CycleService extends Service {
    static final String ACTION_HOLD = "com.rexy.knowme.watchtest.CYCLE_HOLD";
    private static final String CHANNEL = "cycle_probe";
    private static final int NOTE_ID = 3002;
    static volatile boolean alive;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "周期唤醒抽检", NotificationManager.IMPORTANCE_LOW));
            }
            PendingIntent open = PendingIntent.getActivity(
                this, 0, new Intent(this, CycleActivity.class), PendingIntent.FLAG_IMMUTABLE);
            Notification note = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("知我 · 周期唤醒测试")
                .setContentText("间歇休眠中，仅抽检 20 秒，结束后自动关闭")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
            } else {
                startForeground(NOTE_ID, note);
            }
            alive = true;
            Log.i(CycleProbe.TAG, "CycleService foreground active");
        } catch (RuntimeException e) {
            alive = false;
            Log.w(CycleProbe.TAG, "CycleService startForeground error: " + e.getClass().getSimpleName());
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        alive = false;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException ignored) {}
        Log.i(CycleProbe.TAG, "CycleService destroyed");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
