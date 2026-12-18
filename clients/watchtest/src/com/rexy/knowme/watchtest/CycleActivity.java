package com.rexy.knowme.watchtest;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** UI for bounded periodic screen-off wakeup & battery drain test on Watch 6 eSIM. */
public final class CycleActivity extends Activity {
    private static final int DARK = 0xff071615;
    private static final int CARD = 0xff102624;
    private static final int MINT = 0xff78edc8;
    private static final int SUB = 0xffa4c6bf;
    private static final int BODY = 0xffd9f0eb;
    private static final int WARN = 0xffffd180;
    private static final int REQ_PERMS = 301;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ScrollView root;
    private TextView statusView;
    private TextView infoView;
    private TextView logView;
    private Button fastBtn;
    private Button longBtn;
    private Button stopBtn;
    private Button exactBtn;
    private float scale;

    private int pendingIntervalMin, pendingRounds;
    private boolean pendingPopup;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        root = new ScrollView(this);
        root.setBackgroundColor(DARK);
        root.setFillViewport(true);
        root.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        content.setPadding(px(48), px(70), px(48), px(74));

        TextView title = new TextView(this);
        title.setText("周期唤醒与耗电测试");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        content.addView(title);
        content.addView(spacer(10));

        statusView = bodyText("", SUB, 20);
        statusView.setGravity(Gravity.CENTER);
        content.addView(statusView);
        content.addView(spacer(14));

        fastBtn = pillButton("快测：每 2 分 × 3 轮（末轮弹卡）", MINT, DARK);
        fastBtn.setOnClickListener(v -> beginWithPermissions(2, 3, true));
        content.addView(fastBtn);
        content.addView(spacer(10));

        longBtn = pillButton("长测：每 10 分 × 6 轮（60 分）", CARD, MINT);
        longBtn.setOnClickListener(v -> beginWithPermissions(10, 6, true));
        content.addView(longBtn);
        content.addView(spacer(10));

        stopBtn = pillButton("立即停止测试", CARD, WARN);
        stopBtn.setOnClickListener(v -> {
            CycleProbe.stop(this, "已手动停止");
            refreshUi();
        });
        content.addView(stopBtn);
        content.addView(spacer(10));

        exactBtn = pillButton("检查精确闹钟设置", CARD, WARN);
        exactBtn.setOnClickListener(v -> openExactAlarmSettings());
        content.addView(exactBtn);
        content.addView(spacer(14));

        infoView = cardBox("");
        content.addView(infoView);
        content.addView(spacer(14));

        logView = cardBox("");
        content.addView(logView);
        content.addView(spacer(14));

        Button backBtn = pillButton("返回", CARD, BODY);
        backBtn.setOnClickListener(v -> finish());
        content.addView(backBtn);

        root.addView(content, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
        WatchUi.enableRotaryScroll(root);

        refreshUi();
        Log.i(CycleProbe.TAG, "CycleActivity created");
    }

    private void beginWithPermissions(int intervalMin, int rounds, boolean popupOnLast) {
        pendingIntervalMin = intervalMin;
        pendingRounds = rounds;
        pendingPopup = popupOnLast;

        boolean needBody = checkSelfPermission(Manifest.permission.BODY_SENSORS)
            != PackageManager.PERMISSION_GRANTED;
        boolean needNotify = Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED;

        if (needBody || needNotify) {
            String[] req;
            if (needBody && needNotify) {
                req = new String[] {
                    Manifest.permission.BODY_SENSORS, Manifest.permission.POST_NOTIFICATIONS
                };
            } else if (needBody) {
                req = new String[] { Manifest.permission.BODY_SENSORS };
            } else {
                req = new String[] { Manifest.permission.POST_NOTIFICATIONS };
            }
            requestPermissions(req, REQ_PERMS);
            return;
        }
        launchCycle();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code == REQ_PERMS) {
            launchCycle();
        }
    }

    private void launchCycle() {
        CycleProbe.start(this, pendingIntervalMin, pendingRounds, pendingPopup);
        refreshUi();
        handler.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                moveTaskToBack(true);
            }
        }, 2500L);
    }

    private void openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                .setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (RuntimeException e) {
            Log.w(CycleProbe.TAG, "open exact alarm settings failed");
        }
    }

    private void refreshUi() {
        boolean running = CycleProbe.isRunning(this);
        boolean body = checkSelfPermission(Manifest.permission.BODY_SENSORS)
            == PackageManager.PERMISSION_GRANTED;
        boolean exact = CycleProbe.canExact(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean notify = nm != null && nm.areNotificationsEnabled();
        int batt = CycleProbe.batteryLevel(this);

        statusView.setText(CycleProbe.statusText(this));
        infoView.setText(
            "当前电量    " + batt + "%\n"
            + "轻量服务    " + (CycleService.alive ? "活跃(间歇休眠)" : "未运行") + "\n"
            + "精确闹钟    " + (exact ? "已允许" : "非精确(Doze自动调度)") + "\n"
            + "身体传感器  " + (body ? "已授权" : "未授权") + "\n"
            + "系统通知    " + (notify ? "已开启" : "已关闭")
        );
        logView.setText(CycleProbe.logText(this));

        fastBtn.setEnabled(!running);
        longBtn.setEnabled(!running);
        stopBtn.setVisibility(running ? View.VISIBLE : View.GONE);
        exactBtn.setVisibility(!exact && !running ? View.VISIBLE : View.GONE);
    }

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refreshUi();
            handler.postDelayed(this, 2000L);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        if (root != null) root.requestFocus();
        Log.i(CycleProbe.TAG, "summary | " + CycleProbe.statusText(this)
            + " | " + CycleProbe.logText(this).replace('\n', ';'));
        handler.removeCallbacks(refresher);
        handler.post(refresher);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchUi.handleRotaryMotion(root, event) || super.onGenericMotionEvent(event);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(refresher);
        super.onPause();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }

    private TextView bodyText(String text, int color, int size480) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, size480 * scale);
        tv.setLineSpacing(px(4), 1f);
        return tv;
    }

    private TextView cardBox(String text) {
        TextView tv = bodyText(text, BODY, 19);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(18 * scale);
        bg.setColor(CARD);
        tv.setBackground(bg);
        int pad = px(14);
        tv.setPadding(pad, pad, pad, pad);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private Button pillButton(String label, int bgColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 21 * scale);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(38 * scale);
        bg.setColor(bgColor);
        btn.setBackground(bg);
        btn.setPadding(px(16), px(12), px(16), px(12));
        btn.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return btn;
    }

    private View spacer(int height480) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, px(height480)));
        return v;
    }
}
