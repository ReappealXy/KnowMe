package com.rexy.knowme.watchtest;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Foreground-only sensor & Health Connect availability probe UI (480x480 circular dial). */
public final class ProbeActivity extends Activity {
    private static final String TAG = "KnowMeProbe";
    private static final int DARK = 0xff071615;
    private static final int CARD = 0xff102624;
    private static final int MINT = 0xff78edc8;
    private static final int SUB = 0xffa4c6bf;
    private static final int BODY = 0xffd9f0eb;
    private static final int WARN = 0xffffd180;

    private static final int REQ_BODY = 101;
    private static final int REQ_MOTION = 102;
    private static final int REQ_HEALTH = 103;
    private static final int LIVE_DURATION_SECONDS = 30;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private ScrollView root;
    private TextView statusView;
    private TextView permSummaryView;
    private TextView liveResultView;
    private TextView historyResultView;
    private Button primaryBtn;
    private Button historyOnlyBtn;
    private Button manageHealthBtn;

    private float scale;
    private boolean privacyMode;
    private boolean requestingFlow;
    private boolean bodyPrompted, motionPrompted, healthPrompted;
    private boolean historyRunning;

    private LiveProbe liveProbe;
    private long liveStartMs;
    private String lastLiveResult = "尚未检测（开始后前台采样 30 秒）";
    private String lastHistoryResult = "尚未查询（近 7 天每类最多读 1 条）";

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        String action = getIntent() != null ? getIntent().getAction() : null;
        privacyMode = Intent.ACTION_VIEW_PERMISSION_USAGE.equals(action)
            || "android.intent.action.SHOW_PERMISSIONS_RATIONALE".equals(action);

