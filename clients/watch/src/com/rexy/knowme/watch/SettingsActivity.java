package com.rexy.knowme.watch;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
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

/**
 * Unified Settings Hub (strict 480x480 circular safe zone):
 * - Sub-entries: Preview Card, Style & Fonts, My Quotes
 * - HR threshold precision dial, Card stay duration (default 10s), Guard mode, Toggles & Permissions
 */
public final class SettingsActivity extends Activity {
    private AmbientBackdropView backdrop;
    private ScrollView scroll;
    private WatchChrome.CurvedScrollbarView scrollbar;
    private TextView hrNumberView;
    private WatchChrome.TickGaugeView tickGauge;
    private TextView timeoutValueView;
    private TextView modeValueView;
    private TextView bedtimeValueView;
    private TextView cooldownValueView;
    private TextView fsiStatusView;
    private float scale;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(WatchStore.THEME_DEEP_SEA, false, 64);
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
        title.setText("知我设置");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);
        content.addView(spacer(14));

        // ---- Unified Sub-Entries moved out of Home ----
        addNavRow(content, "样式与字体", "四套皮肤 · 三种字体 · 震感体验",
            () -> startActivity(new Intent(this, StyleActivity.class)));

        addNavRow(content, "我的文案库", "查看名家原句 · 添加自定义短句",
            () -> startActivity(new Intent(this, QuotesActivity.class)));

        addNavRow(content, "立即预览卡片", "体验当前皮肤与脉搏注脚动效", this::openPreviewCard);

        content.addView(spacer(6));

        // ---- Trigger & Timeout Controls ----
        content.addView(buildHrDialCard());
        content.addView(spacer(12));

        timeoutValueView = addCycleRow(content, "卡片弹出停留时长", "", () -> {
            int[] opts = { 5, 10, 15, 30, 0 };
            int cur = WatchStore.cardTimeoutSeconds(this);
            int idx = 1;
            for (int i = 0; i < opts.length; i++) if (opts[i] == cur) idx = i;
            WatchStore.setCardTimeoutSeconds(this, opts[(idx + 1) % opts.length]);
            refreshValues();
        });

        modeValueView = addCycleRow(content, "守护频率模式", "", () -> {
            String cur = WatchStore.guardMode(this);
            String next = WatchStore.MODE_BALANCED.equals(cur) ? WatchStore.MODE_SAVER
                : WatchStore.MODE_SAVER.equals(cur) ? WatchStore.MODE_SENSITIVE
                : WatchStore.MODE_BALANCED;
            WatchStore.setGuardMode(this, next);
            GuardianService.restartIfRunning(this);
            refreshValues();
        });

        addToggleRow(content, "静坐心率异动", "静止超阈值时弹卡",
            WatchStore.anxietyEnabled(this), v -> WatchStore.setAnxietyEnabled(this, v));

        addToggleRow(content, "深夜未睡守护", "作息线后活跃时提醒",
            WatchStore.lateNightEnabled(this), v -> WatchStore.setLateNightEnabled(this, v));

        bedtimeValueView = addCycleRow(content, "深夜提醒时间", "", () -> {
            int[] opts = { 23 * 60, 23 * 60 + 30, 0, 30 };
            int cur = WatchStore.lateNightMinutes(this);
            int idx = 0;
            for (int i = 0; i < opts.length; i++) if (opts[i] == cur) idx = i;
            WatchStore.setLateNightMinutes(this, opts[(idx + 1) % opts.length]);
            refreshValues();
        });

        cooldownValueView = addCycleRow(content, "防打扰冷却策略", "", () -> {
            int cur = WatchStore.cooldownMinutes(this);
            int nextCd = cur == 30 ? 60 : cur == 60 ? 120 : 30;
            int nextLim = nextCd == 30 ? 6 : nextCd == 60 ? 4 : 3;
            WatchStore.setCooldownMinutes(this, nextCd);
            WatchStore.setDailyLimit(this, nextLim);
            refreshValues();
        });

        addToggleRow(content, "表冠刻度震感", "旋动表冠微震反馈",
            WatchStore.crownHapticEnabled(this), v -> WatchStore.setCrownHapticEnabled(this, v));

        fsiStatusView = addCycleRow(content, "息屏全屏弹窗权限", "", this::openFsiSettings);

        content.addView(spacer(10));
        WatchChrome.GlassButton backBtn = new WatchChrome.GlassButton(
            this, scale, "返回首页", 0x20ffffff, 0x0affffff, 0x33ffffff, 0xffe4f5f1, 19);
        backBtn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(46)));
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

        refreshValues();
    }

    private void openPreviewCard() {
        String theme = WatchStore.resolveTheme(this, WatchStore.THEME_DEEP_SEA);
        WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, theme);
        boolean dual = WatchStore.THEME_DEEP_SEA.equals(theme);
        String kicker = dual ? "108 bpm · 你坐着没动，心跳却快了" : "知我 · " + WatchStore.themeName(theme);
        CardNotifier.showCard(this, theme, kicker, q.id, q.text, q.author, dual ? 108 : 72, dual, false);
    }

    private void addNavRow(LinearLayout parent, String title, String sub, Runnable onClick) {
        LinearLayout card = cardContainer(0x3678edc8);
        card.setClickable(true);
        card.setOnClickListener(v -> {
            WatchChrome.tickHaptic(v, false);
            onClick.run();
        });
        TextView t = new TextView(this);
        t.setText(title + "  ›");
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19 * scale);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(WatchChrome.SUB);
        s.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14 * scale);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = px(3);
        card.addView(s, sp);

        parent.addView(card);
        parent.addView(spacer(10));
    }

    private LinearLayout buildHrDialCard() {
        LinearLayout card = cardContainer(0x4078edc8);
        TextView hdr = new TextView(this);
        hdr.setText("静态心率弹窗阈值");
        hdr.setTextColor(0xffbfe3dc);
        hdr.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * scale);
        hdr.setGravity(Gravity.CENTER);
        card.addView(hdr);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = px(8);
        card.addView(row, rp);

        WatchChrome.GlassButton minus = new WatchChrome.GlassButton(
            this, scale, "−", 0x1effffff, 0x0cffffff, 0x38ffffff, WatchChrome.MINT, 26);
        minus.setLayoutParams(new LinearLayout.LayoutParams(px(44), px(44)));
        minus.setOnClickListener(v -> adjustHr(-2));
        row.addView(minus);

        hrNumberView = new TextView(this);
        hrNumberView.setTextColor(WatchChrome.MINT);
        hrNumberView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 36 * scale);
        hrNumberView.setTypeface(Typeface.DEFAULT_BOLD);
        hrNumberView.setGravity(Gravity.CENTER);
        row.addView(hrNumberView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        WatchChrome.GlassButton plus = new WatchChrome.GlassButton(
            this, scale, "+", 0x1effffff, 0x0cffffff, 0x38ffffff, WatchChrome.MINT, 24);
        plus.setLayoutParams(new LinearLayout.LayoutParams(px(44), px(44)));
        plus.setOnClickListener(v -> adjustHr(2));
        row.addView(plus);

        tickGauge = new WatchChrome.TickGaugeView(this, scale, WatchStore.hrThreshold(this));
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, px(16));
        gp.topMargin = px(8);
        card.addView(tickGauge, gp);

        return card;
    }

    private void adjustHr(int delta) {
        int before = WatchStore.hrThreshold(this);
        int next = Math.max(75, Math.min(140, before + delta));
        if (next == before) {
            WatchChrome.tickHaptic(hrNumberView, true);
            return;
        }
        WatchStore.setHrThreshold(this, next);
        GuardianService.restartIfRunning(this);
        hrNumberView.setText(next + " bpm");
        hrNumberView.setScaleX(0.86f);
        hrNumberView.setScaleY(0.86f);
        hrNumberView.animate().scaleX(1f).scaleY(1f).setDuration(240)
            .setInterpolator(new OvershootInterpolator(1.8f)).start();
        tickGauge.setValue(next);
    }

    private void addToggleRow(LinearLayout parent, String title, String sub,
                              boolean initial, WatchChrome.SpringSwitchView.OnToggleListener listener) {
        LinearLayout card = cardContainer(0x1affffff);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(t);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(WatchChrome.SUB);
        s.setTextSize(TypedValue.COMPLEX_UNIT_PX, 13 * scale);
        texts.addView(s);

        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tp.rightMargin = px(8);
        card.addView(texts, tp);

        WatchChrome.SpringSwitchView sw = new WatchChrome.SpringSwitchView(this, scale, initial);
        sw.setOnToggleListener(listener);
        card.addView(sw);

        parent.addView(card);
        parent.addView(spacer(10));
    }

    private TextView addCycleRow(LinearLayout parent, String title, String initialSub, Runnable onClick) {
        LinearLayout card = cardContainer(0x1affffff);
        card.setClickable(true);
        card.setOnClickListener(v -> {
            WatchChrome.tickHaptic(v, false);
            v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90)
                .withEndAction(() -> v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(new OvershootInterpolator(1.5f)).start()).start();
            onClick.run();
        });

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(t);

        TextView sub = new TextView(this);
        sub.setText(initialSub);
        sub.setTextColor(WatchChrome.MINT);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.topMargin = px(4);
        card.addView(sub, sp);

        parent.addView(card);
        parent.addView(spacer(10));
        return sub;
    }

    private void openFsiSettings() {
        if (Build.VERSION.SDK_INT < 34) return;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                .setData(Uri.parse("package:" + getPackageName()));
            if (i.resolveActivity(getPackageManager()) != null) startActivity(i);
        } catch (RuntimeException ignored) {}
    }

    private void refreshValues() {
        int thr = WatchStore.hrThreshold(this);
        hrNumberView.setText(thr + " bpm");
        tickGauge.setValue(thr);
        timeoutValueView.setText(WatchStore.cardTimeoutLabel(WatchStore.cardTimeoutSeconds(this)));
        modeValueView.setText(WatchStore.guardModeLabel(WatchStore.guardMode(this)) + "  ›");
        bedtimeValueView.setText(WatchStore.formatMinutes(WatchStore.lateNightMinutes(this)) + " 后（点此切换）");
        cooldownValueView.setText("冷却 " + WatchStore.cooldownMinutes(this)
            + " 分 · 每日上限 " + WatchStore.dailyLimit(this) + " 次");
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean fsi = Build.VERSION.SDK_INT < 34 || (nm != null && nm.canUseFullScreenIntent());
        fsiStatusView.setText(fsi ? "已允许（息屏可直接弹卡）" : "未开启 · 点此开启");
        fsiStatusView.setTextColor(fsi ? WatchChrome.MINT : WatchChrome.WARN);
    }

    private LinearLayout cardContainer(int strokeColor) {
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
        refreshValues();
    }

    @Override protected void onPause() {
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
