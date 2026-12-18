package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class SettingEditorTest {
    private ActivityController<SettingEditorActivity> edit(String key) {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), SettingEditorActivity.class)
            .putExtra("key", key);
        ActivityController<SettingEditorActivity> page = Robolectric.buildActivity(SettingEditorActivity.class, intent);
        page.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen);
        return page.create().start().resume();
    }

    private static <T> T field(Activity page, String name, Class<T> type) throws Exception {
        Field field = SettingEditorActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(page));
    }

    private static NumberWheel wheel(Activity page, String name) throws Exception {
        return field(page, name, NumberWheel.class);
    }

    private static void save(Activity page) throws Exception {
        assertTrue(field(page, "save", View.class).performClick());
        assertTrue(page.isFinishing());
    }

    @Test public void clockColumnRespondsToTapAndCrownButBackDiscards() throws Exception {
        try (ActivityController<SettingEditorActivity> controller = edit("night")) {
            Activity page = controller.get();
            NumberWheel left = wheel(page, "left");
            NumberWheel right = wheel(page, "right");
            left.stepBy(1);
            assertEquals(0, left.value());
            right.layout(0, 0, 136, 150);
            for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
                MotionEvent tap = MotionEvent.obtain(0, 12, action, 68f, 124f, 0);
                right.onTouchEvent(tap);
                tap.recycle();
            }
            assertEquals(31, right.value());
            assertTrue(right.isActive());
            assertFalse(left.isActive());
            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.setAxisValue(MotionEvent.AXIS_SCROLL, 1f);
            MotionEvent turn = MotionEvent.obtain(0, 30, MotionEvent.ACTION_SCROLL, 1,
                new MotionEvent.PointerProperties[] { new MotionEvent.PointerProperties() },
                new MotionEvent.PointerCoords[] { coords }, 0, 0, 1, 1, 0, 0,
                InputDevice.SOURCE_ROTARY_ENCODER, 0);
            assertTrue(page.dispatchGenericMotionEvent(turn));
            turn.recycle();
            assertEquals(32, right.value());
            assertEquals(0, left.value());
            page.finish();
            assertEquals(23 * 60 + 30, WatchStore.lateNightMinutes(page));
        }
        try (ActivityController<SettingEditorActivity> controller = edit("night")) {
            Activity page = controller.get();
            wheel(page, "left").setValue(0);
            wheel(page, "right").setValue(18);
            save(page);
            assertEquals(18, WatchStore.lateNightMinutes(page));
        }
    }

    @Test public void timeoutValidatesZeroAndSupportsManualDismissal() throws Exception {
        try (ActivityController<SettingEditorActivity> controller = edit("timeout")) {
            Activity page = controller.get();
            wheel(page, "right").setValue(0);
            assertFalse(field(page, "save", View.class).isEnabled());
            assertEquals(10, WatchStore.cardTimeoutSeconds(page));
            wheel(page, "left").setValue(1);
            wheel(page, "right").setValue(20);
            save(page);
            assertEquals(80, WatchStore.cardTimeoutSeconds(page));
        }
        try (ActivityController<SettingEditorActivity> controller = edit("timeout")) {
            Activity page = controller.get();
            assertEquals(20, wheel(page, "right").value());
            field(page, "toggle", WatchChrome.SpringSwitchView.class).setChecked(false, true);
            assertFalse(wheel(page, "right").isEnabled());
            assertEquals(80, WatchStore.cardTimeoutSeconds(page));
            save(page);
            assertEquals(0, WatchStore.cardTimeoutSeconds(page));
        }
    }

    @Test public void heartRateSettingsAreIndependent() throws Exception {
        try (ActivityController<SettingEditorActivity> controller = edit("limit")) {
            Activity page = controller.get();
            wheel(page, "left").setValue(9);
            save(page);
            assertEquals(9, WatchStore.dailyLimit(page));
            assertEquals(60, WatchStore.cooldownMinutes(page));
        }
        try (ActivityController<SettingEditorActivity> controller = edit("cooldown")) {
            Activity page = controller.get();
            wheel(page, "right").setValue(30);
            save(page);
            assertEquals(90, WatchStore.cooldownMinutes(page));
            assertEquals(9, WatchStore.dailyLimit(page));
        }
        try (ActivityController<SettingEditorActivity> controller = edit("threshold")) {
            Activity page = controller.get();
            wheel(page, "left").stepBy(1);
            save(page);
            assertEquals(101, WatchStore.hrThreshold(page));
        }
        try (ActivityController<SettingEditorActivity> controller = edit("interval")) {
            Activity page = controller.get();
            wheel(page, "left").setValue(7);
            field(page, "toggle", WatchChrome.SpringSwitchView.class).setChecked(true, true);
            save(page);
            assertEquals(WatchStore.MODE_SENSITIVE, WatchStore.guardMode(page));
            assertEquals(7, WatchStore.guardIntervalMinutes(page));
        }
    }

    @Test public void timeEditorsReturnOnlyADraftToTheQuietPeriod() throws Exception {
        for (String key : new String[] {"start", "end"}) {
            try (ActivityController<SettingEditorActivity> controller = edit(key)) {
                Activity page = controller.get();
                wheel(page, "left").setValue(22);
                wheel(page, "right").setValue(45);
                save(page);
                assertEquals(Activity.RESULT_OK, shadowOf(page).getResultCode());
                assertEquals(22 * 60 + 45, shadowOf(page).getResultIntent().getIntExtra("minutes", -1));
                assertTrue(WatchStore.quietPeriods(page).isEmpty());
            }
        }
    }
}
