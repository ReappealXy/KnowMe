package com.rexy.knowme.watch;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.time.ZonedDateTime;
import java.util.Collections;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class NightAlarmTest {
    private Application app;
    private NotificationManager notifications;
    private int minute;
    private long due;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        notifications = app.getSystemService(NotificationManager.class);
        ZonedDateTime now = ZonedDateTime.now().withSecond(0).withNano(0);
        due = now.toInstant().toEpochMilli();
        minute = NightWindow.minuteOfDay(now);
        WatchStore.setNight(app, minute, true);
    }

    @Test public void independentOfGuardianAndQuotaAndDeduplicated() {
        WatchStore.setGuardianEnabled(app, false);
        WatchStore.setDailyLimit(app, 1);
        WatchStore.recordTrigger(app, "hr_spike", WatchStore.THEME_DEEP_SEA);
        assertFalse(WatchStore.canTrigger(app, "sunset_rest"));
        NightAlarm.deliver(app, due, due + 50);
        Notification note = shadowOf(notifications).getNotification(CardNotifier.NOTIFY_ID);
        assertNotNull(note);
        assertNotNull(note.fullScreenIntent);
        assertEquals(1, WatchStore.todayPushCount(app));
        notifications.cancel(CardNotifier.NOTIFY_ID);
        NightAlarm.deliver(app, due, due + 500);
        assertNull(shadowOf(notifications).getNotification(CardNotifier.NOTIFY_ID));
        assertFalse(WatchStore.isGuardianEnabled(app));
    }

    @Test public void quietHoursSuppressAllAutomaticCardsButNotPreviewOrSampling() {
        WatchStore.setQuietPeriods(app, Collections.singletonList(
            new QuietPeriod(minute, (minute + 2) % 1440, true)));
        assertTrue(WatchStore.isQuiet(app));
        WatchStore.saveLastCheck(app, 85, "在腕");
        assertEquals(85, WatchStore.lastBpm(app));
        assertFalse(WatchStore.canTrigger(app, "hr_spike"));
        assertFalse(WatchStore.canTrigger(app, "sunset_rest"));
        NightAlarm.deliver(app, due, due);
        assertEquals(0, shadowOf(notifications).size());
        assertTrue(CardNotifier.preview(app, WatchStore.THEME_MIDNIGHT, false, false));
        assertEquals(85, WatchStore.lastBpm(app));
        WatchStore.setQuietPeriods(app, Collections.emptyList());
        NightAlarm.deliver(app, due, due + 120000);
        assertEquals(0, shadowOf(notifications).size());
        assertTrue(WatchStore.canTrigger(app, "hr_spike"));
    }

    @Test public void disabledAndRescheduledAlarmsCannotPost() {
        WatchStore.setNight(app, minute, false);
        NightAlarm.deliver(app, due, due);
        WatchStore.setNight(app, (minute + 10) % 1440, true);
        NightAlarm.deliver(app, due, due);
        assertEquals(0, shadowOf(notifications).size());
    }

    @Test public void upgradeDoesNotDoubleChargeLastNightsCard() {
        SharedPreferences old = app.getSharedPreferences("knowme_watch_v1", Context.MODE_PRIVATE);
        old.edit().putString("push_day", WatchStore.todayKey()).putInt("push_count", 3)
            .putLong("last_trigger_late_night", due).putString("guard_mode", "saver").apply();
        assertEquals(10, WatchStore.guardIntervalMinutes(app));
        assertEquals(2, WatchStore.todayPushCount(app));
        WatchStore.recordTrigger(app, "sunset_rest", WatchStore.THEME_SUNSET);
        assertEquals(3, WatchStore.todayPushCount(app));
    }
}
