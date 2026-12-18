package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class WatchThemeTest {
    private static Object field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static void checkPage(Activity page, String expected) throws Exception {
        assertEquals(expected, field(field(page, "backdrop"), "theme"));
        assertSame(WatchPalette.forTheme(expected), field(page, "palette"));
    }

    private static <T extends Activity> ActivityController<T> create(Class<T> type, Intent intent) {
        ActivityController<T> controller = Robolectric.buildActivity(type, intent);
        controller.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen);
        return controller.create().start().resume();
    }

    private static View layoutPreview(StyleActivity page) {
        View root = ((ViewGroup) page.findViewById(android.R.id.content)).getChildAt(0);
        int exact = View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY);
        root.measure(exact, exact);
        root.layout(0, 0, 480, 480);
        return root;
    }

    private static void swipe(View root, int fromX, int toX, int y) {
        int[] actions = {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP};
        for (int i = 0; i < actions.length; i++) {
            MotionEvent event = MotionEvent.obtain(0, i * 70, actions[i], fromX + i * (toX - fromX) / 2, y, 0);
            assertTrue(root.dispatchTouchEvent(event));
            event.recycle();
        }
    }

    @Test public void selectionSurvivesBackNavigationRefreshAndReopening() throws Exception {
        String[] choices = {WatchStore.THEME_AUTO, WatchStore.THEME_DEEP_SEA,
            WatchStore.THEME_MIDNIGHT, WatchStore.THEME_SUNSET, WatchStore.THEME_GOLD};
        try (ActivityController<MainActivity> home = create(MainActivity.class, null);
             ActivityController<SettingsActivity> settings = create(SettingsActivity.class, null)) {
            for (int i : new int[] {2, 3, 4, 1, 0}) {
                home.pause();
                settings.pause();
                String expected = i == 0 ? WatchStore.THEME_DEEP_SEA : choices[i];
                try (ActivityController<StyleActivity> style = create(StyleActivity.class, null)) {
                    String previous = WatchStore.preferredTheme(style.get());
                    ViewGroup row = (ViewGroup) field(style.get(), "swatchRow");
                    assertTrue(row.getChildAt(i).performClick());
                    assertEquals(previous, WatchStore.preferredTheme(style.get()));
                    checkPage(style.get(), expected);
                    assertTrue(((View) field(style.get(), "apply")).performClick());
                    assertEquals(choices[i], WatchStore.preferredTheme(style.get()));
                }
                settings.resume();
                checkPage(settings.get(), expected);
                home.resume();
                checkPage(home.get(), expected);
                WatchStore.saveLastCheck(home.get(), 82, "测试");
                ((Runnable) field(home.get(), "uiTicker")).run();
                checkPage(home.get(), expected);
                assertEquals("82", ((TextView) field(home.get(), "bpmValue")).getText().toString());
                assertEquals(WatchPalette.forTheme(expected).light, field(field(home.get(), "guardBtn"), "fillStart"));
                try (ActivityController<MainActivity> reopened = create(MainActivity.class, null);
                     ActivityController<QuotesActivity> quotes = create(QuotesActivity.class, null)) {
                    checkPage(reopened.get(), expected);
                    checkPage(quotes.get(), expected);
                }
                Intent oldCard = new Intent(RuntimeEnvironment.getApplication(), CardActivity.class)
                    .putExtra(CardActivity.EXTRA_SCENE, WatchStore.THEME_MIDNIGHT)
                    .putExtra(CardActivity.EXTRA_THEME, WatchStore.THEME_DEEP_SEA);
                try (ActivityController<CardActivity> card = create(CardActivity.class, oldCard)) {
                    checkPage(card.get(), i == 0 ? WatchStore.THEME_MIDNIGHT : expected);
                    assertEquals(WatchStore.THEME_MIDNIGHT, field(card.get(), "scene"));
                }
            }
        }
    }

    @Test public void swipeAndCrownChangeOnlyTheSampleUntilApplied() throws Exception {
        try (ActivityController<StyleActivity> style = create(StyleActivity.class, null)) {
            StyleActivity page = style.get();
            WatchStore.saveLastCheck(page, 85, "测试");
            swipe(layoutPreview(page), 302, 177, 190);
            assertEquals(1, field(page, "selected"));

            MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
            pointer.id = 0;
            MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
            coords.setAxisValue(MotionEvent.AXIS_SCROLL, -1f);
            MotionEvent turn = MotionEvent.obtain(200, 200, MotionEvent.ACTION_SCROLL, 1,
                new MotionEvent.PointerProperties[] {pointer}, new MotionEvent.PointerCoords[] {coords},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_ROTARY_ENCODER, 0);
            assertTrue(page.dispatchGenericMotionEvent(turn));
            turn.recycle();
            checkPage(page, WatchStore.THEME_MIDNIGHT);
            assertEquals(85, WatchStore.lastBpm(page));
            page.onBackPressed();
        }
        assertEquals(WatchStore.THEME_AUTO, WatchStore.preferredTheme(RuntimeEnvironment.getApplication()));
    }

    @Test public void swipeFromArrowOrApplyChangesDraftWithoutSaving() throws Exception {
        try (ActivityController<StyleActivity> style = create(StyleActivity.class, null)) {
            StyleActivity page = style.get();
            View root = layoutPreview(page);
            swipe(root, 92, 244, 189);
            checkPage(page, WatchStore.THEME_GOLD);
            swipe(root, 290, 190, 402);
            assertEquals(0, field(page, "selected"));
            assertFalse(page.isFinishing());
            assertEquals(WatchStore.THEME_AUTO, WatchStore.preferredTheme(page));
            assertFalse(WatchStore.isGuardianEnabled(page));
        }
    }

    @Test public void previewSurvivesRecreationWithoutApplying() throws Exception {
        for (boolean font : new boolean[] {false, true}) {
            Intent intent = new Intent(RuntimeEnvironment.getApplication(), StyleActivity.class)
                .putExtra("font", font);
            Bundle state = new Bundle();
            try (ActivityController<StyleActivity> style = create(StyleActivity.class, intent)) {
                assertTrue(((ViewGroup) field(style.get(), "swatchRow")).getChildAt(2).performClick());
                style.pause().stop().saveInstanceState(state);
            }
            try (ActivityController<StyleActivity> style = Robolectric.buildActivity(StyleActivity.class, intent)) {
                style.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen);
                style.create(state).start().resume();
                assertEquals(2, field(style.get(), "selected"));
                assertTrue(((ViewGroup) field(style.get(), "swatchRow")).getChildAt(2).isSelected());
                assertEquals(WatchStore.THEME_AUTO, WatchStore.preferredTheme(style.get()));
                assertEquals(WatchStore.FONT_SERIF, WatchStore.fontStyle(style.get()));
            }
        }
    }

    @Test public void fontDraftCanBeDiscardedOrAppliedIndependently() throws Exception {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), StyleActivity.class)
            .putExtra("font", true);
        WatchStore.setPreferredTheme(RuntimeEnvironment.getApplication(), WatchStore.THEME_SUNSET);
        for (boolean save : new boolean[] {false, true}) {
            try (ActivityController<StyleActivity> style = create(StyleActivity.class, intent)) {
                StyleActivity page = style.get();
                assertEquals(0, field(page, "selected"));
                ViewGroup row = (ViewGroup) field(page, "swatchRow");
                assertTrue(row.getChildAt(1).performClick());
                assertEquals(WatchStore.FONT_SERIF, WatchStore.fontStyle(page));
                assertEquals(WatchStore.resolveTypeface(WatchStore.FONT_ROUND, true),
                    ((TextView) field(page, "quote")).getTypeface());
                checkPage(page, WatchStore.THEME_SUNSET);
                if (save) assertTrue(((View) field(page, "apply")).performClick());
                else page.onBackPressed();
                assertEquals(save ? WatchStore.FONT_ROUND : WatchStore.FONT_SERIF, WatchStore.fontStyle(page));
                assertEquals(WatchStore.THEME_SUNSET, WatchStore.preferredTheme(page));
            }
        }
    }
}
