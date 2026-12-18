package com.rexy.knowme.watchtest;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.PowerManager;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Full-screen Motivation-style card for 480x480 circular watch display. */
public final class CardActivity extends Activity {
    static final String TAG = "KnowMeCard";
    static final String EXTRA_KICKER = "kicker";
    static final String EXTRA_QUOTE = "quote";
    static final String EXTRA_SOURCE = "source";
    static final int NOTIFY_ID = 2026;

    private static final int DARK = 0xff061413;
    private static final int RING_DIM = 0xff193532;
    private static final int MINT = 0xff78edc8;
    private static final int SUB = 0xff9bc2b9;

    private float scale;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        String kicker = getIntent().getStringExtra(EXTRA_KICKER);
        String quote = getIntent().getStringExtra(EXTRA_QUOTE);
        String source = getIntent().getStringExtra(EXTRA_SOURCE);
        if (kicker == null || kicker.isEmpty()) kicker = "知我 · 此刻";
        if (quote == null || quote.isEmpty()) {
            quote = "心跳快了一点，\n先松开肩膀，\n慢慢呼一口气。";
        }

        CardDial root = new CardDial();

        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setGravity(Gravity.CENTER);
        int side = px(58);
        stack.setPadding(side, px(64), side, px(54));

        TextView kickerView = new TextView(this);
        kickerView.setText(kicker);
        kickerView.setTextColor(MINT);
        kickerView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * scale);
        kickerView.setGravity(Gravity.CENTER);
        stack.addView(kickerView);

        TextView quoteView = new TextView(this);
        quoteView.setText(quote);
        quoteView.setTextColor(Color.WHITE);
        quoteView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * scale);
        quoteView.setTypeface(Typeface.DEFAULT_BOLD);
        quoteView.setGravity(Gravity.CENTER);
        quoteView.setLineSpacing(px(8), 1f);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = px(22);
        qlp.bottomMargin = px(28);
        stack.addView(quoteView, qlp);

        Button dismiss = new Button(this);
        dismiss.setText("收到了");
        dismiss.setAllCaps(false);
        dismiss.setTextColor(DARK);
        dismiss.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        dismiss.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(40 * scale);
        pill.setColor(MINT);
        dismiss.setBackground(pill);
        dismiss.setPadding(px(36), px(10), px(36), px(10));
        dismiss.setOnClickListener(v -> {
            cancelNotification();
            finishAndRemoveTask();
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stack.addView(dismiss, blp);

        TextView meta = new TextView(this);
        meta.setText("preview".equals(source) ? "预览卡片" : "后台触发测试卡片");
        meta.setTextColor(SUB);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        meta.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = px(14);
        stack.addView(meta, mlp);

        root.addView(stack, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
        });

        PowerManager pm = getSystemService(PowerManager.class);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        Log.i(TAG, "CardActivity shown source=" + source
            + " interactive=" + (pm != null && pm.isInteractive())
            + " locked=" + (km != null && km.isKeyguardLocked()));
    }

    private void cancelNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIFY_ID);
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }

    private final class CardDial extends FrameLayout {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);

        CardDial() {
            super(CardActivity.this);
            setBackgroundColor(DARK);
            setWillNotDraw(false);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeWidth(6 * scale);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = 224 * scale;
            pen.setColor(RING_DIM);
            canvas.drawCircle(cx, cy, r, pen);
            pen.setColor(MINT);
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -110, 40, false, pen);
        }
    }
}