        root = new ScrollView(this);
        root.setBackgroundColor(DARK);
        root.setFillViewport(true);
        root.setVerticalScrollBarEnabled(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        int side = px(52);
        int topBottom = px(74);
        content.setPadding(side, topBottom, side, topBottom);

        if (privacyMode) {
            buildPrivacyUi(content);
        } else {
            buildProbeUi(content);
        }

        root.addView(content, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
        WatchUi.enableRotaryScroll(root);

        Log.i(TAG, "ProbeActivity created privacyMode=" + privacyMode);
        if (!privacyMode) {
            updatePermissionSummary();
            updateButtons();
        }
    }

    private void buildPrivacyUi(LinearLayout content) {
        content.addView(titleText("权限与隐私说明"));
        content.addView(spacer(14));
        content.addView(cardBox(
            "本页面仅用于测试手表传感器信号与 Health Connect 历史接口是否可用。\n\n"
            + "· 实时传感器仅在前台限时 30 秒统计回传状态，不展示或保存原始数值与波形。\n"
            + "· Health Connect 仅查询近 7 天每类最多 1 条记录，只显示“有记录/无记录/未授权/不可用”。\n"
            + "· 不持久存储、不后台常驻、不上传任何健康数据。"));
        content.addView(spacer(22));
        Button close = pillButton("关闭", MINT, DARK);
        close.setOnClickListener(v -> finish());
        content.addView(close);
    }

    private void buildProbeUi(LinearLayout content) {
        content.addView(titleText("健康能力检测"));
        content.addView(spacer(8));

        statusView = bodyText("佩戴稳固后点击开始，逐项授权并检测", SUB, 22);
        statusView.setGravity(Gravity.CENTER);
        content.addView(statusView);
        content.addView(spacer(16));

        primaryBtn = pillButton("开始全面检测", MINT, DARK);
        primaryBtn.setOnClickListener(v -> onPrimaryClick());
        content.addView(primaryBtn);
        content.addView(spacer(12));

        historyOnlyBtn = pillButton("仅查 Health Connect", CARD, MINT);
        historyOnlyBtn.setOnClickListener(v -> startHistoryOnly());
        content.addView(historyOnlyBtn);
        content.addView(spacer(12));

        manageHealthBtn = pillButton("打开系统健康授权", CARD, WARN);
        manageHealthBtn.setOnClickListener(v -> openHealthPermissionSettings());
        content.addView(manageHealthBtn);
        content.addView(spacer(18));

        content.addView(sectionHeader("权限与服务状态"));
        permSummaryView = cardBox("");
        content.addView(permSummaryView);
        content.addView(spacer(16));

        content.addView(sectionHeader("实时传感器（限时 30 秒）"));
        liveResultView = cardBox(lastLiveResult);
        content.addView(liveResultView);
        content.addView(spacer(16));

        content.addView(sectionHeader("Health Connect（近 7 天）"));
        historyResultView = cardBox(lastHistoryResult);
        content.addView(historyResultView);
        content.addView(spacer(16));

        content.addView(sectionHeader("边界说明"));
        content.addView(cardBox(
            "· 仅显示状态，不展示或保存皮温/心电/PPG 数值。\n"
            + "· Health Connect“无记录”不代表硬件不支持。\n"
            + "· 心理压力暂无标准传感器或 Health Connect 记录类型。"));
        content.addView(spacer(20));

        Button backBtn = pillButton("返回心率测试", CARD, BODY);
        backBtn.setOnClickListener(v -> finish());
        content.addView(backBtn);
        content.addView(spacer(12));

        Button cardTestBtn = pillButton("息屏弹窗卡片测试 ›", CARD, MINT);
        cardTestBtn.setOnClickListener(v ->
            startActivity(new Intent(this, CardTestActivity.class)));
        content.addView(cardTestBtn);
        content.addView(spacer(12));

        Button cycleTestBtn = pillButton("周期唤醒与耗电测试 ›", CARD, MINT);
        cycleTestBtn.setOnClickListener(v ->
            startActivity(new Intent(this, CycleActivity.class)));
        content.addView(cycleTestBtn);
    }

    private void onPrimaryClick() {
        if (liveProbe != null) {
            stopLiveProbe("已手动停止检测");
            return;
        }
        if (requestingFlow || historyRunning) return;
        requestingFlow = true;
        bodyPrompted = false;
        motionPrompted = false;
        healthPrompted = false;
        statusView.setText("正在检查并逐项申请权限...");
        updateButtons();
        continuePermissionFlow();
    }

    private void startHistoryOnly() {
        if (liveProbe != null || requestingFlow || historyRunning) return;
        if (!HistoryProbe.isServiceAvailable(this)) {
            runHistoryProbe(false);
            return;
        }
        String[] missing = HistoryProbe.missingPermissions(this);
        if (missing.length > 0) {
            requestingFlow = false;
            statusView.setText("请求 Health Connect 读取权限...");
            updateButtons();
            requestHealthPermissions(missing);
        } else {
            runHistoryProbe(false);
        }
    }

    private void continuePermissionFlow() {
        if (isFinishing() || isDestroyed()) return;

        if (!bodyPrompted && checkSelfPermission(Manifest.permission.BODY_SENSORS)
                != PackageManager.PERMISSION_GRANTED) {
            bodyPrompted = true;
            statusView.setText("步骤 1/3：请授权「身体传感器」");
            Log.i(TAG, "requesting BODY_SENSORS");
            requestPermissions(new String[] { Manifest.permission.BODY_SENSORS }, REQ_BODY);
            return;
        }

        if (!motionPrompted && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                != PackageManager.PERMISSION_GRANTED) {
            motionPrompted = true;
            statusView.setText("步骤 2/3：请授权「身体活动/步数」");
            Log.i(TAG, "requesting ACTIVITY_RECOGNITION");
            requestPermissions(new String[] { Manifest.permission.ACTIVITY_RECOGNITION }, REQ_MOTION);
            return;
        }

        if (!healthPrompted) {
            healthPrompted = true;
            if (HistoryProbe.isServiceAvailable(this)) {
                String[] missing = HistoryProbe.missingPermissions(this);
                if (missing.length > 0) {
                    statusView.setText("步骤 3/3：请授权 Health Connect（" + missing.length + " 项）");
                    requestHealthPermissions(missing);
                    return;
                }
            } else {
                Log.i(TAG, "skip health permission request: service unavailable");
            }
        }

        requestingFlow = false;
        updatePermissionSummary();
        runHistoryProbe(true);
    }

    private void requestHealthPermissions(String[] missing) {
        Log.i(TAG, "requesting health permissions count=" + missing.length);
        try {
            requestPermissions(missing, REQ_HEALTH);
        } catch (RuntimeException e) {
            Log.w(TAG, "health permission request failed: " + e.getClass().getSimpleName());
            updatePermissionSummary();
            if (requestingFlow) {
                handler.postDelayed(this::continuePermissionFlow, 200);
            } else {
                runHistoryProbe(false);
            }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        int granted = 0;
        if (grants != null) {
            for (int g : grants) {
                if (g == PackageManager.PERMISSION_GRANTED) granted++;
            }
        }
        int total = grants != null ? grants.length : 0;
        Log.i(TAG, "permission result code=" + code + " granted=" + granted + "/" + total);
        updatePermissionSummary();

        if (code == REQ_BODY || code == REQ_MOTION) {
            if (requestingFlow) {
                handler.postDelayed(this::continuePermissionFlow, 250);
            }
        } else if (code == REQ_HEALTH) {
            if (requestingFlow) {
                handler.postDelayed(this::continuePermissionFlow, 250);
            } else {
                handler.postDelayed(() -> runHistoryProbe(false), 250);
            }
        }
    }

    private void openHealthPermissionSettings() {
        Intent intent = HistoryProbe.managePermissionsIntent(this);
        if (intent == null) {
            statusView.setText("系统未提供 Health Connect 授权页面");
            return;
        }
        try {
            Log.i(TAG, "launching MANAGE_HEALTH_PERMISSIONS");
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "manage health permissions failed: " + e.getClass().getSimpleName());
            statusView.setText("无法打开系统健康授权页");
        }
    }

    private void runHistoryProbe(boolean thenStartLive) {
        if (isFinishing() || isDestroyed()) return;
        historyRunning = true;
        statusView.setText("正在只读查询 Health Connect（近 7 天）...");
        historyResultView.setText("查询中...");
        updateButtons();
        HistoryProbe.run(this, summary -> {
            historyRunning = false;
            lastHistoryResult = summary;
            historyResultView.setText(summary);
            updatePermissionSummary();
            if (thenStartLive) {
                startLiveProbe();
            } else {
                statusView.setText("Health Connect 查询完成");
                updateButtons();
            }
        });
    }

    private void startLiveProbe() {
        if (isFinishing() || isDestroyed()) return;
        stopLiveProbe(null);
        liveProbe = new LiveProbe(this);
        liveStartMs = SystemClock.elapsedRealtime();
        root.setKeepScreenOn(true);
        lastLiveResult = liveProbe.snapshot();
        liveResultView.setText(lastLiveResult);
        updateButtons();
        handler.removeCallbacks(liveTicker);
        handler.post(liveTicker);
    }

    private final Runnable liveTicker = new Runnable() {
        @Override public void run() {
            if (liveProbe == null) return;
            long elapsedSec = (SystemClock.elapsedRealtime() - liveStartMs) / 1000L;
            long remain = Math.max(0L, LIVE_DURATION_SECONDS - elapsedSec);
            lastLiveResult = liveProbe.snapshot();
            liveResultView.setText(lastLiveResult);
            if (elapsedSec >= LIVE_DURATION_SECONDS) {
                stopLiveProbe("检测完成（实时 30 秒 + 近 7 天历史）");
                return;
            }
            statusView.setText("实时传感器扫描中 · 剩余 " + remain + " 秒（已回传 "
                + liveProbe.receivedCount() + "/" + liveProbe.totalCount() + "）");
            handler.postDelayed(this, 500);
        }
    };

    private void stopLiveProbe(String message) {
        handler.removeCallbacks(liveTicker);
        if (root != null) root.setKeepScreenOn(false);
        if (liveProbe != null) {
            lastLiveResult = liveProbe.stop();
            liveProbe = null;
            if (liveResultView != null) liveResultView.setText(lastLiveResult);
        }
        if (message != null && statusView != null) {
            statusView.setText(message);
        }
        updateButtons();
    }

    private void updatePermissionSummary() {
        if (permSummaryView == null) return;
        boolean body = checkSelfPermission(Manifest.permission.BODY_SENSORS)
            == PackageManager.PERMISSION_GRANTED;
        boolean motion = checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
            == PackageManager.PERMISSION_GRANTED;
        boolean hcAvail = HistoryProbe.isServiceAvailable(this);
        int hcGranted = HistoryProbe.grantedCount(this);
        int hcTotal = HistoryProbe.permissions().length;
        boolean hasManageUi = HistoryProbe.managePermissionsIntent(this) != null;

        StringBuilder sb = new StringBuilder();
        sb.append("身体传感器  ").append(body ? "已授权" : "未授权").append('\n');
        sb.append("活动识别    ").append(motion ? "已授权" : "未授权").append('\n');
        if (!hcAvail) {
            sb.append("Health Connect  服务不可用");
        } else {
            sb.append("Health Connect  已授权 ").append(hcGranted).append('/').append(hcTotal);
            if (!hasManageUi) sb.append("（无系统授权页）");
        }
        permSummaryView.setText(sb.toString());

        if (manageHealthBtn != null) {
            manageHealthBtn.setVisibility(hcAvail && hasManageUi && hcGranted < hcTotal
                ? View.VISIBLE : View.GONE);
        }
    }

    private void updateButtons() {
        if (primaryBtn == null) return;
        boolean liveRunning = liveProbe != null;
        if (liveRunning) {
            primaryBtn.setText("停止实时扫描");
            primaryBtn.setEnabled(true);
            historyOnlyBtn.setEnabled(false);
            if (manageHealthBtn != null) manageHealthBtn.setEnabled(false);
        } else if (requestingFlow || historyRunning) {
            primaryBtn.setText("检测进行中...");
            primaryBtn.setEnabled(false);
            historyOnlyBtn.setEnabled(false);
            if (manageHealthBtn != null) manageHealthBtn.setEnabled(false);
        } else {
            primaryBtn.setText("开始全面检测");
            primaryBtn.setEnabled(true);
            historyOnlyBtn.setEnabled(true);
            if (manageHealthBtn != null) manageHealthBtn.setEnabled(true);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (root != null) root.requestFocus();
        if (!privacyMode) {
            updatePermissionSummary();
            updateButtons();
        }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchUi.handleRotaryMotion(root, event) || super.onGenericMotionEvent(event);
    }

    @Override protected void onStop() {
        if (liveProbe != null) {
            stopLiveProbe("离开页面，已自动停止传感器扫描");
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        stopLiveProbe(null);
        super.onDestroy();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }

    private TextView titleText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 32 * scale);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private TextView sectionHeader(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(MINT);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * scale);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(px(4), 0, px(4), px(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tv.setLayoutParams(lp);
        return tv;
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
        TextView tv = bodyText(text, BODY, 21);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(20 * scale);
        bg.setColor(CARD);
        tv.setBackground(bg);
        int pad = px(16);
        tv.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tv.setLayoutParams(lp);
        return tv;
    }

    private Button pillButton(String label, int bgColor, int textColor) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(40 * scale);
        bg.setColor(bgColor);
        btn.setBackground(bg);
        btn.setPadding(px(20), px(12), px(20), px(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        btn.setLayoutParams(lp);
        return btn;
    }

    private View spacer(int height480) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, px(height480)));
        return v;
    }
}
