package com.rexy.knowme.watch;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Local drafts only. The sample has no sensor, service, quote cursor or notification side effects. */
public final class StyleActivity extends Activity {
    private static final String[] THEMES = {
        WatchStore.THEME_AUTO, WatchStore.THEME_DEEP_SEA, WatchStore.THEME_MIDNIGHT,
        WatchStore.THEME_SUNSET, WatchStore.THEME_GOLD
    };
    private static final String[] FONTS = {
        WatchStore.FONT_SERIF, WatchStore.FONT_ROUND, WatchStore.FONT_SANS
    };
    private static final String[] FONT_LABELS = {"宋", "圆", "黑"};

    private float scale, rotaryRemainder;
    private boolean fontMode;
    private String[] choices;
    private int selected;
    private WatchPalette palette;
    private AmbientBackdropView backdrop;
    private LinearLayout swatchRow;
    private TextView name, quote, status, motion;
    private WatchChrome.GlassButton guard, settings, apply;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        fontMode = getIntent().getBooleanExtra("font", false);
        choices = fontMode ? FONTS : THEMES;
        String draft = state != null ? state.getString("draft")
            : fontMode ? WatchStore.fontStyle(this) : WatchStore.preferredTheme(this);
        for (int i = 0; i < choices.length; i++) if (choices[i].equals(draft)) selected = i;

