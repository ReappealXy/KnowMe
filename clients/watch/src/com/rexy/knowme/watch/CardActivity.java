package com.rexy.knowme.watch;

import android.app.Activity;
import android.app.NotificationManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen 480x480 living healing card (strict circular safe zone).
 * - Auto-dismisses after WatchStore.cardTimeoutSeconds() (default 10s) if untouched,
 *   returning cleanly to the previous screen/watchface while keeping the quote in the status bar.
 * - Any user interaction cancels auto-dismiss; explicit close clears the notification.
 */
public final class CardActivity extends Activity {
    static final String EXTRA_THEME = "theme";
    static final String EXTRA_KICKER = "kicker";
    static final String EXTRA_QUOTE_ID = "quote_id";
    static final String EXTRA_QUOTE = "quote";
    static final String EXTRA_AUTHOR = "author";
    static final String EXTRA_BPM = "bpm";
    static final String EXTRA_DUAL_MOOD = "dual_mood";
    static final String EXTRA_FROM_BG = "from_bg";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AmbientBackdropView backdrop;
    private TextView kickerView;
    private LinearLayout quoteLinesBox;
    private TextView authorView;
    private LinearLayout actionRow;
    private TextView footHint;
    private FrameLayout breathOverlay;
    private View breathOrb;
    private TextView breathLabel;
    private TextView breathSec;

    private float scale;
    private String currentTheme;
    private String currentKicker;
    private String currentQuoteId;
    private String currentQuoteText;
    private String currentAuthor;
    private boolean dualMood;
    private boolean liked;
    private boolean userInteracted;
    private int triggerBpm;
    private int autoCloseRemain;
    private List<WatchStore.Quote> themePool = new ArrayList<>();
    private int poolIndex;
    private long lastCrownSwitchMs;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;

