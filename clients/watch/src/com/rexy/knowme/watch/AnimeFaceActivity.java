package com.rexy.knowme.watch;

import android.app.Activity;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 480x480 animated anime line-art watch face mode inside KnowMe Watch.
 * Hardware-decoded 30fps looping MP4 via TextureView + MediaPlayer.
 * Tap anywhere to show/hide quick controls (Light/Dark invert + Settings/Home).
 * Releases MediaPlayer strictly on onPause() for zero screen-off battery drain.
 */
public final class AnimeFaceActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final String TAG = CardNotifier.TAG;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextureView videoView;
    private View scrimView;
    private TextView timeView;
    private TextView dateHrView;
    private LinearLayout quickBar;
    private WatchChrome.GlassButton modeBtn;

    private MediaPlayer player;
    private Surface videoSurface;
    private float scale;
    private boolean darkInvert;
    private boolean controlsVisible;
    private long lastCrownMs;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.US);
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("M月d日 E", Locale.CHINA);

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Rect bounds = getWindowManager().getCurrentWindowMetrics().getBounds();
        scale = Math.min(bounds.width(), bounds.height()) / 480f;
        darkInvert = WatchStore.animeFaceDark(this);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(darkInvert ? Color.BLACK : Color.WHITE);

        // 1) Full-bleed 480x480 hardware-decoded MP4 video backdrop
        videoView = new TextureView(this);
        videoView.setSurfaceTextureListener(this);
        root.addView(videoView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 2) Soft bottom gradient scrim so time/date/HR stays razor-sharp over line art
        scrimView = new View(this);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, px(176), Gravity.BOTTOM);
        root.addView(scrimView, slp);

        // 3) Clean bottom clock + date + HR overlay (safe circular margins, never blocks eyes/face)
        LinearLayout clockBox = new LinearLayout(this);
        clockBox.setOrientation(LinearLayout.VERTICAL);
        clockBox.setGravity(Gravity.CENTER_HORIZONTAL);
        clockBox.setPadding(px(56), 0, px(56), px(34));

        timeView = new TextView(this);
        timeView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 58 * scale);
        timeView.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        timeView.setIncludeFontPadding(false);
        timeView.setGravity(Gravity.CENTER);
        clockBox.addView(timeView);

        dateHrView = new TextView(this);
        dateHrView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17 * scale);
        dateHrView.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        dateHrView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = px(4);
        clockBox.addView(dateHrView, dlp);

        root.addView(clockBox, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        // 4) Auto-hiding quick action pill bar at top (shown on tap)
        quickBar = new LinearLayout(this);
        quickBar.setOrientation(LinearLayout.HORIZONTAL);
        quickBar.setGravity(Gravity.CENTER);
        quickBar.setAlpha(0f);
        quickBar.setVisibility(View.GONE);
        FrameLayout.LayoutParams qlp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        qlp.topMargin = px(46);

        modeBtn = new WatchChrome.GlassButton(
            this, scale, "黑底反色", 0xcc121d1d, 0xcc0a1212, 0x6678edc8, 0xffeef8f5, 16);
        modeBtn.setPadding(px(16), px(8), px(16), px(8));
        modeBtn.setOnClickListener(v -> {
            toggleDarkInvert();
            scheduleHideControls();
        });
        quickBar.addView(modeBtn);

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(px(8), 1));
        quickBar.addView(gap);

        WatchChrome.GlassButton homeBtn = new WatchChrome.GlassButton(
            this, scale, "知我", 0xcc121d1d, 0xcc0a1212, 0x66ffffff, 0xffeef8f5, 16);
        homeBtn.setPadding(px(16), px(8), px(16), px(8));
        homeBtn.setOnClickListener(v -> {
            startActivity(new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_STAY_HOME, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        });
        quickBar.addView(homeBtn);

        root.addView(quickBar, qlp);

        // Tap anywhere on canvas to toggle quick controls
        root.setClickable(true);
        root.setOnClickListener(v -> {
            if (controlsVisible) {
                hideControls();
            } else {
                showControls();
            }
        });

        setContentView(root);
        root.post(() -> {
            WindowInsetsController bars = root.getWindowInsetsController();
            if (bars != null) bars.hide(WindowInsets.Type.systemBars());
            applyVisualTheme();
        });
        updateClockText();
    }

    private void toggleDarkInvert() {
        darkInvert = !darkInvert;
        WatchStore.setAnimeFaceDark(this, darkInvert);
        WatchChrome.tickHaptic(videoView, false);
        applyVisualTheme();
    }

    private void applyVisualTheme() {
        if (darkInvert) {
            ColorMatrix cm = new ColorMatrix(new float[] {
                -1f,  0f,  0f, 0f, 255f,
                 0f, -1f,  0f, 0f, 255f,
                 0f,  0f, -1f, 0f, 255f,
                 0f,  0f,  0f, 1f,   0f
            });
            Paint p = new Paint();
            p.setColorFilter(new ColorMatrixColorFilter(cm));
            videoView.setLayerType(View.LAYER_TYPE_HARDWARE, p);

            GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { 0x00000000, 0xc8000000, 0xf2000000 });
            scrimView.setBackground(gd);
            timeView.setTextColor(0xfff5fffc);
            dateHrView.setTextColor(WatchStore.appPalette(this).accent);
            modeBtn.setText("白底原画");
        } else {
            videoView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

            GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { 0x00ffffff, 0xd4ffffff, 0xf6ffffff });
            scrimView.setBackground(gd);
            timeView.setTextColor(0xff141618);
            dateHrView.setTextColor(0xff384245);
            modeBtn.setText("黑底反色");
        }
    }

    private void showControls() {
        controlsVisible = true;
        quickBar.setVisibility(View.VISIBLE);
        quickBar.animate().cancel();
        quickBar.animate().alpha(1f).setDuration(220).start();
        scheduleHideControls();
    }

    private void hideControls() {
        controlsVisible = false;
        handler.removeCallbacks(hideControlsTask);
        quickBar.animate().cancel();
        quickBar.animate().alpha(0f).setDuration(240)
            .withEndAction(() -> {
                if (!controlsVisible) quickBar.setVisibility(View.GONE);
            }).start();
    }

    private void scheduleHideControls() {
        handler.removeCallbacks(hideControlsTask);
        handler.postDelayed(hideControlsTask, 3500L);
    }

    private final Runnable hideControlsTask = this::hideControls;

    private final Runnable clockTicker = new Runnable() {
        @Override public void run() {
            updateClockText();
            handler.postDelayed(this, 1000L);
        }
    };

    private void updateClockText() {
        Date now = new Date();
        timeView.setText(timeFmt.format(now));
        int bpm = WatchStore.lastBpm(this);
        String hrPart = bpm > 0 ? ("  ·  ♥ " + bpm) : "";
        dateHrView.setText(dateFmt.format(now) + hrPart);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        videoSurface = new Surface(st);
        startVideoPlayback();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {}

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        releaseVideoPlayback();
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    private void startVideoPlayback() {
        if (videoSurface == null) return;
        releasePlayerOnly();
        try {
            AssetFileDescriptor afd = getResources().openRawResourceFd(R.raw.anime_twintails);
            if (afd == null) return;
            player = new MediaPlayer();
            player.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            player.setSurface(videoSurface);
            player.setLooping(true);
            player.setVolume(0f, 0f);
            player.setOnPreparedListener(mp -> {
                try {
                    mp.start();
                } catch (RuntimeException ignored) {}
            });
            player.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "AnimeFace video start failed: " + e.getClass().getSimpleName());
        }
    }

    private void releasePlayerOnly() {
        if (player != null) {
            try { player.stop(); } catch (RuntimeException ignored) {}
            try { player.release(); } catch (RuntimeException ignored) {}
            player = null;
        }
    }

    private void releaseVideoPlayback() {
        releasePlayerOnly();
        if (videoSurface != null) {
            try { videoSurface.release(); } catch (RuntimeException ignored) {}
            videoSurface = null;
        }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (event != null && event.getAction() == MotionEvent.ACTION_SCROLL) {
            int src = event.getSource();
            if ((src & InputDevice.SOURCE_ROTARY_ENCODER) != 0 || (src & InputDevice.SOURCE_CLASS_POINTER) != 0) {
                long now = System.currentTimeMillis();
                if (now - lastCrownMs > 360L) {
                    lastCrownMs = now;
                    toggleDarkInvert();
                    return true;
                }
            }
        }
        return super.onGenericMotionEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(clockTicker);
        handler.post(clockTicker);
        if (videoSurface != null && player == null) {
            startVideoPlayback();
        } else if (player != null) {
            try { player.start(); } catch (RuntimeException ignored) {}
        }
    }

    @Override protected void onPause() {
        handler.removeCallbacks(clockTicker);
        handler.removeCallbacks(hideControlsTask);
        releasePlayerOnly();
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releaseVideoPlayback();
        super.onDestroy();
    }

    private int px(int base480) {
        return Math.round(base480 * scale);
    }
}
