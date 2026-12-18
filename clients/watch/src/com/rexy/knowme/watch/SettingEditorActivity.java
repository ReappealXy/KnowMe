package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The wheels and switch hold a draft. Only the bottom button can commit it. */
public final class SettingEditorActivity extends Activity {
    private String key;
    private float scale;
    private WatchPalette palette;
    private AmbientBackdropView backdrop;
    private NumberWheel left, right, active;
    private WatchChrome.SpringSwitchView toggle;
    private WatchChrome.GlassButton save;
    private TextView hint;
    private LinearLayout wheels;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        key = getIntent().getStringExtra("key");
        if (key == null) {
            finish();
            return;
        }
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        palette = WatchStore.appPalette(this);
        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(palette.id, false, 64);
        root.addView(backdrop);

        String title;
        String switchLabel = null;
        boolean checked = false;
        switch (key) {
            case "threshold":
                title = "心率触发阈值";
                left = wheel(75, 140, WatchStore.hrThreshold(this), false, "bpm");
                break;
            case "interval":
                title = "守护检测频率";
                switchLabel = "全时敏锐";
                checked = WatchStore.MODE_SENSITIVE.equals(WatchStore.guardMode(this));
                left = wheel(1, 60, WatchStore.guardIntervalMinutes(this), false, "分钟");
                break;
            case "limit":
                title = "每日提醒上限";
                left = wheel(1, 99, WatchStore.dailyLimit(this), false, "次");
                break;
            case "night":
                title = "夜间定时提醒";
                switchLabel = "开启提醒";
                checked = WatchStore.lateNightEnabled(this);
                timeWheels(WatchStore.lateNightMinutes(this), false);
                break;
            case "timeout":
                title = "卡片停留时长";
                switchLabel = "自动关闭";
                int seconds = WatchStore.cardTimeoutSeconds(this);
                checked = seconds > 0;
                timeWheels(checked ? seconds : 10, true);
                break;
            case "cooldown":
                title = "提醒冷却时间";
                timeWheels(WatchStore.cooldownMinutes(this), false);
                break;
            case "start":
            case "end":
                boolean start = key.equals("start");
                title = start ? "开始时间" : "结束时间";
                int minutes = getIntent().getIntExtra("minutes", -1);
                if (minutes < 0) minutes = start ? 0 : 450;
                timeWheels(minutes, false);
                break;
            default:
                finish();
                return;
        }

        // Each row uses the available chord at its height inside the breathing ring.
        TextView heading = label(title, 26, palette.body);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(heading, row(204, 38, switchLabel == null ? 90 : 67));
        if (state != null) {
            left.setValue(state.getInt("left", left.value()));
            if (right != null) right.setValue(state.getInt("right", right.value()));
            checked = state.getBoolean("checked", checked);
        }
        if (switchLabel != null) addSwitch(root, switchLabel, checked);

