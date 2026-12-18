package com.rexy.knowme.watch;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Application;
import android.app.NotificationManager;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorManager;
import android.os.Looper;
import android.os.SystemClock;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlarmManager.ScheduledAlarm;
import org.robolectric.shadows.ShadowSensor;
import org.robolectric.shadows.ShadowSensorManager;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Collections;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class GuardianAlarmTest {
    private Application app;
    private ShadowAlarmManager alarms;
    private ShadowSensorManager sensors;
    private int minute;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.BODY_SENSORS);
        alarms = shadowOf(app.getSystemService(AlarmManager.class));
        minute = NightWindow.minuteOfDay(ZonedDateTime.now());
    }

    @Test public void changingTimeReplacesOneAlarmAndTurningOffCancelsIt() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        WatchStore.setNight(app, (minute + 10) % 1440, true);
        assertEquals(ShadowAlarmManager.WINDOW_HEURISTIC, alarms.peekNextScheduledAlarm().getWindowLengthMs());
        int setting = (minute + 40) % 1440;
        WatchStore.setNight(app, setting, true);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        new NightAlarm().onReceive(app, new Intent(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED));
        GuardianService.stopGuardian(app);
        assertEquals(1, alarms.getScheduledAlarms().size());
        ScheduledAlarm scheduled = alarms.peekNextScheduledAlarm();
        assertEquals(AlarmManager.RTC_WAKEUP, scheduled.getType());
        assertTrue(scheduled.isAllowWhileIdle());
        assertEquals(ShadowAlarmManager.WINDOW_EXACT, scheduled.getWindowLengthMs());
        assertEquals(NightWindow.nextAlarm(ZonedDateTime.now(), setting).toInstant().toEpochMilli(),
            scheduled.getTriggerAtMs());
        WatchStore.setNight(app, setting, false);
        new NightAlarm().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertTrue(alarms.getScheduledAlarms().isEmpty());
    }

    @Test public void quietPeriodKeepsHeartRateSamplingAndReschedulesNextWindow() {
        WatchStore.setGuardianEnabled(app, true);
        WatchStore.setGuardInterval(app, 7, false);
        WatchStore.setQuietPeriods(app, Collections.singletonList(
            new QuietPeriod(minute, (minute + 3) % 1440, true)));
        sensors = shadowOf(app.getSystemService(SensorManager.class));
        Sensor heart = addSensor(Sensor.TYPE_HEART_RATE);
        Sensor wrist = addSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
        Sensor motion = addSensor(Sensor.TYPE_ACCELEROMETER);
        ServiceController<GuardianService> service = Robolectric.buildService(GuardianService.class).create();
        try {
            service.startCommand(0, 1);
            assertTrue(GuardianService.alive);
            sampleWindow(wrist, motion, heart);
            assertEquals(120, WatchStore.lastBpm(app));
            assertEquals(0, WatchStore.todayPushCount(app));
            assertNull(shadowOf(app.getSystemService(NotificationManager.class))
                .getNotification(CardNotifier.NOTIFY_ID));
            ScheduledAlarm next = alarms.peekNextScheduledAlarm();
            assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, next.getType());
            long delay = next.getTriggerAtMs() - SystemClock.elapsedRealtime();
            assertTrue(Math.abs(delay - 7 * 60_000L) < 100);
            WatchStore.setQuietPeriods(app, Collections.emptyList());
            GuardianService.onPeriodicAlarm(app);
            assertEquals(0, WatchStore.todayPushCount(app));
            sampleWindow(wrist, motion, heart);
            assertEquals(1, WatchStore.todayPushCount(app));
            assertNotNull(shadowOf(app.getSystemService(NotificationManager.class))
                .getNotification(CardNotifier.NOTIFY_ID));
        } finally {
            service.destroy();
        }
    }

    private Sensor addSensor(int type) {
        Sensor sensor = ShadowSensor.newInstance(type);
        sensors.addSensor(sensor);
        return sensor;
    }

    private void sampleWindow(Sensor wrist, Sensor motion, Sensor heart) {
        sample(wrist, 1);
        for (int i = 0; i < 3; i++) sample(motion, 0, 0, 9.8f);
        sample(heart, 120);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
    }

    private void sample(Sensor sensor, float... values) {
        SystemClock.sleep(5);
        SensorEvent event = ShadowSensorManager.createSensorEvent(values.length);
        event.sensor = sensor;
        event.timestamp = SystemClock.elapsedRealtimeNanos();
        event.accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH;
        System.arraycopy(values, 0, event.values, 0, values.length);
        sensors.sendSensorEventToListeners(event, sensor);
    }
}
