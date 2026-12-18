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
import android.widget.ScrollView;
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
    static final String EXTRA_FLOW = "card_flow";
    static final String EXTRA_SCENE = "scene";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AmbientBackdropView backdrop;
    private TextView kickerView;
    private ScrollView reading;
    private LinearLayout quoteLinesBox;
    private TextView authorView;
    private LinearLayout actionRow;
    private TextView footHint;
    private FrameLayout breathOverlay;
    private View breathOrb;
    private TextView breathLabel;
    private TextView breathSec;

    private float scale;
    private WatchPalette palette;
    private String scene;
    private CardFlow flow;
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
        int diameter = Math.min(bounds.width(), bounds.height());
        scale = diameter / 480f;

        scene = getIntent().getStringExtra(EXTRA_SCENE);
        if (scene == null) scene = getIntent().getStringExtra(EXTRA_THEME);
        if (scene == null) scene = WatchStore.THEME_DEEP_SEA;
        // An unread notification may have been created before a global theme change.
        palette = WatchPalette.forTheme(WatchStore.resolveTheme(this, scene));
        String source = getIntent().getStringExtra(EXTRA_FLOW);
        flow = source == null ? CardFlow.PREVIEW : CardFlow.valueOf(source);
        currentKicker = getIntent().getStringExtra(EXTRA_KICKER);
        if (currentKicker == null || currentKicker.isEmpty()) {
            currentKicker = "知我 · " + WatchStore.themeName(palette.id);
        }
        currentQuoteId = getIntent().getStringExtra(EXTRA_QUOTE_ID);
        currentQuoteText = getIntent().getStringExtra(EXTRA_QUOTE);
        currentAuthor = getIntent().getStringExtra(EXTRA_AUTHOR);
        if (currentQuoteText == null || currentQuoteText.isEmpty()) {
            WatchStore.Quote q = WatchStore.peekQuoteForTheme(this, scene);
            currentQuoteText = q.text;
            currentAuthor = q.author;
            currentQuoteId = q.id;
        }
        if (currentAuthor == null) currentAuthor = "";
        triggerBpm = getIntent().getIntExtra(EXTRA_BPM, 72);
        dualMood = getIntent().getBooleanExtra(EXTRA_DUAL_MOOD, false);

        rebuildThemePool(scene);

        FrameLayout root = new FrameLayout(this);
        backdrop = new AmbientBackdropView(this);
        backdrop.configure(palette.id, false, triggerBpm > 0 ? triggerBpm : 72);
        root.addView(backdrop, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Keep the whole interactive surface inside the chord at its top and bottom.
        // Only the background and decorative particles extend to the round bezel.
        int panelHeight = px(RoundScreen.CARD_HEIGHT);
        int panelWidth = RoundScreen.safeWidth(diameter, panelHeight);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        reading = new ScrollView(this);
        reading.setFillViewport(true);
        reading.setOverScrollMode(View.OVER_SCROLL_NEVER);
        reading.setVerticalScrollBarEnabled(true);
        reading.setScrollBarSize(px(3));
        reading.setVerticalFadingEdgeEnabled(true);
        reading.setFadingEdgeLength(px(16));
        reading.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) markInteracted();
            return false;
        });
        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setGravity(Gravity.CENTER);
        copy.setPadding(px(4), px(3), px(4), px(3));
        reading.addView(copy, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        content.addView(reading, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        kickerView = new TextView(this);
        kickerView.setText(currentKicker);
        kickerView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 16 * scale);
        kickerView.setGravity(Gravity.CENTER);
        kickerView.setMaxWidth(panelWidth - px(16));
        kickerView.setPadding(px(14), px(5), px(14), px(5));
        copy.addView(kickerView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        quoteLinesBox = new LinearLayout(this);
        quoteLinesBox.setOrientation(LinearLayout.VERTICAL);
        quoteLinesBox.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = px(8);
        qlp.bottomMargin = px(5);
        copy.addView(quoteLinesBox, qlp);

        authorView = new TextView(this);
        authorView.setTextColor(0x99ffffff);
        authorView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * scale);
        authorView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        copy.addView(authorView, alp);

        actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);
        actionRow.setPadding(px(4), px(3), px(4), px(3));
        LinearLayout.LayoutParams actions = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actions.topMargin = px(6);
        content.addView(actionRow, actions);

        footHint = new TextView(this);
        footHint.setTextColor(0x66ffffff);
        footHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14 * scale);
        footHint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = px(6);
        hlp.bottomMargin = px(4);
        content.addView(footHint, hlp);

        root.addView(content, new FrameLayout.LayoutParams(panelWidth, panelHeight, Gravity.CENTER));

        int breathHeight = px(320);
        buildBreathingOverlay(root, RoundScreen.safeWidth(diameter, breathHeight), breathHeight);

        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
            backdrop.burst(0.5f, 0.5f, palette.accent, 18);
        });

        applyThemeStyling();
        renderQuoteLines(currentQuoteText, currentAuthor);
        rebuildActionButtons();
    }

    private boolean timerStarted;
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && !timerStarted && footHint != null) {
            timerStarted = true;
            startAutoDismissTimer();
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) markInteracted();
        return super.dispatchTouchEvent(event);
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
            footHint.setText(autoCloseRemain + (flow.keepUnread() ? "s 后收入状态栏" : "s 后关闭"));
            autoCloseRemain--;
            handler.postDelayed(this, 1000L);
        }
    };

    private void dismissToStatusBar() {
        handler.removeCallbacksAndMessages(null);
        if (flow.keepUnread()) CardNotifier.keepInStatusBar(this, getIntent());
        else if (flow == CardFlow.DEMO) clearOwnNotification();
        finishAndRemoveTask();
    }

    private void updateDefaultFootHint() {
        if (footHint == null) return;
        if (WatchChrome.scrollMax(reading) > 0) {
            footHint.setText(dualMood ? "上下滚动阅读" : "滚动阅读 · 到底切句");
        } else {
            footHint.setText(dualMood ? "告诉我此刻心情" : "旋表冠切句");
        }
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
        if (WatchStore.THEME_MIDNIGHT.equals(palette.id)) {
            pill.setColor(0x267891e6);
            pill.setStroke(px(1), 0x559fb7ff);
            kickerView.setTextColor(0xffc6d5ff);
        } else if (WatchStore.THEME_SUNSET.equals(palette.id)) {
            pill.setColor(0x26ffa050);
            pill.setStroke(px(1), 0x55ffb673);
            kickerView.setTextColor(0xffffd6ad);
        } else if (WatchStore.THEME_GOLD.equals(palette.id)) {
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

        // Preserve line breaks, but cap the number of animating children for pasted text.
        String[] lines = text.split("\n", 6);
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
            tv.setTranslationY(5f * scale);
            tv.setScaleX(0.95f);
            tv.setScaleY(0.95f);
            quoteLinesBox.addView(tv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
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
        reading.scrollTo(0, 0);
        reading.post(() -> {
            if (userInteracted || WatchStore.cardTimeoutSeconds(this) <= 0) updateDefaultFootHint();
        });
    }

    private void rebuildActionButtons() {
        actionRow.removeAllViews();
        if (dualMood) {
            WatchChrome.GlassButton happyBtn = new WatchChrome.GlassButton(
                this, scale, "✨ 很开心", palette.tint(0x33), palette.tint(0x1a), palette.tint(0x99), palette.body, 19);
            happyBtn.setPadding(px(6), px(12), px(6), px(12));
            happyBtn.setOnClickListener(v -> {
                markInteracted();
                switchToHappyBranch();
            });

            WatchChrome.GlassButton tiredBtn = new WatchChrome.GlassButton(
                this, scale, "🫂 呼口气", palette.light, palette.strong, 0x66ffffff, palette.surface, 19);
            tiredBtn.setPadding(px(6), px(12), px(6), px(12));
            tiredBtn.setOnClickListener(v -> {
                markInteracted();
                backdrop.burst(0.5f, 0.72f, palette.accent, 32);
                openBreathingOrb();
            });

            actionRow.addView(happyBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            View gap = new View(this);
            gap.setLayoutParams(new LinearLayout.LayoutParams(px(10), 1));
            actionRow.addView(gap);
            actionRow.addView(tiredBtn, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            return;
        }

        String mainLabel = WatchStore.THEME_DEEP_SEA.equals(scene) ? "呼出一口气"
            : WatchStore.THEME_MIDNIGHT.equals(scene) ? "准备睡了"
            : WatchStore.THEME_GOLD.equals(scene) ? "下一句" : "收到了";

        int f1 = 0xff8cf3d3, f2 = 0xff5adcb5, st = 0x55ffffff, tc = 0xff051513;
        if (WatchStore.THEME_MIDNIGHT.equals(palette.id)) {
            f1 = 0x448ca5f5; f2 = 0x266278c9; st = 0x88b4c9ff; tc = 0xffeef3ff;
        } else if (WatchStore.THEME_SUNSET.equals(palette.id)) {
            f1 = 0xffdb8849; f2 = 0xffb8612b; st = 0x55ffd0a3; tc = 0xfffff6ee;
        } else if (WatchStore.THEME_GOLD.equals(palette.id)) {
            f1 = 0x22e6c98a; f2 = 0x10e6c98a; st = 0xa8e6c98a; tc = 0xfff5e2b5;
        }

        WatchChrome.GlassButton mainBtn = new WatchChrome.GlassButton(
            this, scale, mainLabel, f1, f2, st, tc, 20);
        mainBtn.setPadding(px(24), px(10), px(24), px(10));
        mainBtn.setOnClickListener(v -> {
            markInteracted();
            backdrop.burst(0.5f, 0.74f, palette.accent, 28);
            if (WatchStore.THEME_DEEP_SEA.equals(scene)) {
                openBreathingOrb();
            } else if (WatchStore.THEME_GOLD.equals(scene)) {
                nextQuoteWithAnim(1);
            } else {
                if (flow.quietOnSleep(WatchStore.THEME_MIDNIGHT.equals(scene))) {
                    WatchStore.quietForNight(this);
                }
                handler.postDelayed(this::closeCardAndClearNotification, 300L);
            }
        });
        actionRow.addView(mainBtn);

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(px(10), 1));
        actionRow.addView(gap);

        WatchChrome.GlassButton likeBtn = new WatchChrome.GlassButton(
            this, scale, liked ? "♥" : "♡", 0x1effffff, 0x0cffffff, 0x33ffffff,
            liked ? 0xffff7c9c : palette.body, 20);
        likeBtn.setLayoutParams(new LinearLayout.LayoutParams(px(48), px(48)));
        likeBtn.setOnClickListener(v -> {
            markInteracted();
            if (currentQuoteId != null) liked = WatchStore.toggleFavorite(this, currentQuoteId);
            else liked = !liked;
            likeBtn.setText(liked ? "♥" : "♡");
            likeBtn.setColors(
                liked ? 0x30ff7c9c : 0x1effffff,
                liked ? 0x16ff7c9c : 0x0cffffff,
                liked ? 0x88ff7c9c : 0x33ffffff,
                liked ? 0xffff7c9c : palette.body);
            if (liked) backdrop.burst(0.66f, 0.74f, 0xffff7c9c, 24);
        });
        actionRow.addView(likeBtn);
    }

    private void switchToHappyBranch() {
        dualMood = false;
        scene = WatchStore.THEME_GOLD;
        palette = WatchPalette.forTheme(WatchStore.resolveTheme(this, scene));
        rebuildThemePool(scene);
        backdrop.configure(palette.id, false, 72);
        backdrop.burst(0.5f, 0.5f, palette.accent, 34);
        currentKicker = flow.preview() ? "预览 · 此刻高光" : "✨ 此刻高光";
        kickerView.setText(currentKicker);
        applyThemeStyling();
        WatchStore.Quote q = flow.preview() ? WatchStore.peekQuoteForTheme(this, scene)
            : WatchStore.pickQuoteForTheme(this, scene);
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
        quoteLinesBox.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(140)
            .withEndAction(() -> {
                quoteLinesBox.setAlpha(1f);
                quoteLinesBox.setScaleX(1f);
                quoteLinesBox.setScaleY(1f);
                renderQuoteLines(q.text, q.author);
            }).start();
    }

    private void buildBreathingOverlay(FrameLayout root, int width, int height) {
        breathOverlay = new FrameLayout(this);
        breathOverlay.setBackgroundColor((palette.surface & 0x00ffffff) | 0xf4000000);
        breathOverlay.setVisibility(View.GONE);
        breathOverlay.setAlpha(0f);
        breathOverlay.setClickable(true);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);

        breathOrb = new View(this);
        GradientDrawable orbBg = new GradientDrawable();
        orbBg.setShape(GradientDrawable.OVAL);
        orbBg.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        orbBg.setGradientRadius(88f * scale);
        orbBg.setColors(new int[] { palette.light, palette.tint(0x66), palette.tint(0x10) });
        breathOrb.setBackground(orbBg);
        // Peak diameter is 150 * 1.26 = 189 px. Reserve room above AND below the orb.
        FrameLayout orbSlot = new FrameLayout(this);
        orbSlot.addView(breathOrb, new FrameLayout.LayoutParams(px(150), px(150), Gravity.CENTER));
        box.addView(orbSlot, new LinearLayout.LayoutParams(px(196), px(196)));

        breathLabel = new TextView(this);
        breathLabel.setText("慢慢吸气");
        breathLabel.setTextColor(palette.body);
        breathLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * scale);
        breathLabel.setGravity(Gravity.CENTER);
        breathLabel.setIncludeFontPadding(false);
        breathLabel.setTypeface(WatchStore.resolveTypeface(this, true));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.topMargin = px(2);
        box.addView(breathLabel, llp);

        breathSec = new TextView(this);
        breathSec.setText("4 秒");
        breathSec.setTextColor(palette.accent);
        breathSec.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * scale);
        breathSec.setIncludeFontPadding(false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = px(2);
        box.addView(breathSec, slp);

        WatchChrome.GlassButton doneBtn = new WatchChrome.GlassButton(
            this, scale, "好了，回表盘", 0x20ffffff, 0x0dffffff, 0x38ffffff, palette.body, 17);
        doneBtn.setPadding(px(22), px(9), px(22), px(9));
        doneBtn.setOnClickListener(v -> closeCardAndClearNotification());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = px(9);
        box.addView(doneBtn, blp);

        breathOverlay.addView(box, new FrameLayout.LayoutParams(width, height, Gravity.CENTER));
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
        final String[] names = { "慢慢吸气", "轻轻屏住", "缓缓呼出", "自然放松" };
        final float[] scales = { 1.22f, 1.26f, 0.64f, 1f };
        if (phaseIdx >= names.length) {
            closeCardAndClearNotification();
            return;
        }
        breathLabel.setText(names[phaseIdx]);
        int seconds = CardFlow.phaseSeconds(phaseIdx);
        breathOrb.animate()
            .scaleX(scales[phaseIdx]).scaleY(scales[phaseIdx])
            .setDuration(seconds * 1000L)
            .setInterpolator(new DecelerateInterpolator())
            .start();
        if (phaseIdx < 3) gentleBreathTick(phaseIdx == 2);
        tickBreathCountdown(phaseIdx, seconds);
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
        if (WatchStore.HAPTIC_SILENT.equals(WatchStore.hapticStyle(this))) return;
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
        clearOwnNotification();
        finishAndRemoveTask();
    }

    private void clearOwnNotification() {
        if (flow != CardFlow.LIVE && flow != CardFlow.DEMO) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(flow == CardFlow.DEMO ? CardNotifier.DEMO_ID : CardNotifier.NOTIFY_ID);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getAction() != MotionEvent.ACTION_SCROLL
                || (!event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
                && (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) == 0)) {
            return super.dispatchGenericMotionEvent(event);
        }
        if (breathOverlay.getVisibility() == View.VISIBLE) return true;
        float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
        if (axis == 0f) axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (axis == 0f) return super.dispatchGenericMotionEvent(event);
        markInteracted();
        int dir = axis < 0f ? 1 : -1;
        long now = android.os.SystemClock.uptimeMillis();
        if (reading.canScrollVertically(dir)) {
            markInteracted();
            lastCrownSwitchMs = now;
            return WatchChrome.handleRotaryScroll(reading, null, event);
        }
        if (!dualMood && now - lastCrownSwitchMs > 280L) {
            lastCrownSwitchMs = now;
            if (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER))
                WatchChrome.crownHaptic(quoteLinesBox, false);
            nextQuoteWithAnim(dir);
        }
        return true;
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

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
