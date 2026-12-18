package com.rexy.knowme.watchtest;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.*;
import android.os.SystemClock;
import android.util.Log;
import java.util.*;

/** A short foreground check. No sensor samples or waveforms leave the callback. */
final class LiveProbe implements SensorEventListener {
    private static final class Check {
        final String label;
        String state = "未发现";
        int events, finite, nonzero;
        Check(String label) { this.label = label; }

        String statusText() {
            if (events == 0) return state;
            if (finite == 0) return "无效样本";
            return nonzero == 0 ? "仅零值" : "有回传";
        }
    }

    private final SensorManager manager;
    private final Map<String, Check> checks = new LinkedHashMap<>();
    private final long started = SystemClock.elapsedRealtimeNanos();
    private boolean stopped;

    LiveProbe(Activity activity) {
        manager = activity.getSystemService(SensorManager.class);
        checks.put(Sensor.STRING_TYPE_HEART_RATE, new Check("心率"));
        checks.put(Sensor.STRING_TYPE_STEP_COUNTER, new Check("累计步数"));
        checks.put(Sensor.STRING_TYPE_STEP_DETECTOR, new Check("迈步事件"));
        checks.put(Sensor.STRING_TYPE_LOW_LATENCY_OFFBODY_DETECT, new Check("离腕检测"));
        checks.put("com.xiaomi.sensor.skin_temperature", new Check("皮温信号"));
        checks.put("com.xiaomi.sensor.ecg", new Check("心电信号"));
        checks.put("com.xiaomi.sensor.ppg.green", new Check("绿光脉搏"));
        checks.put("com.xiaomi.sensor.ppg.red", new Check("红光脉搏"));
        checks.put("com.xiaomi.sensor.ppg.infrared", new Check("红外脉搏"));
        checks.put("com.xiaomi.sensor.ppg.AMB", new Check("环境光通道"));
        checks.put("com.xiaomi.sensor.ppg.green_alter", new Check("备用绿光"));
        checks.put("com.xiaomi.sensor.ppg.ir_fixed", new Check("固定红外"));
        checks.put(Sensor.STRING_TYPE_ACCELEROMETER, new Check("加速度"));
        checks.put(Sensor.STRING_TYPE_GYROSCOPE, new Check("角速度"));

        if (manager == null) {
            for (Check check : checks.values()) check.state = "不可用";
            Log.i("KnowMeProbe", "live unavailable: no SensorManager");
            return;
        }

        boolean body = activity.checkSelfPermission(Manifest.permission.BODY_SENSORS)
            == PackageManager.PERMISSION_GRANTED;
        boolean motion = activity.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
            == PackageManager.PERMISSION_GRANTED;
        List<Sensor> sensors = manager.getSensorList(Sensor.TYPE_ALL);

        Set<String> extraTypes = new LinkedHashSet<>();
        for (Sensor sensor : sensors) {
            String type = sensor.getStringType();
            if (type != null && !type.isEmpty() && !checks.containsKey(type)) {
                extraTypes.add(type);
            }
        }
        Log.i("KnowMeProbe", "sensors total=" + sensors.size() + " extra=" + extraTypes);

        for (Map.Entry<String, Check> item : checks.entrySet()) {
            String key = item.getKey();
            Check check = item.getValue();
            if ((!body && (key.startsWith("com.xiaomi.") || key.equals(Sensor.STRING_TYPE_HEART_RATE)))
                    || (!motion && key.startsWith("android.sensor.step_"))) {
                check.state = "未授权";
                continue;
            }
            for (Sensor sensor : sensors) {
                if (!key.equals(sensor.getStringType())) continue;
                try {
                    if (manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
                        check.state = "未回传";
                        break;
                    }
                    check.state = "注册失败";
                } catch (SecurityException ex) {
                    check.state = "权限受限";
                } catch (RuntimeException ex) {
                    check.state = "不可用";
                }
            }
        }
        Log.i("KnowMeProbe", "live started checks=" + checks.size()
            + " body=" + body + " motion=" + motion);
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (stopped || e == null || e.sensor == null) return;
        String key = e.sensor.getStringType();
        Check c = checks.get(key);
        if (c == null) return;
        boolean allowInitialOnChange = !Sensor.STRING_TYPE_HEART_RATE.equals(key)
            && e.sensor.getReportingMode() == Sensor.REPORTING_MODE_ON_CHANGE;
        if (!allowInitialOnChange && e.timestamp < started) return;
        c.events++;
        if (e.values == null || e.values.length == 0 || !Float.isFinite(e.values[0])) return;
        float first = e.values[0];
        if (key.equals(Sensor.STRING_TYPE_HEART_RATE) && (first <= 0 || e.accuracy <= 0)) return;
        if (key.equals(Sensor.STRING_TYPE_STEP_COUNTER) && (first < 0 || first != Math.floor(first))) return;
        if (key.equals(Sensor.STRING_TYPE_STEP_DETECTOR) && first != 1f) return;
        c.finite++;
        if (first != 0f) c.nonzero++;
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    int receivedCount() {
        int count = 0;
        for (Check c : checks.values()) {
            if (c.events > 0) count++;
        }
        return count;
    }

    int totalCount() {
        return checks.size();
    }

    String snapshot() {
        StringBuilder ui = new StringBuilder();
        for (Check c : checks.values()) {
            ui.append(c.label).append("  ").append(c.statusText()).append('\n');
        }
        return ui.toString().trim();
    }

    String stop() {
        if (!stopped) {
            stopped = true;
            if (manager != null) {
                try {
                    manager.unregisterListener(this);
                } catch (RuntimeException ignored) {}
            }
            StringBuilder log = new StringBuilder("live: ");
            for (Check c : checks.values()) {
                log.append(c.label).append('=').append(c.statusText())
                    .append('(').append(c.events).append('/').append(c.finite)
                    .append('/').append(c.nonzero).append(") ");
            }
            Log.i("KnowMeProbe", log.toString().trim());
        }
        return snapshot();
    }
}
