package com.rexy.knowme.watch;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Card theme swatches, font selector, haptic rhythm, and 15-second screen-off popup preview. */
public final class StyleActivity extends Activity {
    private static final Handler SHARED = new Handler(Looper.getMainLooper());
    private static PowerManager.WakeLock testWakeLock;

    private AmbientBackdropView backdrop;
    private ScrollView scroll;
    private WatchChrome.CurvedScrollbarView scrollbar;
    private LinearLayout swatchRow;
    private LinearLayout fontContainer;
    private TextView themeNameView;
    private TextView hapticValueView;
    private TextView testHintView;
    private float scale;

    private final String[] themeIds = {
        WatchStore.THEME_AUTO, WatchStore.THEME_DEEP_SEA, WatchStore.THEME_MIDNIGHT,
        WatchStore.THEME_SUNSET, WatchStore.THEME_GOLD
    };
    private final int[] themeColors = {
        0xff44a89a, 0xff78edc8, 0xff7e9bff, 0xffef9753, 0xffe6c98a
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(activeBackdropTheme(), false, 68);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(px(58), px(78), px(58), px(92));

        TextView title = new TextView(this);
        title.setText("样式与字体");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);
        content.addView(spacer(10));

        themeNameView = new TextView(this);
        themeNameView.setTextColor(WatchChrome.MINT);
        themeNameView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        content.addView(themeNameView);
        content.addView(spacer(12));

        swatchRow = new LinearLayout(this);
        swatchRow.setOrientation(LinearLayout.HORIZONTAL);
        swatchRow.setGravity(Gravity.CENTER);
        content.addView(swatchRow);
        content.addView(spacer(18));

        fontContainer = new LinearLayout(this);
        fontContainer.setOrientation(LinearLayout.VERTICAL);
        fontContainer.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(fontContainer);
        content.addView(spacer(10));

