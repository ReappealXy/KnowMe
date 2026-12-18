package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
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
                    ViewGroup row = (ViewGroup) field(style.get(), "swatchRow");
                    assertTrue(row.getChildAt(i).performClick());
                    assertEquals(choices[i], WatchStore.preferredTheme(style.get()));
                    checkPage(style.get(), expected);
                }
                settings.resume();
                checkPage(settings.get(), expected);
                assertEquals(WatchPalette.forTheme(expected).accent,
                    ((TextView) field(settings.get(), "hrNumberView")).getCurrentTextColor());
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
}
