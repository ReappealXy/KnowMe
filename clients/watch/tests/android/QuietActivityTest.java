package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowActivity.IntentForResult;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class QuietActivityTest {
    private ActivityController<QuietActivity> open(Intent intent) {
        ActivityController<QuietActivity> controller = Robolectric.buildActivity(QuietActivity.class, intent);
        controller.get().setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen);
        return controller.create().start().resume();
    }

    private static View find(View view, String text) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); ++i) {
                View row = find(group.getChildAt(i), text);
                if (row != null) return row;
            }
        }
        return null;
    }

    private static void click(QuietActivity page, String text) {
        View view = find(page.getWindow().getDecorView(), text);
        assertNotNull(text, view);
        if (!view.isClickable()) view = (View) view.getParent();
        assertTrue(text, view.performClick());
    }

    private static void setTime(QuietActivity page, boolean start, int minutes) {
        click(page, start ? "开始时间" : "结束时间");
        IntentForResult next = shadowOf(page).getNextStartedActivityForResult();
        assertEquals(SettingEditorActivity.class.getName(), next.intent.getComponent().getClassName());
        assertEquals(start ? "start" : "end", next.intent.getStringExtra("key"));
        page.onActivityResult(next.requestCode, Activity.RESULT_OK, new Intent().putExtra("minutes", minutes));
    }

    @Test public void newPeriodRequiresTwoDifferentTimesAndAnExplicitSave() {
        try (ActivityController<QuietActivity> list = open(null)) {
            click(list.get(), "＋ 添加时段");
            IntentForResult editor = shadowOf(list.get()).getNextStartedActivityForResult();
            try (ActivityController<QuietActivity> form = open(editor.intent)) {
                QuietActivity page = form.get();
                setTime(page, true, 1380);
                click(page, "保存设置");
                assertFalse(page.isFinishing());
                setTime(page, false, 1380);
                click(page, "保存设置");
                assertFalse(page.isFinishing());
                setTime(page, false, 420);
                assertNotNull(find(page.getWindow().getDecorView(), "此时段会暂停夜间提醒"));
                assertTrue(WatchStore.quietPeriods(page).isEmpty());
                click(page, "保存设置");
                assertEquals(Activity.RESULT_OK, shadowOf(page).getResultCode());
            }
            list.get().onActivityResult(editor.requestCode, Activity.RESULT_OK, null);
            assertNotNull(find(list.get().getWindow().getDecorView(), "23:00 — 次日 07:00"));
            QuietPeriod period = WatchStore.quietPeriods(list.get()).get(0);
            assertTrue(period.enabled && period.contains(0) && !period.contains(420));
        }
    }

    @Test public void returningDiscardsChangesAndSavedTogglesAndDeletesAffectOnePeriod() {
        WatchStore.setQuietPeriods(RuntimeEnvironment.getApplication(), Arrays.asList(
            new QuietPeriod(720, 840, true), new QuietPeriod(1380, 420, true)));
        try (ActivityController<QuietActivity> list = open(null)) {
            click(list.get(), "12:00 — 14:00");
            Intent intent = shadowOf(list.get()).getNextStartedActivityForResult().intent;
            try (ActivityController<QuietActivity> form = open(intent)) {
                click(form.get(), "开启免打扰");
                setTime(form.get(), true, 700);
                form.get().finish();
            }
            QuietPeriod original = WatchStore.quietPeriods(list.get()).get(0);
            assertTrue(original.enabled && original.start == 720);
            try (ActivityController<QuietActivity> form = open(intent)) {
                click(form.get(), "开启免打扰");
                click(form.get(), "保存设置");
            }
            List<QuietPeriod> periods = WatchStore.quietPeriods(list.get());
            assertFalse(periods.get(0).enabled);
            assertTrue(periods.get(1).enabled);
            try (ActivityController<QuietActivity> form = open(intent)) {
                click(form.get(), "删除时段");
                click(form.get(), "取消");
                assertEquals(2, WatchStore.quietPeriods(list.get()).size());
                click(form.get(), "删除时段");
                click(form.get(), "确认删除");
            }
            periods = WatchStore.quietPeriods(list.get());
            assertEquals(1, periods.size());
            assertEquals(1380, periods.get(0).start);
        }
    }
}