        // Haptic rhythm row
        LinearLayout hapticCard = cardBox(0x22ffffff);
        hapticCard.setClickable(true);
        hapticCard.setOnClickListener(v -> {
            String cur = WatchStore.hapticStyle(this);
            String next = WatchStore.HAPTIC_DOUBLE.equals(cur) ? WatchStore.HAPTIC_EXHALE
                : WatchStore.HAPTIC_EXHALE.equals(cur) ? WatchStore.HAPTIC_SILENT
                : WatchStore.HAPTIC_DOUBLE;
            WatchStore.setHapticStyle(this, next);
            CardNotifier.playCardHaptic(this);
            refreshUi();
        });
        TextView ht = new TextView(this);
        ht.setText("弹卡震动节奏（点此切换试震）");
        ht.setTextColor(Color.WHITE);
        ht.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        ht.setTypeface(Typeface.DEFAULT_BOLD);
        hapticCard.addView(ht);
        hapticValueView = new TextView(this);
        hapticValueView.setTextColor(WatchChrome.MINT);
        hapticValueView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * scale);
        hapticCard.addView(hapticValueView);
        content.addView(hapticCard);
        content.addView(spacer(14));

        WatchChrome.GlassButton previewBtn = new WatchChrome.GlassButton(
            this, scale, "立即预览当前活体卡片", 0xff8df4d4, 0xff54d8b1, 0x66ffffff, 0xff051513, 20);
        previewBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(50)));
        previewBtn.setOnClickListener(v -> launchImmediatePreview());
        content.addView(previewBtn);
        content.addView(spacer(10));

        WatchChrome.GlassButton screenOffBtn = new WatchChrome.GlassButton(
            this, scale, "15 秒息屏弹卡体验", 0x28ffffff, 0x10ffffff, 0x5578edc8, WatchChrome.MINT, 19);
        screenOffBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(48)));
        screenOffBtn.setOnClickListener(v -> schedule15sDemo());
        content.addView(screenOffBtn);

        testHintView = new TextView(this);
        testHintView.setTextColor(WatchChrome.WARN);
        testHintView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        testHintView.setGravity(Gravity.CENTER);
        testHintView.setVisibility(View.GONE);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hp.topMargin = px(8);
        content.addView(testHintView, hp);

        content.addView(spacer(12));
        WatchChrome.GlassButton backBtn = new WatchChrome.GlassButton(
            this, scale, "返回设置", 0x20ffffff, 0x0affffff, 0x33ffffff, 0xffe4f5f1, 19);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(48)));
        backBtn.setOnClickListener(v -> finish());
        content.addView(backBtn);

        scroll.addView(content, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        scrollbar = new WatchChrome.CurvedScrollbarView(this, scale);
        root.addView(scrollbar, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        WatchChrome.enableRotaryScroll(scroll, scrollbar);
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });

        refreshUi();
    }

    private String activeBackdropTheme() {
        String pref = WatchStore.preferredTheme(this);
        return WatchStore.THEME_AUTO.equals(pref) ? WatchStore.THEME_DEEP_SEA : pref;
    }

    private void refreshUi() {
        String selectedTheme = WatchStore.preferredTheme(this);
        themeNameView.setText("皮肤：" + WatchStore.themeName(selectedTheme));
        backdrop.configure(activeBackdropTheme(), false, 68);

        swatchRow.removeAllViews();
        for (int i = 0; i < themeIds.length; i++) {
            final String tid = themeIds[i];
            boolean sel = tid.equals(selectedTheme);
            TextView dot = new TextView(this);
            dot.setGravity(Gravity.CENTER);
            dot.setText(WatchStore.THEME_AUTO.equals(tid) ? "自" : "");
            dot.setTextColor(Color.WHITE);
            dot.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * scale);
            dot.setTypeface(Typeface.DEFAULT_BOLD);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(themeColors[i]);
            circle.setStroke(px(sel ? 3 : 1), sel ? Color.WHITE : 0x44ffffff);
            dot.setBackground(circle);
            int sz = px(sel ? 46 : 38);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            lp.leftMargin = px(5);
            lp.rightMargin = px(5);
            dot.setOnClickListener(v -> {
                WatchStore.setPreferredTheme(this, tid);
                WatchChrome.tickHaptic(v, false);
                backdrop.burst(0.5f, 0.28f, themeColors[findIndex(tid)], 18);
                refreshUi();
            });
            swatchRow.addView(dot, lp);
        }

        fontContainer.removeAllViews();
        String curFont = WatchStore.fontStyle(this);
        addFontOption(WatchStore.FONT_SERIF, "人文宋体 · 静谧治愈", "心跳快了一点，先松开肩膀。",
            Typeface.create(Typeface.SERIF, Typeface.BOLD), curFont);
        addFontOption(WatchStore.FONT_ROUND, "温润圆体 · 深夜陪伴", "世界已经睡着了，去躺下吧。",
            Typeface.create("sans-serif-medium", Typeface.NORMAL), curFont);
        addFontOption(WatchStore.FONT_SANS, "极简黑体 · 清醒克制", "慢一点没关系，方向是对的。",
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD), curFont);

        hapticValueView.setText("当前：" + WatchStore.hapticLabel(WatchStore.hapticStyle(this)));
    }

    private void addFontOption(String id, String name, String sample, Typeface tf, String current) {
        boolean sel = id.equals(current);
        LinearLayout box = cardBox(sel ? 0xaa78edc8 : 0x1effffff);
        box.setClickable(true);
        box.setOnClickListener(v -> {
            WatchStore.setFontStyle(this, id);
            WatchChrome.tickHaptic(v, false);
            v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90)
                .withEndAction(() -> v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(new OvershootInterpolator(1.5f)).start()).start();
            refreshUi();
        });
        TextView t = new TextView(this);
        t.setText(name);
        t.setTextColor(sel ? WatchChrome.MINT : Color.WHITE);
        t.setTypeface(tf);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20 * scale);
        t.setGravity(Gravity.CENTER);
        box.addView(t);

        TextView s = new TextView(this);
        s.setText(sample);
        s.setTextColor(WatchChrome.SUB);
        s.setTypeface(tf);
        s.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        s.setGravity(Gravity.CENTER);
        box.addView(s);

        fontContainer.addView(box);
        fontContainer.addView(spacer(10));
    }

    private void launchImmediatePreview() {
        String theme = activeBackdropTheme();
        WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, theme);
        CardNotifier.showCard(this, theme, "样式预览 · " + WatchStore.themeName(theme),
            q.id, q.text, q.author, 102, false, false);
    }

    private void schedule15sDemo() {
        final String theme = activeBackdropTheme();
        final WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, theme);
        final android.content.Context app = getApplicationContext();
        PowerManager pm = app.getSystemService(PowerManager.class);
        if (pm != null) {
            if (testWakeLock != null && testWakeLock.isHeld()) {
                try { testWakeLock.release(); } catch (RuntimeException ignored) {}
            }
            testWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:StyleDemo");
            testWakeLock.acquire(22_000L);
        }
        testHintView.setText("15 秒倒计时中，请盖屏息屏");
        testHintView.setVisibility(View.VISIBLE);
        SHARED.postDelayed(() -> {
            CardNotifier.showCard(app, theme, "108 bpm · 息屏效果体验", q.id, q.text, q.author, 108,
                WatchStore.THEME_DEEP_SEA.equals(theme), true);
            SHARED.postDelayed(() -> {
                if (testWakeLock != null && testWakeLock.isHeld()) {
                    try { testWakeLock.release(); } catch (RuntimeException ignored) {}
                }
            }, 4000L);
        }, 15_000L);
        SHARED.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) moveTaskToBack(true);
        }, 2000L);
    }

    private int findIndex(String tid) {
        for (int i = 0; i < themeIds.length; i++) if (themeIds[i].equals(tid)) return i;
        return 0;
    }

    private LinearLayout cardBox(int strokeColor) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(22 * scale);
        bg.setColor(0xc8102424);
        bg.setStroke(px(1), strokeColor);
        box.setBackground(bg);
        int pad = px(14);
        box.setPadding(pad, pad, pad, pad);
        box.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private View spacer(int h480) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, px(h480)));
        return v;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchChrome.handleRotaryScroll(scroll, scrollbar, event)
            || super.onGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        if (scroll != null) scroll.requestFocus();
        backdrop.startMotion();
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