        wheels = new LinearLayout(this);
        wheels.setGravity(Gravity.CENTER);
        wheels.addView(left, px(right == null ? 230 : 136), -1);
        if (right != null) {
            wheels.addView(label(":", 32, palette.muted), px(20), -1);
            wheels.addView(right, px(136), -1);
        }
        root.addView(wheels, row(304, 150, toggle == null ? 139 : 155));
        hint = label("", 18, palette.muted);
        root.addView(hint, row(312, 46, 304));
        save = new WatchChrome.GlassButton(this, scale,
            key.equals("start") || key.equals("end") ? "确定时间" : "保存设置",
            palette.light, palette.strong, 0x66ffffff, palette.surface, 23);
        save.setOnClickListener(v -> commit());
        root.addView(save, row(192, 56, 355));
        select(right != null && state != null && state.getBoolean("useRight") ? right : left);
        refresh();
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
    }

    private void addSwitch(FrameLayout root, String title, boolean checked) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER);
        line.addView(label(title, 20, palette.body), px(132), -1);
        toggle = new WatchChrome.SpringSwitchView(this, scale, checked);
        toggle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        toggle.setOnToggleListener(value -> refresh());
        line.addView(toggle, px(64), px(36));
        line.setContentDescription(title);
        line.setOnClickListener(v -> toggle.setChecked(!toggle.isChecked(), true));
        root.addView(line, row(246, 50, 104));
    }

    private NumberWheel wheel(int min, int max, int initial, boolean wrap, String unit) {
        NumberWheel wheel = new NumberWheel(this, scale, min, max, initial, wrap);
        wheel.setUnit(unit);
        wheel.setOnActivatedListener(this::select);
        wheel.setOnValueChangedListener((view, value) -> {
            if (hint != null) refresh();
        });
        return wheel;
    }

    private void timeWheels(int value, boolean duration) {
        left = wheel(0, duration ? 59 : 23, value / 60, true, duration ? "分" : "时");
        right = wheel(0, 59, value % 60, true, duration ? "秒" : "分");
    }

    private void select(NumberWheel selected) {
        active = selected;
        left.setActive(active == left);
        if (right != null) right.setActive(active == right);
    }

    private int value() {
        return right == null ? left.value() : left.value() * 60 + right.value();
    }

    private void refresh() {
        boolean on = toggle != null && toggle.isChecked();
        if (toggle != null) {
            ((View) toggle.getParent()).setStateDescription(on ? "已开启" : "已关闭");
            boolean editable = key.equals("interval") ? !on : on;
            wheels.setAlpha(editable ? 1f : 0.35f);
            left.setEnabled(editable);
            if (right != null) right.setEnabled(editable);
        }
        int n = value();
        boolean invalid = key.equals("timeout") && on && n == 0;
        save.setEnabled(!invalid);
        save.setAlpha(invalid ? 0.4f : 1f);
        hint.setTextColor(invalid ? WatchChrome.WARN : palette.muted);
        switch (key) {
            case "threshold": hint.setText("静坐时达到此心率触发提醒"); break;
            case "limit": hint.setText("仅计算心率提醒"); break;
            case "interval":
                hint.setText(on ? "持续检测，耗电较多" : "检测越频繁，耗电越多");
                break;
            case "night":
                hint.setText(on ? "每晚 " + WatchStore.formatMinutes(n) + " 提醒" : "夜间提醒已关闭");
                break;
            case "timeout":
                hint.setText(!on ? "手动关闭卡片" : invalid ? "请至少设置 1 秒" : "操作卡片后停止倒计时");
                break;
            case "cooldown":
                hint.setText(n == 0 ? "同类心率提醒不设间隔" : "同类心率提醒的最短间隔");
                break;
            default: hint.setText("返回后保存免打扰时段");
        }
    }

    private void commit() {
        if (!save.isEnabled() || isFinishing()) return;
        int n = value();
        switch (key) {
            case "threshold":
                WatchStore.setHrThreshold(this, n);
                GuardianService.restartIfRunning(this);
                break;
            case "interval":
                WatchStore.setGuardInterval(this, n, toggle.isChecked());
                GuardianService.restartIfRunning(this);
                break;
            case "limit": WatchStore.setDailyLimit(this, n); break;
            case "timeout": WatchStore.setCardTimeoutSeconds(this, toggle.isChecked() ? n : 0); break;
            case "cooldown": WatchStore.setCooldownMinutes(this, n); break;
            case "night":
                WatchStore.setNight(this, n, toggle.isChecked());
                if (toggle.isChecked()) NightAlarm.warnIfMuted(this);
                break;
            case "start":
            case "end":
                setResult(RESULT_OK, new Intent().putExtra("minutes", n));
                break;
        }
        finish();
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (active != null && active.isEnabled() && active.onGenericMotionEvent(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (left == null) return;
        state.putInt("left", left.value());
        if (right != null) state.putInt("right", right.value());
        if (toggle != null) state.putBoolean("checked", toggle.isChecked());
        state.putBoolean("useRight", active == right);
    }

    @Override protected void onResume() {
        super.onResume();
        if (backdrop != null) backdrop.startMotion();
    }

    @Override protected void onPause() {
        if (backdrop != null) backdrop.stopMotion();
        super.onPause();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale);
        view.setIncludeFontPadding(false);
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private FrameLayout.LayoutParams row(int width, int height, int top) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            px(width), px(height), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        params.topMargin = px(top);
        return params;
    }

    private int px(int units) {
        return Math.round(units * scale);
    }
}
