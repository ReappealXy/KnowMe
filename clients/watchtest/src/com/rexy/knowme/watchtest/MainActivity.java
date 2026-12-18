package com.rexy.knowme.watchtest;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.util.Log;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

public final class MainActivity extends Activity {
    private static final int MINT = 0xff78edc8, DARK = 0xff071615;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Dial dial;
    private Button action;
    private TextView more;
    private TextView title, detail, hint;
    private boolean waiting, sentToBack, awaitingFocus;
    private float scale;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        dial = new Dial();
        more = label(87, 27, MINT);
        more.setLayoutParams(position(300, 84, 87));
        more.setText("更多健康测试  ›");
        more.setOnClickListener(v -> {
            if (!HeartTest.running && !waiting)
                startActivity(new Intent(this, ProbeActivity.class));
        });
        title = label(178, 44, Color.WHITE);
        detail = label(237, 27, 0xffd1eae4);
        hint = label(279, 24, 0xffa4c6bf);
        action = new Button(this);
        action.setTextColor(DARK);
        action.setTextSize(TypedValue.COMPLEX_UNIT_PX, 30 * scale);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setPadding(0, 0, 0, 0);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(46 * scale);
        pill.setColor(MINT);
        action.setBackground(pill);
        action.setOnClickListener(v -> toggle());
        dial.addView(action, position(228, 90, 365));
        setContentView(dial);
        dial.post(() -> {
            WindowInsetsController bars = dial.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });
        Log.i(HeartTest.TAG, "UI created");
    }

    private FrameLayout.LayoutParams position(int width, int height, int center) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            Math.round(width * scale), Math.round(height * scale), Gravity.CENTER);
        params.topMargin = Math.round((center - 240) * scale);
        return params;
    }

    private TextView label(int center, int size, int color) {
        TextView text = new TextView(this);
        text.setGravity(Gravity.CENTER);
        text.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale);
        text.setTextColor(color);
        text.setIncludeFontPadding(false);
        text.setSingleLine(true);
        dial.addView(text, position(396, size == 44 ? 90 : 41, center));
        return text;
    }

    private void toggle() {
        if (waiting) return;
        if (HeartTest.running) {
            stopService(new Intent(this, HeartTest.class));
            return;
        }
        if (checkSelfPermission(Manifest.permission.BODY_SENSORS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BODY_SENSORS}, 1);
        } else begin();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code != 1) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
            // The system permission dialog may still own the foreground during this callback.
            awaitingFocus = true;
            resumeAfterPermission();
        } else HeartTest.status = "未授权传感器";
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) resumeAfterPermission();
    }

    private void resumeAfterPermission() {
        if (!awaitingFocus || !hasWindowFocus()) return;
        handler.postDelayed(() -> {
            if (awaitingFocus && hasWindowFocus() && !isFinishing()) {
                awaitingFocus = false;
                begin();
            }
        }, 350);
    }

    private void begin() {
        awaitingFocus = false;
        sentToBack = false;
        waiting = true;
        handler.removeCallbacks(refresh);
        handler.post(refresh);
        try {
            Vibrator vibrator = getSystemService(Vibrator.class);
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(220, VibrationEffect.DEFAULT_AMPLITUDE));
                Log.i(HeartTest.TAG, "vibration requested");
            } else Log.w(HeartTest.TAG, "vibrator unavailable");
        } catch (RuntimeException e) {
            Log.w(HeartTest.TAG, "vibration blocked");
        }
        try {
            startForegroundService(new Intent(this, HeartTest.class));
        } catch (RuntimeException e) {
            HeartTest.status = "无法启动测试";
            Log.w(HeartTest.TAG, "launch blocked: " + e.getClass().getSimpleName());
        }
        handler.postDelayed(() -> waiting = false, 800);
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            boolean active = HeartTest.running;
            more.setText(active ? "知我   /   心率测试" : "更多健康测试  ›");
            more.setEnabled(!active && !waiting);
            int elapsed = active ? HeartTest.elapsed() : 0;
            boolean initial = HeartTest.status.isEmpty();
            boolean firstPhase = elapsed < HeartTest.FOREGROUND_SECONDS;
            dial.setKeepScreenOn(active && firstPhase);
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, (active && HeartTest.bpm > 0 ? 72 : 44) * scale);
            if (active) {
                title.setText(HeartTest.bpm > 0 ? String.valueOf(HeartTest.bpm) : "测量中");
                detail.setText(HeartTest.bpm > 0 ? "次 / 分钟" : "请戴紧手表，保持静止");
                hint.setText(firstPhase ? (HeartTest.FOREGROUND_SECONDS - elapsed) + " 秒后转入后台"
                    : Math.max(0, HeartTest.TOTAL_SECONDS - elapsed) + " 秒后自动结束");
                if (!firstPhase && !sentToBack) {
                    sentToBack = true;
                    Log.i(HeartTest.TAG, "move to background=" + moveTaskToBack(true));
                }
            } else if (initial) {
                title.setText("60 秒测试");
                detail.setText("振动一次，测量心率");
                hint.setText("前台 20 秒 · 后台 40 秒");
            } else {
                title.setText(HeartTest.status);
                detail.setText("前台 " + HeartTest.front + " 次  ·  后台 " + HeartTest.back + " 次");
                hint.setText("非交互状态收到 " + HeartTest.screenOff + " 次");
            }
            action.setText(active ? "停止" : initial ? "开始测试" : "重新测试");
            dial.invalidate();
            if (active || waiting) handler.postDelayed(this, 300);
        }
    };

    @Override protected void onStart() {
        super.onStart();
        HeartTest.setVisible(true);
    }
    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }
    @Override protected void onPause() {
        handler.removeCallbacks(refresh);
        super.onPause();
    }
    @Override protected void onStop() {
        HeartTest.setVisible(false);
        super.onStop();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private final class Dial extends FrameLayout {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        Dial() {
            super(MainActivity.this);
            setBackgroundColor(DARK);
            setWillNotDraw(false);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeWidth(7 * scale);
        }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float x = getWidth() / 2f, y = getHeight() / 2f, radius = scale * 222;
            pen.setColor(0xff1f3d39);
            canvas.drawCircle(x, y, radius, pen);
            pen.setColor(MINT);
            float span = HeartTest.running ? 360f * HeartTest.elapsed() / HeartTest.TOTAL_SECONDS : 26;
            canvas.drawArc(x-radius, y-radius, x+radius, y+radius,
                HeartTest.running ? -90 : -103, span, false, pen);
        }
    }
}
