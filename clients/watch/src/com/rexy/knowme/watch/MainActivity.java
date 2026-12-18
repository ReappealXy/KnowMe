package com.rexy.knowme.watch;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * KnowMe Watch v1.0.1 Ultra-Clean Home Screen (480x480 circular safe zone).
 * Shows ONLY the living heart ring, guardian state, live BPM, toggle button, and a single Settings entry.
 */
public final class MainActivity extends Activity {
    private static final int REQ_GUARD_PERMS = 501;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AmbientBackdropView backdrop;
    private TextView statusLabel;
    private TextView bpmValue;
    private TextView metaLine;
    private TextView summaryLine;
    private WatchChrome.GlassButton guardBtn;
    private float scale;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(WatchStore.THEME_DEEP_SEA, true, Math.max(66, WatchStore.lastBpm(this)));
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setGravity(Gravity.CENTER);
        stack.setPadding(px(64), px(62), px(64), px(58));

        statusLabel = new TextView(this);
        statusLabel.setTextColor(WatchChrome.MINT);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19 * scale);
        statusLabel.setGravity(Gravity.CENTER);
        stack.addView(statusLabel);

        LinearLayout bpmRow = new LinearLayout(this);
        bpmRow.setOrientation(LinearLayout.HORIZONTAL);
        bpmRow.setGravity(Gravity.CENTER | Gravity.BOTTOM);
        LinearLayout.LayoutParams brp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        brp.topMargin = px(8);
        stack.addView(bpmRow, brp);

        bpmValue = new TextView(this);
        bpmValue.setTextColor(Color.WHITE);
        bpmValue.setTextSize(TypedValue.COMPLEX_UNIT_PX, 74 * scale);
        bpmValue.setTypeface(Typeface.DEFAULT_BOLD);
        bpmValue.setIncludeFontPadding(false);
        bpmRow.addView(bpmValue);

        TextView unit = new TextView(this);
        unit.setText(" bpm");
        unit.setTextColor(WatchChrome.SUB);
        unit.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19 * scale);
        unit.setPadding(0, 0, 0, px(12));
        bpmRow.addView(unit);

        metaLine = new TextView(this);
        metaLine.setTextColor(0xffcde8e2);
        metaLine.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        metaLine.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = px(6);
        stack.addView(metaLine, mlp);

        summaryLine = new TextView(this);
        summaryLine.setTextColor(WatchChrome.SUB);
        summaryLine.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        summaryLine.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = px(4);
        slp.bottomMargin = px(22);
        stack.addView(summaryLine, slp);

        // Single clean action row: Guardian Toggle + Settings
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        guardBtn = new WatchChrome.GlassButton(
            this, scale, "开启守护", 0xff8df4d4, 0xff54d8b1, 0x66ffffff, 0xff051513, 20);
        guardBtn.setLayoutParams(new LinearLayout.LayoutParams(px(142), px(48)));
        guardBtn.setOnClickListener(v -> toggleGuardian());
        btnRow.addView(guardBtn);

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(px(12), 1));
        btnRow.addView(gap);

        WatchChrome.GlassButton settingsBtn = new WatchChrome.GlassButton(
            this, scale, "设置", 0x20ffffff, 0x0affffff, 0x38ffffff, 0xffe4f5f1, 20);
        settingsBtn.setLayoutParams(new LinearLayout.LayoutParams(px(108), px(48)));
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        btnRow.addView(settingsBtn);

        stack.addView(btnRow);

        root.addView(stack, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
        handlePreviewIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePreviewIntent(intent);
    }

    private void handlePreviewIntent(Intent intent) {
        if (intent == null) return;
        String demoTheme = intent.getStringExtra("demo_theme");
        if (demoTheme == null || demoTheme.isEmpty()) return;
        intent.removeExtra("demo_theme");
        boolean dual = intent.getBooleanExtra("demo_dual", WatchStore.THEME_DEEP_SEA.equals(demoTheme));
        WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, demoTheme);
        String kicker = dual ? "108 bpm · 你坐着没动，心跳却快了" : "知我 · " + WatchStore.themeName(demoTheme);
        CardNotifier.showCard(this, demoTheme, kicker, q.id, q.text, q.author, dual ? 108 : 72, dual, true);
    }

    private void toggleGuardian() {
        if (GuardianService.alive || WatchStore.isGuardianEnabled(this)) {
            GuardianService.stopGuardian(this);
            backdrop.burst(0.5f, 0.62f, 0xff9bbdb6, 16);
            refreshUi();
            return;
        }
        boolean needBody = checkSelfPermission(Manifest.permission.BODY_SENSORS)
            != PackageManager.PERMISSION_GRANTED;
        boolean needNotify = Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;
        if (needBody || needNotify) {
            String[] perms = (needBody && needNotify)
                ? new String[] { Manifest.permission.BODY_SENSORS, Manifest.permission.POST_NOTIFICATIONS }
                : needBody
                    ? new String[] { Manifest.permission.BODY_SENSORS }
                    : new String[] { Manifest.permission.POST_NOTIFICATIONS };
            requestPermissions(perms, REQ_GUARD_PERMS);
            return;
        }
        GuardianService.startGuardian(this);
        backdrop.burst(0.5f, 0.62f, WatchChrome.MINT, 26);
        refreshUi();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code == REQ_GUARD_PERMS) {
            if (checkSelfPermission(Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED) {
                GuardianService.startGuardian(this);
                backdrop.burst(0.5f, 0.62f, WatchChrome.MINT, 26);
            } else {
                metaLine.setText("需授权身体传感器");
            }
            refreshUi();
        }
    }

    private void refreshUi() {
        boolean running = GuardianService.alive && WatchStore.isGuardianEnabled(this);
        int bpm = WatchStore.lastBpm(this);
        statusLabel.setText(running ? "● 知我 · 守护中" : "○ 知我 · 未开启");
        statusLabel.setTextColor(running ? WatchChrome.MINT : WatchChrome.SUB);
        bpmValue.setText(bpm > 0 ? String.valueOf(bpm) : "--");
        metaLine.setText(running ? WatchStore.lastMotionLabel(this) : "点左侧开启心率守护");
        summaryLine.setText("阈值 > " + WatchStore.hrThreshold(this)
            + " · 停留 " + (WatchStore.cardTimeoutSeconds(this) <= 0 ? "手动" : WatchStore.cardTimeoutSeconds(this) + "s")
            + " · 今日 " + WatchStore.todayPushCount(this) + " 次");
        if (running) {
            guardBtn.setText("暂停守护");
            guardBtn.setColors(0x28ffffff, 0x10ffffff, 0x5578edc8, WatchChrome.MINT);
        } else {
            guardBtn.setText("开启守护");
            guardBtn.setColors(0xff8df4d4, 0xff54d8b1, 0x66ffffff, 0xff051513);
        }
        backdrop.configure(WatchStore.THEME_DEEP_SEA, true, bpm > 0 ? bpm : 70);
    }

    private final Runnable uiTicker = new Runnable() {
        @Override public void run() {
            refreshUi();
            handler.postDelayed(this, 2500L);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        backdrop.startMotion();
        handler.removeCallbacks(uiTicker);
        handler.post(uiTicker);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(uiTicker);
        backdrop.stopMotion();
        super.onPause();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
