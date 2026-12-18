package com.rexy.knowme.watchtest;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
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

/** Tests whether HyperOS Watch allows full-screen Motivation card popup & vibration from screen-off. */
public final class CardTestActivity extends Activity {
    private static final String TAG = CardActivity.TAG;
    private static final String CHANNEL_ID = "knowme_card_v1";
    private static final int DARK = 0xff071615;
    private static final int CARD = 0xff102624;
    private static final int MINT = 0xff78edc8;
    private static final int SUB = 0xffa4c6bf;
    private static final int BODY = 0xffd9f0eb;
    private static final int WARN = 0xffffd180;
    private static final int REQ_NOTIFY = 201;
    private static final int DELAY_SECONDS = 15;

    private static final Handler SHARED_HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable pendingTrigger;
    private static PowerManager.WakeLock pendingWakeLock;

    private ScrollView root;
    private TextView statusView;
    private TextView permView;
    private Button startBtn;
    private Button fsiBtn;
    private float scale;
    private int countdown;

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
        content.setPadding(px(52), px(70), px(52), px(74));

        TextView title = new TextView(this);
        title.setText("息屏卡片弹窗测试");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 30 * scale);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        content.addView(title);
        content.addView(spacer(10));

        statusView = bodyText("点击下方按钮后，立刻息屏等待 15 秒观察能否自动亮屏弹出大字卡片", SUB, 21);
        statusView.setGravity(Gravity.CENTER);
        content.addView(statusView);
        content.addView(spacer(16));

        startBtn = pillButton("15 秒后息屏弹窗测试", MINT, DARK);
        startBtn.setOnClickListener(v -> onStartTest());
        content.addView(startBtn);
        content.addView(spacer(12));

        Button previewBtn = pillButton("直接预览卡片样式", CARD, MINT);
        previewBtn.setOnClickListener(v -> {
            Intent i = new Intent(this, CardActivity.class)
                .putExtra(CardActivity.EXTRA_SOURCE, "preview");
            startActivity(i);
        });
        content.addView(previewBtn);
        content.addView(spacer(12));

        fsiBtn = pillButton("开启全屏通知权限", CARD, WARN);
        fsiBtn.setOnClickListener(v -> openFullScreenIntentSettings());
        content.addView(fsiBtn);
        content.addView(spacer(16));

        permView = cardBox("");
        content.addView(permView);
        content.addView(spacer(16));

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

        refreshPermissionStatus();
        Log.i(TAG, "CardTestActivity created");
    }

    @Override protected void onResume() {
        super.onResume();
        if (root != null) root.requestFocus();
        refreshPermissionStatus();
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return WatchUi.handleRotaryMotion(root, event) || super.onGenericMotionEvent(event);
    }

    private void onStartTest() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            statusView.setText("请先允许通知权限...");
            Log.i(TAG, "requesting POST_NOTIFICATIONS");
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_NOTIFY);
            return;
        }
        scheduleScreenOffPopup();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code != REQ_NOTIFY) return;
        boolean granted = grants != null && grants.length > 0
            && grants[0] == PackageManager.PERMISSION_GRANTED;
        Log.i(TAG, "POST_NOTIFICATIONS granted=" + granted);
        refreshPermissionStatus();
        if (granted) {
            scheduleScreenOffPopup();
        } else {
            statusView.setText("通知权限被拒绝，无法发送弹窗通知");
        }
    }

    private void scheduleScreenOffPopup() {
        cancelScheduled();
        ensureChannel();

        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null) {
            pendingWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KnowMe:CardTest");
            pendingWakeLock.acquire((DELAY_SECONDS + 10) * 1000L);
        }

        final android.content.Context appCtx = getApplicationContext();
        pendingTrigger = () -> firePopup(appCtx);
        SHARED_HANDLER.postDelayed(pendingTrigger, DELAY_SECONDS * 1000L);

        countdown = DELAY_SECONDS;
        statusView.setText("已开始 15 秒倒计时！\n现在请按表冠回表盘并盖住屏幕息屏");
        startBtn.setEnabled(false);
        Log.i(TAG, "scheduled screen-off popup in " + DELAY_SECONDS + "s canFsi=" + canUseFsi());

        SHARED_HANDLER.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                moveTaskToBack(true);
            }
        }, 2500L);
    }

    private static void firePopup(android.content.Context ctx) {
        postCardNotification(
            ctx,
            "知我 · 息屏弹窗测试",
            "心跳快了一点，\n先松开肩膀，\n慢慢呼一口气。",
            "background_fsi"
        );
        SHARED_HANDLER.postDelayed(CardTestActivity::releaseWakeLock, 5000L);
        pendingTrigger = null;
    }

    static boolean postCardNotification(
            android.content.Context ctx, String kicker, String quote, String source) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "知我文案卡片", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("心率与场景触发的感性短句卡片");
                ch.enableVibration(true);
                ch.setVibrationPattern(new long[] { 0, 90, 90, 140 });
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }
            PowerManager pm = ctx.getSystemService(PowerManager.class);
            boolean interactive = pm != null && pm.isInteractive();
            boolean fsiAllowed = Build.VERSION.SDK_INT < 34 || (nm != null && nm.canUseFullScreenIntent());
            boolean notifyEnabled = nm != null && nm.areNotificationsEnabled();

            Log.i(TAG, "firing popup source=" + source + " interactive=" + interactive
                + " notifyEnabled=" + notifyEnabled + " canFsi=" + fsiAllowed);

            Intent cardIntent = new Intent(ctx, CardActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(CardActivity.EXTRA_KICKER, kicker)
                .putExtra(CardActivity.EXTRA_QUOTE, quote)
                .putExtra(CardActivity.EXTRA_SOURCE, source);

            PendingIntent fullPi = PendingIntent.getActivity(
                ctx, 1, cardIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            if (nm != null) {
                Notification note = new Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(kicker)
                    .setContentText(quote.replace('\n', ' '))
                    .setStyle(new Notification.BigTextStyle().bigText(quote))
                    .setCategory(Notification.CATEGORY_REMINDER)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(fullPi)
                    .setFullScreenIntent(fullPi, true)
                    .build();
                nm.notify(CardActivity.NOTIFY_ID, note);
                Log.i(TAG, "notification posted id=" + CardActivity.NOTIFY_ID);
            }

            try {
                Vibrator vibrator = ctx.getSystemService(Vibrator.class);
                if (vibrator != null && vibrator.hasVibrator()) {
                    vibrator.vibrate(VibrationEffect.createWaveform(new long[] { 0, 90, 90, 140 }, -1));
                    Log.i(TAG, "direct waveform vibration requested");
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "direct vibration blocked: " + e.getClass().getSimpleName());
            }
            return notifyEnabled;
        } catch (RuntimeException e) {
            Log.w(TAG, "postCardNotification error: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private void ensureChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID, "知我文案卡片", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("心率与场景触发的感性短句卡片");
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[] { 0, 90, 90, 140 });
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    private boolean canUseFsi() {
        if (Build.VERSION.SDK_INT < 34) return true;
        NotificationManager nm = getSystemService(NotificationManager.class);
        return nm != null && nm.canUseFullScreenIntent();
    }

    private void openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT < 34) return;
        Intent intent = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
            .setData(Uri.parse("package:" + getPackageName()));
        try {
            if (intent.resolveActivity(getPackageManager()) != null) {
                Log.i(TAG, "opening MANAGE_APP_USE_FULL_SCREEN_INTENT");
                startActivity(intent);
                return;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "open fsi settings failed: " + e.getClass().getSimpleName());
        }
        statusView.setText("系统未提供全屏通知设置页，将直接测试系统默认行为");
        Log.i(TAG, "MANAGE_APP_USE_FULL_SCREEN_INTENT unavailable");
    }

    private void refreshPermissionStatus() {
        boolean notifyPerm = Build.VERSION.SDK_INT < 33
            || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean notifyEnabled = nm != null && nm.areNotificationsEnabled();
        boolean fsi = canUseFsi();

        boolean hasFsiSettings = false;
        if (Build.VERSION.SDK_INT >= 34) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
                .setData(Uri.parse("package:" + getPackageName()));
            hasFsiSettings = intent.resolveActivity(getPackageManager()) != null;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("通知权限    ").append(notifyPerm ? "已授权" : "未授权").append('\n');
        sb.append("系统通知    ").append(notifyEnabled ? "已开启" : "已关闭").append('\n');
        sb.append("全屏通知    ").append(fsi ? "已允许" : "未开启");
        if (!fsi && !hasFsiSettings) sb.append("（无设置页）");
        permView.setText(sb.toString());

        fsiBtn.setVisibility(!fsi && hasFsiSettings ? View.VISIBLE : View.GONE);
        startBtn.setEnabled(pendingTrigger == null);
    }

    private static void cancelScheduled() {
        if (pendingTrigger != null) {
            SHARED_HANDLER.removeCallbacks(pendingTrigger);
            pendingTrigger = null;
        }
        releaseWakeLock();
    }

    private static void releaseWakeLock() {
        if (pendingWakeLock != null) {
            try {
                if (pendingWakeLock.isHeld()) pendingWakeLock.release();
            } catch (RuntimeException ignored) {}
            pendingWakeLock = null;
        }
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
        TextView tv = bodyText(text, BODY, 21);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(20 * scale);
        bg.setColor(CARD);
        tv.setBackground(bg);
        int pad = px(16);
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
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, 23 * scale);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(40 * scale);
        bg.setColor(bgColor);
        btn.setBackground(bg);
        btn.setPadding(px(18), px(12), px(18), px(12));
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