        currentTheme = getIntent().getStringExtra(EXTRA_THEME);
        if (currentTheme == null) currentTheme = WatchStore.THEME_DEEP_SEA;
        currentKicker = getIntent().getStringExtra(EXTRA_KICKER);
        if (currentKicker == null || currentKicker.isEmpty()) {
            currentKicker = "知我 · " + WatchStore.themeName(currentTheme);
        }
        currentQuoteId = getIntent().getStringExtra(EXTRA_QUOTE_ID);
        currentQuoteText = getIntent().getStringExtra(EXTRA_QUOTE);
        currentAuthor = getIntent().getStringExtra(EXTRA_AUTHOR);
        if (currentQuoteText == null || currentQuoteText.isEmpty()) {
            WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, currentTheme);
            currentQuoteText = q.text;
            currentAuthor = q.author;
            currentQuoteId = q.id;
        }
        if (currentAuthor == null) currentAuthor = "";
        triggerBpm = getIntent().getIntExtra(EXTRA_BPM, 72);
        dualMood = getIntent().getBooleanExtra(EXTRA_DUAL_MOOD, false);

        rebuildThemePool(currentTheme);

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(currentTheme, false, triggerBpm > 0 ? triggerBpm : 72);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Strict circular safe-zone container (avoids any edge/arc clipping on 480x480)
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        content.setPadding(px(62), px(62), px(62), px(58));

        kickerView = new TextView(this);
        kickerView.setText(currentKicker);
        kickerView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * scale);
        kickerView.setGravity(Gravity.CENTER);
        kickerView.setSingleLine(true);
        kickerView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        kickerView.setMaxWidth(px(300));
        kickerView.setPadding(px(14), px(5), px(14), px(5));
        content.addView(kickerView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        quoteLinesBox = new LinearLayout(this);
        quoteLinesBox.setOrientation(LinearLayout.VERTICAL);
        quoteLinesBox.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = px(16);
        qlp.bottomMargin = px(8);
        content.addView(quoteLinesBox, qlp);

        authorView = new TextView(this);
        authorView.setTextColor(0x99ffffff);
        authorView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        authorView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.bottomMargin = px(18);
        content.addView(authorView, alp);

        actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);
        content.addView(actionRow);

        footHint = new TextView(this);
        footHint.setTextColor(0x66ffffff);
        footHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14 * scale);
        footHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = px(12);
        content.addView(footHint, hlp);

        root.addView(content, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        buildBreathingOverlay(root);

        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
            backdrop.burst(0.5f, 0.5f, themeAccent(currentTheme), 18);
        });

        applyThemeStyling();
        renderQuoteLines(currentQuoteText, currentAuthor);
        rebuildActionButtons();
        startAutoDismissTimer();
    }

    private void startAutoDismissTimer() {
        handler.removeCallbacks(autoDismissTick);
        int secs = WatchStore.cardTimeoutSeconds(this);
        if (secs <= 0 || userInteracted) {
            updateDefaultFootHint();
            return;
        }
        autoCloseRemain = secs;
        handler.post(autoDismissTick);
    }

    private void markInteracted() {
        if (!userInteracted) {
            userInteracted = true;
            handler.removeCallbacks(autoDismissTick);
            updateDefaultFootHint();
        }
    }

    private final Runnable autoDismissTick = new Runnable() {
        @Override public void run() {
            if (userInteracted || isFinishing() || isDestroyed()) return;
            if (autoCloseRemain <= 0) {
                dismissToStatusBar();
                return;
            }
            footHint.setText(autoCloseRemain + "s 后收入状态栏");
            autoCloseRemain--;
            handler.postDelayed(this, 1000L);
        }
    };

    private void dismissToStatusBar() {
        handler.removeCallbacksAndMessages(null);
        // Keep the unread card quietly in status bar so the user can still view it later
        CardNotifier.keepInStatusBar(
            this, currentTheme, currentKicker, currentQuoteId,
            currentQuoteText, currentAuthor, triggerBpm, dualMood);
        finishAndRemoveTask();
    }

    private void updateDefaultFootHint() {
        if (footHint == null) return;
        footHint.setText(dualMood ? "告诉我此刻心情" : "旋表冠切句");
    }

    private void rebuildThemePool(String theme) {
        themePool.clear();
        List<WatchStore.Quote> all = WatchStore.loadQuotes(this);
        for (WatchStore.Quote q : all) {
            if (theme.equals(q.theme)) themePool.add(q);
        }
        if (themePool.isEmpty()) themePool.addAll(all);
        poolIndex = 0;
    }

    private void applyThemeStyling() {
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(28 * scale);
        if (WatchStore.THEME_MIDNIGHT.equals(currentTheme)) {
            pill.setColor(0x267891e6);
            pill.setStroke(px(1), 0x559fb7ff);
            kickerView.setTextColor(0xffc6d5ff);
        } else if (WatchStore.THEME_SUNSET.equals(currentTheme)) {
            pill.setColor(0x26ffa050);
            pill.setStroke(px(1), 0x55ffb673);
            kickerView.setTextColor(0xffffd6ad);
        } else if (WatchStore.THEME_GOLD.equals(currentTheme)) {
            pill.setColor(0x1ce6c98a);
            pill.setStroke(px(1), 0x66e6c98a);
            kickerView.setTextColor(0xfff0d9a3);
        } else {
            pill.setColor(0x1f78edc8);
            pill.setStroke(px(1), 0x5578edc8);
            kickerView.setTextColor(0xff9cf6db);
        }
        kickerView.setBackground(pill);
    }

    private void renderQuoteLines(String text, String author) {
        currentQuoteText = text;
        currentAuthor = author != null ? author : "";
        quoteLinesBox.removeAllViews();

        String[] lines = text.split("\n");
        int totalChars = text.replace("\n", "").length();
        float fontPx = totalChars <= 16 ? 29f : (totalChars <= 26 ? 25f : 22f);

        for (int i = 0; i < lines.length; i++) {
            TextView tv = new TextView(this);
            tv.setText(lines[i]);
            tv.setTextColor(Color.WHITE);
            tv.setTypeface(WatchStore.resolveTypeface(this, true));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontPx * scale);
            tv.setGravity(Gravity.CENTER);
            tv.setLineSpacing(px(5), 1f);
            tv.setAlpha(0f);
            tv.setTranslationY(20f * scale);
            tv.setScaleX(0.95f);
            tv.setScaleY(0.95f);
            quoteLinesBox.addView(tv);
            tv.animate()
                .alpha(1f)
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(i * 110L)
                .setDuration(480L)
                .setInterpolator(new OvershootInterpolator(1.04f))
                .start();
        }

        if (currentAuthor.isEmpty()) {
            authorView.setVisibility(View.GONE);
        } else {
            authorView.setVisibility(View.VISIBLE);
            authorView.setText("—— " + currentAuthor);
        }
    }

    private void rebuildActionButtons() {
        actionRow.removeAllViews();
        if (dualMood) {
            WatchChrome.GlassButton happyBtn = new WatchChrome.GlassButton(
                this, scale, "✨ 很开心", 0x33e6c98a, 0x1ae6c98a, 0x99e6c98a, 0xfff7e6bc, 19);
            happyBtn.setPadding(px(18), px(10), px(18), px(10));
            happyBtn.setOnClickListener(v -> {
                markInteracted();
                switchToHappyBranch();
            });

            WatchChrome.GlassButton tiredBtn = new WatchChrome.GlassButton(
                this, scale, "🫂 呼口气", 0xff8df4d4, 0xff54d8b1, 0x66ffffff, 0xff051513, 19);
            tiredBtn.setPadding(px(18), px(10), px(18), px(10));
            tiredBtn.setOnClickListener(v -> {
                markInteracted();
                backdrop.burst(0.5f, 0.72f, 0xff78edc8, 32);
                openBreathingOrb();
            });

            actionRow.addView(happyBtn);
            View gap = new View(this);
            gap.setLayoutParams(new LinearLayout.LayoutParams(px(10), 1));
            actionRow.addView(gap);
            actionRow.addView(tiredBtn);
            return;
        }

        String mainLabel = WatchStore.THEME_DEEP_SEA.equals(currentTheme) ? "呼出一口气"
            : WatchStore.THEME_MIDNIGHT.equals(currentTheme) ? "准备睡了"
            : WatchStore.THEME_GOLD.equals(currentTheme) ? "下一句" : "收到了";

        int f1 = 0xff8cf3d3, f2 = 0xff5adcb5, st = 0x55ffffff, tc = 0xff051513;
        if (WatchStore.THEME_MIDNIGHT.equals(currentTheme)) {
            f1 = 0x448ca5f5; f2 = 0x266278c9; st = 0x88b4c9ff; tc = 0xffeef3ff;
        } else if (WatchStore.THEME_SUNSET.equals(currentTheme)) {
            f1 = 0xffdb8849; f2 = 0xffb8612b; st = 0x55ffd0a3; tc = 0xfffff6ee;
        } else if (WatchStore.THEME_GOLD.equals(currentTheme)) {
            f1 = 0x22e6c98a; f2 = 0x10e6c98a; st = 0xa8e6c98a; tc = 0xfff5e2b5;
        }

        WatchChrome.GlassButton mainBtn = new WatchChrome.GlassButton(
            this, scale, mainLabel, f1, f2, st, tc, 20);
        mainBtn.setPadding(px(24), px(10), px(24), px(10));
        mainBtn.setOnClickListener(v -> {
            markInteracted();
            backdrop.burst(0.5f, 0.74f, themeAccent(currentTheme), 28);
            if (WatchStore.THEME_DEEP_SEA.equals(currentTheme)) {
                openBreathingOrb();
            } else if (WatchStore.THEME_GOLD.equals(currentTheme)) {
                nextQuoteWithAnim(1);
            } else {
                handler.postDelayed(this::closeCardAndClearNotification, 300L);
            }
        });
        actionRow.addView(mainBtn);

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(px(10), 1));
        actionRow.addView(gap);

        WatchChrome.GlassButton likeBtn = new WatchChrome.GlassButton(
            this, scale, liked ? "♥" : "♡", 0x1effffff, 0x0cffffff, 0x33ffffff,
            liked ? 0xffff7c9c : 0xffd7ebe6, 20);
        likeBtn.setLayoutParams(new LinearLayout.LayoutParams(px(44), px(44)));
        likeBtn.setOnClickListener(v -> {
            markInteracted();
            if (currentQuoteId != null) liked = WatchStore.toggleFavorite(this, currentQuoteId);
            else liked = !liked;
            likeBtn.setText(liked ? "♥" : "♡");
            likeBtn.setColors(
                liked ? 0x30ff7c9c : 0x1effffff,
                liked ? 0x16ff7c9c : 0x0cffffff,
                liked ? 0x88ff7c9c : 0x33ffffff,
                liked ? 0xffff7c9c : 0xffd7ebe6);
            if (liked) backdrop.burst(0.66f, 0.74f, 0xffff7c9c, 24);
        });
        actionRow.addView(likeBtn);
    }

    private void switchToHappyBranch() {
        dualMood = false;
        currentTheme = WatchStore.THEME_GOLD;
        rebuildThemePool(currentTheme);
        backdrop.configure(currentTheme, false, 72);
        backdrop.burst(0.5f, 0.5f, 0xffe6c98a, 34);
        currentKicker = "✨ 此刻高光";
        kickerView.setText(currentKicker);
        applyThemeStyling();
        WatchStore.Quote q = WatchStore.pickQuoteForTheme(this, WatchStore.THEME_GOLD);
        currentQuoteId = q.id;
        renderQuoteLines(q.text, q.author);
        rebuildActionButtons();
    }

    private void nextQuoteWithAnim(int dir) {
        if (themePool.isEmpty()) return;
        markInteracted();
        poolIndex = (poolIndex + dir + themePool.size()) % themePool.size();
        WatchStore.Quote q = themePool.get(poolIndex);
        currentQuoteId = q.id;
        WatchChrome.tickHaptic(quoteLinesBox, false);
        quoteLinesBox.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(140)
            .withEndAction(() -> {
                quoteLinesBox.setAlpha(1f);
                quoteLinesBox.setScaleX(1f);
                quoteLinesBox.setScaleY(1f);
                renderQuoteLines(q.text, q.author);
            }).start();
    }

    private void buildBreathingOverlay(FrameLayout root) {
        breathOverlay = new FrameLayout(this);
        breathOverlay.setBackgroundColor(0xf4031011);
        breathOverlay.setVisibility(View.GONE);
        breathOverlay.setAlpha(0f);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(px(56), px(56), px(56), px(56));

        breathOrb = new View(this);
        GradientDrawable orbBg = new GradientDrawable();
        orbBg.setShape(GradientDrawable.OVAL);
        orbBg.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        orbBg.setGradientRadius(88f * scale);
        orbBg.setColors(new int[] { 0xe8a4ffe4, 0x664ad4b2, 0x10105e58 });
        breathOrb.setBackground(orbBg);
        box.addView(breathOrb, new LinearLayout.LayoutParams(px(150), px(150)));

        breathLabel = new TextView(this);
        breathLabel.setText("慢慢吸气");
        breathLabel.setTextColor(0xffe8fff8);
        breathLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        breathLabel.setTypeface(WatchStore.resolveTypeface(this, true));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.topMargin = px(22);
        box.addView(breathLabel, llp);

        breathSec = new TextView(this);
        breathSec.setText("4 秒");
        breathSec.setTextColor(WatchChrome.MINT);
        breathSec.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = px(4);
        box.addView(breathSec, slp);

        WatchChrome.GlassButton doneBtn = new WatchChrome.GlassButton(
            this, scale, "好了，回表盘", 0x20ffffff, 0x0dffffff, 0x38ffffff, 0xffcbe8e1, 17);
        doneBtn.setPadding(px(22), px(9), px(22), px(9));
        doneBtn.setOnClickListener(v -> closeCardAndClearNotification());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = px(18);
        box.addView(doneBtn, blp);

        breathOverlay.addView(box, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(breathOverlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void openBreathingOrb() {
        breathOverlay.setVisibility(View.VISIBLE);
        breathOverlay.animate().alpha(1f).setDuration(320).start();
        runBreathPhase(0);
    }

    private void runBreathPhase(int phaseIdx) {
        if (isFinishing() || isDestroyed()) return;
        final String[] names = { "慢慢吸气", "轻轻屏住", "缓缓呼出" };
        final int[] secs = { 4, 3, 6 };
        final float[] scales = { 1.22f, 1.26f, 0.64f };
        if (phaseIdx >= names.length) {
            closeCardAndClearNotification();
            return;
        }
        breathLabel.setText(names[phaseIdx]);
        breathOrb.animate()
            .scaleX(scales[phaseIdx]).scaleY(scales[phaseIdx])
            .setDuration(secs[phaseIdx] * 1000L)
            .setInterpolator(new DecelerateInterpolator())
            .start();
        gentleBreathTick(phaseIdx == 2);
        tickBreathCountdown(phaseIdx, secs[phaseIdx]);
    }

    private void tickBreathCountdown(int phaseIdx, int remain) {
        if (isFinishing() || isDestroyed()) return;
        breathSec.setText(remain + " 秒");
        if (remain <= 1) {
            handler.postDelayed(() -> runBreathPhase(phaseIdx + 1), 1000L);
        } else {
            handler.postDelayed(() -> tickBreathCountdown(phaseIdx, remain - 1), 1000L);
        }
    }

    private void gentleBreathTick(boolean exhale) {
        try {
            Vibrator v = getSystemService(Vibrator.class);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createPredefined(
                    exhale ? VibrationEffect.EFFECT_DOUBLE_CLICK : VibrationEffect.EFFECT_TICK));
            }
        } catch (RuntimeException ignored) {}
    }

    private void closeCardAndClearNotification() {
        handler.removeCallbacksAndMessages(null);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(CardNotifier.NOTIFY_ID);
        finishAndRemoveTask();
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (!dualMood && breathOverlay.getVisibility() != View.VISIBLE
                && event != null && event.getAction() == MotionEvent.ACTION_SCROLL) {
            int src = event.getSource();
            if ((src & InputDevice.SOURCE_ROTARY_ENCODER) != 0 || (src & InputDevice.SOURCE_CLASS_POINTER) != 0) {
                float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
                long now = System.currentTimeMillis();
                if (axis != 0f && now - lastCrownSwitchMs > 280L) {
                    lastCrownSwitchMs = now;
                    nextQuoteWithAnim(axis < 0f ? 1 : -1);
                    return true;
                }
            }
        }
        return super.onGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        if (backdrop != null) backdrop.startMotion();
    }

    @Override protected void onPause() {
        if (backdrop != null) backdrop.stopMotion();
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (backdrop != null) backdrop.stopMotion();
        super.onDestroy();
    }

    private int themeAccent(String theme) {
        if (WatchStore.THEME_MIDNIGHT.equals(theme)) return 0xff9fb7ff;
        if (WatchStore.THEME_SUNSET.equals(theme)) return 0xffffb673;
        if (WatchStore.THEME_GOLD.equals(theme)) return 0xffe6c98a;
        return 0xff78edc8;
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
