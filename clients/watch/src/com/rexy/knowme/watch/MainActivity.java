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
 * KnowMe Watch home screen (480x480 circular safe zone).
 * Shows ONLY the living heart ring, guardian state, live BPM, toggle button, and a single Settings entry.
 */
public final class MainActivity extends Activity {
    static final String EXTRA_STAY_HOME = "stay_home";
    private static final int REQ_GUARD_PERMS = 501;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AmbientBackdropView backdrop;
    private TextView statusLabel;
    private TextView bpmValue;
    private TextView metaLine;
    private TextView summaryLine;
    private WatchChrome.GlassButton guardBtn, settingsBtn;
    private TextView unit;
    private WatchPalette palette;
    private float scale;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (WatchStore.launchAnimeFaceFirst(this)
                && !getIntent().getBooleanExtra(EXTRA_STAY_HOME, false)
                && getIntent().getStringExtra("demo_theme") == null) {
            startActivity(new Intent(this, AnimeFaceActivity.class));
        }
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        palette = WatchStore.appPalette(this);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setGravity(Gravity.CENTER);

        statusLabel = new TextView(this);
        statusLabel.setTextColor(palette.accent);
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

        unit = new TextView(this);
        unit.setText(" bpm");
        unit.setTextColor(palette.muted);
        unit.setTextSize(TypedValue.COMPLEX_UNIT_PX, 19 * scale);
        unit.setPadding(0, 0, 0, px(12));
        bpmRow.addView(unit);

        metaLine = new TextView(this);
        metaLine.setTextColor(palette.body);
        metaLine.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        metaLine.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = px(6);
        stack.addView(metaLine, mlp);

        summaryLine = new TextView(this);
        summaryLine.setTextColor(palette.muted);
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
            this, scale, "开启守护", palette.light, palette.strong, 0x66ffffff, palette.surface, 20);
        guardBtn.setLayoutParams(new LinearLayout.LayoutParams(px(142), px(48)));
        guardBtn.setOnClickListener(v -> toggleGuardian());
        btnRow.addView(guardBtn);

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(px(12), 1));
        btnRow.addView(gap);

        settingsBtn = new WatchChrome.GlassButton(
            this, scale, "设置", palette.tint(0x28), palette.tint(0x10), palette.tint(0x55), palette.body, 20);
        settingsBtn.setLayoutParams(new LinearLayout.LayoutParams(px(108), px(48)));
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        btnRow.addView(settingsBtn);

        stack.addView(btnRow);

        root.addView(stack, WatchChrome.centeredPanel(scale, 300));

        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
        backdrop.configure(palette.id, true, WatchStore.lastBpm(this));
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
        CardNotifier.preview(this, demoTheme, dual, false);
    }

    private void toggleGuardian() {
        if (GuardianService.alive) {
            GuardianService.stopGuardian(this);
            backdrop.burst(0.5f, 0.62f, palette.muted, 16);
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
        startIfAllowed();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code == REQ_GUARD_PERMS) startIfAllowed();
    }

    private boolean bodyAllowed() {
        return checkSelfPermission(Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED;
    }

    private void startIfAllowed() {
        if (bodyAllowed() && CardNotifier.canPost(this)) {
            GuardianService.startGuardian(this);
            backdrop.burst(0.5f, 0.62f, palette.accent, 26);
        }
        refreshUi();
    }

    private void refreshUi() {
        WatchPalette selected = WatchStore.appPalette(this);
        if (selected != palette) {
            palette = selected;
            unit.setTextColor(palette.muted);
            metaLine.setTextColor(palette.body);
            summaryLine.setTextColor(palette.muted);
            settingsBtn.setColors(palette.tint(0x28), palette.tint(0x10), palette.tint(0x55), palette.body);
        }
        boolean body = bodyAllowed();
        boolean notify = CardNotifier.canPost(this);
        if (GuardianService.alive && (!body || !notify)) GuardianService.stopGuardian(this);
        boolean running = GuardianService.alive && WatchStore.isGuardianEnabled(this);
        int bpm = WatchStore.lastBpm(this);
        statusLabel.setText(running ? "● 知我 · 守护中" : "○ 知我 · 未开启");
        statusLabel.setTextColor(running ? palette.accent : palette.muted);
        bpmValue.setText(bpm > 0 ? String.valueOf(bpm) : "--");
        String message = "点左侧开启心率守护";
        if (!body) message = "需授权身体传感器";
        else if (!notify) message = "请开启知我卡片通知";
        else if (running) message = WatchStore.isQuiet(this)
            ? "免打扰中 · 继续测心率" : WatchStore.lastMotionLabel(this);
        metaLine.setText(message);
        summaryLine.setText("阈值 ≥ " + WatchStore.hrThreshold(this)
            + " · 停留 " + (WatchStore.cardTimeoutSeconds(this) <= 0 ? "手动" : WatchStore.cardTimeoutSeconds(this) + "s")
            + " · 今日 " + WatchStore.todayPushCount(this) + " 次");
        if (running) {
            guardBtn.setText("暂停守护");
            guardBtn.setColors(palette.tint(0x28), palette.tint(0x10), palette.tint(0x55), palette.accent);
        } else {
            guardBtn.setText("开启守护");
            guardBtn.setColors(palette.light, palette.strong, 0x66ffffff, palette.surface);
        }
        backdrop.configure(palette.id, true, bpm > 0 ? bpm : 70);
    }

    private final Runnable uiTicker = new Runnable() {
        @Override public void run() {
            refreshUi();
            handler.postDelayed(this, 2500L);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        NightAlarm.schedule(this);
        if (WatchStore.isGuardianEnabled(this) && !GuardianService.alive && bodyAllowed() && CardNotifier.canPost(this)) {
            GuardianService.startGuardian(this);
        }
        backdrop.startMotion();
        handler.removeCallbacks(uiTicker);
        uiTicker.run();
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
