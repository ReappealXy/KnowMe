package com.rexy.knowme.watch;

import android.Manifest;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Looper;
import android.view.MotionEvent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.time.Duration;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class CardTimeoutTest {
    private ActivityController<CardActivity> open(int seconds) {
        Application app = RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        WatchStore.setCardTimeoutSeconds(app, seconds);
        Intent card = new Intent(app, CardActivity.class)
            .putExtra(CardActivity.EXTRA_QUOTE, "晚安")
            .putExtra(CardActivity.EXTRA_KICKER, "夜深了")
            .putExtra(CardActivity.EXTRA_FLOW, CardFlow.LIVE.name());
        ActivityController<CardActivity> page = Robolectric.buildActivity(CardActivity.class, card);
        page.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen);
        return page.create().start();
    }

    private void advance(int seconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    @Test public void onlyAnUntouchedVisibleCardBecomesUnread() {
        try (ActivityController<CardActivity> page = open(8)) {
            NotificationManager nm = page.get().getSystemService(NotificationManager.class);
            advance(10);
            assertEquals(0, shadowOf(nm).size());
            page.get().onWindowFocusChanged(true);
            advance(7);
            assertEquals(0, shadowOf(nm).size());
            advance(1);
            Notification n = shadowOf(nm).getNotification(CardNotifier.NOTIFY_ID);
            assertNotNull(n);
            assertNotNull(n.contentIntent);
            assertNull(n.fullScreenIntent);
            assertFalse(nm.getNotificationChannel(n.getChannelId()).shouldVibrate());
        }
    }

    @Test public void touchAndManualModePreventAutoClose() {
        for (int seconds : new int[] {8, 0}) {
            try (ActivityController<CardActivity> page = open(seconds)) {
                CardActivity card = page.get();
                card.onWindowFocusChanged(true);
                if (seconds > 0) {
                    MotionEvent down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 240, 140, 0);
                    card.dispatchTouchEvent(down);
                    down.recycle();
                }
                advance(20);
                assertFalse(card.isFinishing());
                assertEquals(0, shadowOf(card.getSystemService(NotificationManager.class)).size());
            }
        }
    }
}