        FrameLayout root = new FrameLayout(this) {
            private float downX, downY;
            private boolean dragged;

            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    dragged = false;
                }
                float dx = event.getX() - downX, dy = event.getY() - downY;
                // Cancel the original tap even when a swipe starts on a swatch or Apply.
                if (!dragged && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)
                        && Math.max(Math.abs(dx), Math.abs(dy)) >= px(36)) {
                    dragged = true;
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                if (!dragged) super.dispatchTouchEvent(event);
                else if (action == MotionEvent.ACTION_UP && Math.abs(dx) >= px(36)
                        && Math.abs(dx) > Math.abs(dy)) {
                    select(selected + (dx < 0 ? 1 : -1), false);
                }
                return true;
            }
        };
        root.setBackgroundColor(Color.BLACK);
        root.addView(label(fontMode ? "选择字体" : "选择主题", 23), at(126, 32, 61));

        FrameLayout face = new FrameLayout(this) {
            private final Path dial = new Path();

            @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
                super.onSizeChanged(w, h, oldW, oldH);
                dial.rewind();
                dial.addCircle(w / 2f, h / 2f, Math.min(w, h) / 2f, Path.Direction.CW);
            }

            @Override protected void dispatchDraw(Canvas canvas) {
                int save = canvas.save();
                canvas.clipPath(dial);
                super.dispatchDraw(canvas);
                canvas.restoreToCount(save);
            }

            // Buttons on the model watch are decorative. Let swipes reach the parent.
            @Override public boolean onInterceptTouchEvent(MotionEvent event) { return true; }
        };
        face.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.addView(face, at(224, 224, 189));
        backdrop = new AmbientBackdropView(this);
        face.addView(backdrop, -1, -1);
        if (fontMode) {
            quote = label("慢一点没关系，\n方向是对的。", 23);
            quote.setLineSpacing(px(6), 1f);
            face.addView(quote, at(176, 100, 112));
        } else {
            buildHome(face);
        }

        for (int direction : new int[] {-1, 1}) {
            TextView arrow = label(direction < 0 ? "‹" : "›", 42);
            arrow.setTextColor(0xbbffffff);
            arrow.setContentDescription(direction < 0 ? "上一个" : "下一个");
            arrow.setOnClickListener(v -> select(selected + direction, false));
            FrameLayout.LayoutParams lp = at(64, 88, 189);
            lp.leftMargin = px(direction * 148);
            root.addView(arrow, lp);
        }
        name = label("", 21);
        name.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(name, at(240, 30, 316));
        swatchRow = new LinearLayout(this);
        swatchRow.setGravity(Gravity.CENTER);
        root.addView(swatchRow, at(264, 44, 352));
        for (int i = 0; i < choices.length; i++) {
            final int index = i;
            TextView dot = label(fontMode ? FONT_LABELS[i]
                : i == 0 ? "自" : "", 16);
            dot.setContentDescription(choiceName(i));
            dot.setOnClickListener(v -> select(index, false));
            swatchRow.addView(dot, px(48), px(44));
        }

        apply = new WatchChrome.GlassButton(this, scale, fontMode ? "应用字体" : "应用主题",
            0, 0, 0, 0, 21);
        apply.setOnClickListener(v -> {
            if (fontMode) WatchStore.setFontStyle(this, choices[selected]);
            else WatchStore.setPreferredTheme(this, choices[selected]);
            finish();
        });
        root.addView(apply, at(164, 52, 402));
        render();
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
    }

    private void buildHome(FrameLayout face) {
        status = label("● 知我 · 守护中", 14);
        face.addView(status, at(148, 24, 53));
        LinearLayout pulse = new LinearLayout(this);
        pulse.setGravity(Gravity.CENTER);
        pulse.addView(label("72", 46));
        pulse.addView(label(" bpm", 14));
        face.addView(pulse, at(170, 58, 94));
        motion = label("在腕 · 静坐平稳", 14);
        face.addView(motion, at(158, 24, 132));

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER);
        guard = new WatchChrome.GlassButton(this, scale, "暂停守护", 0, 0, 0, 0, 13);
        settings = new WatchChrome.GlassButton(this, scale, "设置", 0, 0, 0, 0, 13);
        guard.setClickable(false);
        settings.setClickable(false);
        actions.addView(guard, px(77), px(30));
        actions.addView(new View(this), px(6), 1);
        actions.addView(settings, px(54), px(30));
        face.addView(actions, at(144, 32, 164));
    }

    private void render() {
        String id = choices[selected];
        palette = fontMode ? WatchStore.appPalette(this) : WatchPalette.forTheme(id);
        backdrop.configure(palette.id, !fontMode, 72);
        if (fontMode) {
            quote.setTypeface(WatchStore.resolveTypeface(id, true));
            quote.setTextColor(palette.body);
        } else {
            status.setTextColor(palette.accent);
            motion.setTextColor(palette.body);
            guard.setColors(palette.tint(0x28), palette.tint(0x10), palette.tint(0x55), palette.accent);
            settings.setColors(palette.tint(0x28), palette.tint(0x10), palette.tint(0x55), palette.body);
        }
        name.setText(choiceName(selected));
        name.setTextColor(palette.accent);
        apply.setColors(palette.light, palette.strong, 0x66ffffff, palette.surface);

        for (int i = 0; i < choices.length; i++) {
            TextView dot = (TextView) swatchRow.getChildAt(i);
            boolean active = i == selected;
            dot.setSelected(active);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(fontMode || i == 0 ? palette.surface : WatchPalette.forTheme(choices[i]).accent);
            if (active) bg.setStroke(px(3), Color.WHITE);
            int size = px(active ? 36 : fontMode || i == 0 ? 30 : 22);
            // Keep the touch target larger than the visible dot.
            dot.setBackground(new android.graphics.drawable.InsetDrawable(bg,
                (px(48) - size) / 2, (px(44) - size) / 2, (px(48) - size) / 2, (px(44) - size) / 2));
            dot.setPadding(0, 0, 0, 0);
        }
    }

    private String choiceName(int index) {
        return fontMode ? WatchStore.fontName(choices[index]) : WatchStore.themeName(choices[index]);
    }

    private void select(int index, boolean crown) {
        selected = Math.floorMod(index, choices.length);
        if (crown) WatchChrome.crownHaptic(name, false);
        else WatchChrome.tickHaptic(name, false);
        render();
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_SCROLL
                && (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
                || (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0)) {
            float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
            if (axis == 0f) axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            rotaryRemainder -= axis;
            int steps = (int) rotaryRemainder;
            rotaryRemainder -= steps;
            if (steps != 0) select(selected + steps, true);
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("draft", choices[selected]);
        super.onSaveInstanceState(out);
    }

    @Override protected void onResume() {
        super.onResume();
        backdrop.startMotion();
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private TextView label(String text, int size) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale);
        v.setTextColor(Color.WHITE);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setIncludeFontPadding(false);
        v.setGravity(Gravity.CENTER);
        return v;
    }

    private FrameLayout.LayoutParams at(int width, int height, int centerY) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            px(width), px(height), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = px(centerY) - px(height) / 2;
        return lp;
    }

    private int px(int n) { return Math.round(n * scale); }
}
