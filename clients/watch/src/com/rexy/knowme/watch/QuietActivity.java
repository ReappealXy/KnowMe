package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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

import java.util.List;

/** The list opens a separate instance for each draft. Only Save or Confirm delete writes it. */
public final class QuietActivity extends Activity {
    private static final int EDIT = 1, START = 2, END = 3;
    private static final int LIST = -2, NEW = -1;
    private static final String INDEX = "period_index";

    private float scale;
    private WatchPalette palette;
    private AmbientBackdropView backdrop;
    private FrameLayout page;
    private WatchChrome.RoundList scroll;
    private WatchChrome.CurvedScrollbarView scrollbar;
    private int index, start, end;
    private boolean enabled;
    private TextView startValue, endValue, hint;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        palette = WatchStore.appPalette(this);
        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(palette.id, false, 64);
        root.addView(backdrop);
        page = new FrameLayout(this);
        root.addView(page, new FrameLayout.LayoutParams(px(480), px(480), Gravity.CENTER));
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });

        index = getIntent().getIntExtra(INDEX, LIST);
        if (index == LIST) {
            showList();
            return;
        }
        if (state != null) {
            start = state.getInt("start");
            end = state.getInt("end");
            enabled = state.getBoolean("enabled");
        } else if (index == NEW) {
            start = end = -1;
            enabled = true;
        } else {
            List<QuietPeriod> periods = WatchStore.quietPeriods(this);
            if (index < 0 || index >= periods.size()) {
                finish();
                return;
            }
            QuietPeriod period = periods.get(index);
            start = period.start;
            end = period.end;
            enabled = period.enabled;
        }
        showEditor();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("start", start);
        out.putInt("end", end);
        out.putBoolean("enabled", enabled);
    }

    private void showList() {
        int y = scroll == null ? 0 : scroll.getScrollY();
        page.removeAllViews();
        List<QuietPeriod> periods = WatchStore.quietPeriods(this);
        if (periods.isEmpty()) {
            scroll = null;
            scrollbar = null;
            place(label("免打扰时间段", 27, palette.body), 270, 46, 125);
            place(label("暂停自动提醒，心率照常检测", 20, palette.muted), 330, 48, 184);
            place(button("＋ 添加时段", () -> edit(NEW)), 224, 66, 268);
            return;
        }
        scroll = new WatchChrome.RoundList(this, scale);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.addView(label("免打扰时间段", 25, palette.body), -2, px(44));
        for (int i = 0; i < periods.size(); i++) {
            int position = i;
            QuietPeriod period = periods.get(i);
            LinearLayout row = row(range(period.start, period.end));
            row.addView(label(period.enabled ? "开启  ›" : "关闭  ›", 19,
                period.enabled ? palette.accent : palette.muted));
            row.setOnClickListener(v -> {
                WatchChrome.tickHaptic(v, false);
                edit(position);
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(76));
            p.bottomMargin = px(12);
            content.addView(row, p);
        }
        content.addView(button("＋ 添加时段", () -> edit(NEW)), px(212), px(60));
        WatchChrome.attachRoundList(page, scroll, content, scale);
        scrollbar = new WatchChrome.CurvedScrollbarView(this, scale);
        page.addView(scrollbar);
        WatchChrome.enableRotaryScroll(scroll, scrollbar);
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    private void edit(int position) {
        startActivityForResult(new Intent(this, QuietActivity.class).putExtra(INDEX, position), EDIT);
    }

    private void showEditor() {
        page.removeAllViews();
        place(label(index == NEW ? "新增免打扰" : "编辑免打扰", 24, palette.body), 174, 38, 60);
        LinearLayout toggle = row("开启免打扰");
        WatchChrome.SpringSwitchView sw = new WatchChrome.SpringSwitchView(this, scale, enabled);
        sw.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        toggle.setStateDescription(enabled ? "开启" : "关闭");
        toggle.addView(sw, px(62), px(34));
        sw.setOnToggleListener(checked -> {
            enabled = checked;
            toggle.setStateDescription(enabled ? "开启" : "关闭");
            refresh();
        });
        toggle.setOnClickListener(v -> sw.setChecked(!enabled, true));
        place(toggle, 270, 54, 102);
        startValue = timeRow("开始时间", START, 164);
        endValue = timeRow("结束时间", END, 230);
        hint = label("", 17, palette.muted);
        place(hint, 314, 34, 292);
        place(button("保存设置", this::save), 202, 58, 330);
        if (index != NEW) {
            TextView delete = label("删除时段", 18, WatchChrome.WARN);
            delete.setOnClickListener(v -> {
                WatchChrome.tickHaptic(v, false);
                confirmDelete();
            });
            place(delete, 116, 44, 390);
        }
        refresh();
    }

    private TextView timeRow(String title, int request, int top) {
        LinearLayout row = row(title);
        TextView value = label("", 22, palette.accent);
        row.addView(value);
        row.setOnClickListener(v -> {
            WatchChrome.tickHaptic(v, false);
            boolean first = request == START;
            startActivityForResult(new Intent(this, SettingEditorActivity.class)
                .putExtra("key", first ? "start" : "end")
                .putExtra("minutes", first ? start : end), request);
        });
        place(row, 342, 58, top);
        return value;
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK) return;
        if (request == EDIT) {
            showList();
        } else if (data != null && (request == START || request == END)) {
            int minutes = data.getIntExtra("minutes", -1);
            if (minutes < 0 || minutes >= 1440) return;
            if (request == START) start = minutes;
            else end = minutes;
            refresh();
        }
    }

    private void refresh() {
        startValue.setText((start < 0 ? "请选择" : WatchStore.formatMinutes(start)) + "  ›");
        endValue.setText((end < 0 ? "请选择" :
            (start > end ? "次日 " : "") + WatchStore.formatMinutes(end)) + "  ›");
        boolean conflict = enabled && QuietPeriod.valid(start, end) && WatchStore.lateNightEnabled(this)
            && new QuietPeriod(start, end, true).contains(WatchStore.lateNightMinutes(this));
        hint.setTextColor(conflict ? WatchChrome.WARN : palette.muted);
        hint.setText(conflict ? "此时段会暂停夜间提醒" :
            enabled ? "暂停自动提醒，心率照常检测" : "保存后此时段不再免打扰");
    }

    private void save() {
        if (!QuietPeriod.valid(start, end)) {
            WatchChrome.tickHaptic(hint, true);
            hint.setTextColor(WatchChrome.WARN);
            hint.setText(start < 0 || end < 0 ? "请设置开始和结束时间" : "开始和结束时间不能相同");
            return;
        }
        persist(new QuietPeriod(start, end, enabled));
    }

    private void confirmDelete() {
        page.removeAllViews();
        QuietPeriod saved = WatchStore.quietPeriods(this).get(index);
        place(label("删除这个时段？", 25, palette.body), 274, 46, 104);
        place(label(range(saved.start, saved.end), 23, palette.muted), 322, 44, 159);
        place(button("取消", this::showEditor), 202, 60, 231);
        WatchChrome.GlassButton remove = new WatchChrome.GlassButton(this, scale,
            "确认删除", 0x32ffc982, 0x14ffc982, 0x60ffc982, WatchChrome.WARN, 21);
        remove.setOnClickListener(v -> persist(null));
        place(remove, 202, 60, 307);
    }

    private void persist(QuietPeriod value) {
        if (isFinishing()) return;
        List<QuietPeriod> periods = WatchStore.quietPeriods(this);
        if (index == NEW) periods.add(value);
        else if (value == null) periods.remove(index);
        else periods.set(index, value);
        WatchStore.setQuietPeriods(this, periods);
        if (value != null && value.contains(WatchStore.lateNightMinutes(this))) {
            NightAlarm.warnIfMuted(this);
        }
        setResult(RESULT_OK);
        finish();
    }

    private static String range(int from, int to) {
        return WatchStore.formatMinutes(from) + (from > to ? " — 次日 " : " — ")
            + WatchStore.formatMinutes(to);
    }

    private TextView label(String text, int size, int color) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setIncludeFontPadding(false);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale);
        label.setTextColor(color);
        label.setGravity(Gravity.CENTER);
        if (size >= 22) label.setTypeface(Typeface.DEFAULT_BOLD);
        return label;
    }

    private LinearLayout row(String title) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(24), 0, px(24), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(px(24));
        bg.setColor(palette.panel());
        bg.setStroke(px(1), palette.tint(0x40));
        row.setBackground(bg);
        TextView text = label(title, 22, palette.body);
        text.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.addView(text, new LinearLayout.LayoutParams(0, -1, 1f));
        return row;
    }

    private WatchChrome.GlassButton button(String label, Runnable action) {
        WatchChrome.GlassButton button = new WatchChrome.GlassButton(this, scale, label,
            palette.light, palette.strong, 0x66ffffff, palette.surface, 22);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private void place(View child, int width, int height, int top) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(px(width), px(height),
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        p.topMargin = px(top);
        page.addView(child, p);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchChrome.handleRotaryScroll(scroll, scrollbar, event)
            || super.onGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        backdrop.startMotion();
        if (scroll != null) scroll.requestFocus();
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int units) { return Math.round(scale * units); }
}
