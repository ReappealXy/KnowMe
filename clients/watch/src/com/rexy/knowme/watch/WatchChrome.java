package com.rexy.knowme.watch;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * DawnUI-inspired tactile watch UI primitives:
 * - Left rotary crown scroll with linear-motor SEGMENT_FREQUENT_TICK / EFFECT_TICK haptics
 * - Curved left glowing scrollbar
 * - Squish & spring overshoot toggle switch
 * - Fluid glass pill button with press ripple
 * - Precision instrument dial stepper for HR threshold
 */
final class WatchChrome {
    static final int WARN = 0xffffc982;

    private static long lastTickMs;

    static FrameLayout.LayoutParams centeredPanel(float scale, int height480) {
        int height = Math.round(height480 * scale);
        int width = RoundScreen.safeWidth(Math.round(480 * scale), height);
        return new FrameLayout.LayoutParams(width, height, Gravity.CENTER);
    }

    /** A nested group whose children move separately (font choices or quotes). */
    static final class RowGroup extends LinearLayout {
        RowGroup(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
        }
    }

    static final class RoundList extends ScrollView {
        private final float scale;

        RoundList(Context context, float scale) {
            super(context);
            this.scale = scale;
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            updateRows();
        }

        @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
            super.onScrollChanged(x, y, oldX, oldY);
            updateRows();
        }

        private void updateRows() {
            if (getChildCount() == 0 || getHeight() == 0) return;
            fitRows((LinearLayout) getChildAt(0), -getScrollY() - getHeight() / 2f);
        }

        private void fitRows(LinearLayout rows, float origin) {
            for (int i = 0; i < rows.getChildCount(); i++) {
                View row = rows.getChildAt(i);
                if (row.getVisibility() != VISIBLE || row.getWidth() <= 1) continue;
                float top = origin + row.getTop();
                if (top > getHeight() / 2f) break;
                if (top + row.getHeight() < -getHeight() / 2f) continue;
                if (row instanceof RowGroup) {
                    fitRows((RowGroup) row, top);
                    continue;
                }
                float distance = Math.abs(top + row.getHeight() / 2f);
                if (row.getHeight() > 170 * scale) {
                    // Long custom quotes scroll through a fixed reading window.
                    // Scaling the whole paragraph would shrink it to a dot.
                    int halfWidth = Math.round(144 * scale);
                    int halfHeight = Math.round(140 * scale);
                    int mid = row.getWidth() / 2;
                    row.setClipBounds(new android.graphics.Rect(mid - halfWidth, Math.round(-top) - halfHeight,
                        mid + halfWidth, Math.round(-top) + halfHeight));
                    continue;
                }
                float factor = RoundScreen.rowScale(row.getWidth(), row.getHeight(), distance, scale);
                row.setScaleX(factor);
                row.setScaleY(factor);
                row.setAlpha(Math.max(0f, Math.min(1f, (182f - distance / scale) / 48f)));
            }
        }
    }

    static void attachRoundList(FrameLayout root, ScrollView scroll, LinearLayout content, float scale) {
        boolean list = scroll instanceof RoundList;
        if (list) {
            content.setPadding(0, Math.round(24 * scale), 0, Math.round(76 * scale));
            // Isolate the button press animation from the list's own scale.
            for (int i = 0; i < content.getChildCount(); i++) {
                View child = content.getChildAt(i);
                if (!child.isClickable()) continue;
                LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) child.getLayoutParams();
                FrameLayout slot = new FrameLayout(root.getContext());
                content.removeViewAt(i);
                slot.addView(child, new FrameLayout.LayoutParams(params.width, params.height));
                content.addView(slot, i, params);
            }
        } else {
            int pad = Math.round(12 * scale);
            content.setPadding(0, pad, 0, pad);
        }
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(Math.round((list ? 36 : 24) * scale));
        scroll.addView(content, new ScrollView.LayoutParams(
            ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, list ? new FrameLayout.LayoutParams(
            Math.round(RoundScreen.LIST_WIDTH * scale), Math.round(RoundScreen.LIST_HEIGHT * scale),
            Gravity.CENTER) : centeredPanel(scale, RoundScreen.DIALOG_HEIGHT));
    }

    static void tickHaptic(View v, boolean boundary) {
        if (v == null) return;
        long now = SystemClock.uptimeMillis();
        if (!boundary && now - lastTickMs < 42L) return;
        lastTickMs = now;

        if (boundary) {
            v.performHapticFeedback(HapticFeedbackConstants.REJECT);
        } else if (Build.VERSION.SDK_INT >= 34) {
            v.performHapticFeedback(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK);
        } else {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    static void crownHaptic(View v, boolean boundary) {
        if (WatchStore.crownHapticEnabled(v.getContext())) tickHaptic(v, boundary);
    }

    static void toggleHaptic(View v, boolean on) {
        if (v == null) return;
        int code = Build.VERSION.SDK_INT >= 34
            ? (on ? HapticFeedbackConstants.TOGGLE_ON : HapticFeedbackConstants.TOGGLE_OFF)
            : HapticFeedbackConstants.CONTEXT_CLICK;
        v.performHapticFeedback(code);
    }

    static void enableRotaryScroll(ScrollView scroll, CurvedScrollbarView bar) {
        if (scroll == null) return;
        scroll.setFocusable(true);
        scroll.setFocusableInTouchMode(true);
        scroll.setOnGenericMotionListener((v, event) -> handleRotaryScroll(scroll, bar, event));
        scroll.setOnScrollChangeListener((v, sx, sy, oldX, oldY) -> {
            if (bar != null) bar.syncWith(scroll);
        });
        scroll.requestFocus();
    }

    static boolean handleRotaryScroll(ScrollView scroll, CurvedScrollbarView bar, MotionEvent event) {
        if (scroll == null || event == null) return false;
        if (event.getAction() != MotionEvent.ACTION_SCROLL) return false;
        int src = event.getSource();
        if ((src & InputDevice.SOURCE_ROTARY_ENCODER) == 0 && (src & InputDevice.SOURCE_CLASS_POINTER) == 0) {
            return false;
        }
        float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
        if (axis == 0f) axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (axis == 0f) return false;

        float factor = ViewConfiguration.get(scroll.getContext()).getScaledVerticalScrollFactor();
        if (factor <= 0f) factor = 72f;
        int delta = Math.round(-axis * factor);
        if (delta == 0) delta = axis > 0f ? -16 : 16;

        int before = scroll.getScrollY();
        int max = scrollMax(scroll);
        scroll.scrollBy(0, delta);
        int after = scroll.getScrollY();
        boolean atEdge = after == 0 || after == max;
        if (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER) && after != before)
            crownHaptic(scroll, atEdge);
        if (bar != null) bar.syncWith(scroll);
        return true;
    }

    static int scrollMax(ScrollView scroll) {
        if (scroll == null || scroll.getChildCount() == 0) return 0;
        return Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight());
    }

    /** Left-edge curved glowing scrollbar synced with rotary crown. */
    static final class CurvedScrollbarView extends View {
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcBounds = new RectF();
        private final Handler handler = new Handler(Looper.getMainLooper());
        private float ratio;
        private float thumbSweep = 16f;
        private float alphaAnim;
        private final Runnable fadeOut = () -> animate().alpha(0f).setDuration(360).start();

        CurvedScrollbarView(Context ctx, float scale) {
            super(ctx);
            setAlpha(0f);
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeCap(Paint.Cap.ROUND);
            track.setStrokeWidth(5f * scale);
            track.setColor(0x28ffffff);

            thumb.setStyle(Paint.Style.STROKE);
            thumb.setStrokeCap(Paint.Cap.ROUND);
            thumb.setStrokeWidth(5.5f * scale);
            thumb.setColor(WatchStore.appPalette(ctx).accent);
        }

        void setAccent(int color) {
            thumb.setColor(color);
            invalidate();
        }

        void syncWith(ScrollView scroll) {
            int max = scrollMax(scroll);
            if (max <= 0) return;
            ratio = Math.max(0f, Math.min(1f, scroll.getScrollY() / (float) max));
            float visibleFrac = scroll.getHeight() / (float) Math.max(1, scroll.getChildAt(0).getHeight());
            thumbSweep = Math.max(12f, Math.min(34f, 54f * visibleFrac));
            invalidate();
            handler.removeCallbacks(fadeOut);
            if (alphaAnim < 1f || getAlpha() < 0.9f) {
                alphaAnim = 1f;
                animate().cancel();
                setAlpha(1f);
            }
            handler.postDelayed(fadeOut, 850L);
        }

        @Override protected void onDraw(Canvas canvas) {
            float pad = 16f;
            arcBounds.set(pad, pad, getWidth() - pad, getHeight() - pad);
            // Left arc: 152 deg to 208 deg (span 56 deg)
            canvas.drawArc(arcBounds, 152f, 56f, false, track);
            float start = 208f - thumbSweep - ratio * (56f - thumbSweep);
            canvas.drawArc(arcBounds, start, thumbSweep, false, thumb);
        }
    }

    /** DawnUI-style squish & spring overshoot switch. */
    static final class SpringSwitchView extends View {
        interface OnToggleListener { void onToggle(boolean checked); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float scale;
        private final WatchPalette palette;
        private boolean checked;
        private float progress; // 0..1
        private boolean pressed;
        private ValueAnimator anim;
        private OnToggleListener listener;

        SpringSwitchView(Context ctx, float scale, boolean initial) {
            super(ctx);
            this.scale = scale;
            palette = WatchStore.appPalette(ctx);
            this.checked = initial;
            this.progress = initial ? 1f : 0f;
            setClickable(true);
            setLayoutParams(new FrameLayout.LayoutParams(
                Math.round(62 * scale), Math.round(34 * scale)));
        }

        void setOnToggleListener(OnToggleListener l) { this.listener = l; }
        boolean isChecked() { return checked; }

        void setChecked(boolean value, boolean notify) {
            if (checked == value) return;
            checked = value;
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(progress, checked ? 1f : 0f);
            anim.setDuration(380);
            anim.setInterpolator(new OvershootInterpolator(1.35f));
            anim.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
            toggleHaptic(this, checked);
            if (notify && listener != null) listener.onToggle(checked);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                pressed = true;
                invalidate();
                return true;
            } else if (e.getAction() == MotionEvent.ACTION_UP) {
                pressed = false;
                setChecked(!checked, true);
                invalidate();
                return true;
            } else if (e.getAction() == MotionEvent.ACTION_CANCEL) {
                pressed = false;
                invalidate();
            }
            return super.onTouchEvent(e);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            float p = Math.max(0f, Math.min(1f, progress));
            rect.set(1, 1, w - 1, h - 1);
            int bg = blendColor(0x28ffffff, palette.strong, p);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            c.drawRoundRect(rect, r, r, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * scale);
            paint.setColor(blendColor(0x30ffffff, palette.tint(0xaa), p));
            c.drawRoundRect(rect, r, r, paint);

            // Squishy thumb
            float pad = 4f * scale;
            float thumbH = h - pad * 2f;
            float thumbW = pressed ? thumbH * 1.24f : thumbH;
            float travel = w - pad * 2f - thumbW;
            float left = pad + travel * Math.max(-0.08f, Math.min(1.08f, progress));
            rect.set(left, pad, left + thumbW, pad + thumbH);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            c.drawRoundRect(rect, thumbH / 2f, thumbH / 2f, paint);
        }
    }

    /** Fluid glass pill button with spring press scale and ripple expand. */
    static final class GlassButton extends TextView {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final float scale;
        private int fillStart, fillEnd, strokeColor;
        private float ripX, ripY, ripRadius, ripAlpha;
        private ValueAnimator ripAnim;

        GlassButton(Context ctx, float scale, String label, int fillStart, int fillEnd,
                    int strokeColor, int textColor, float textSize480) {
            super(ctx);
            this.scale = scale;
            this.fillStart = fillStart;
            this.fillEnd = fillEnd;
            this.strokeColor = strokeColor;
            setText(label);
            setTextColor(textColor);
            setGravity(Gravity.CENTER);
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize480 * scale);
            setTypeface(Typeface.DEFAULT_BOLD);
            setIncludeFontPadding(false);
            setClickable(true);
            setWillNotDraw(false);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1.5f * scale);
        }

        void setColors(int fillStart, int fillEnd, int strokeColor, int textColor) {
            this.fillStart = fillStart;
            this.fillEnd = fillEnd;
            this.strokeColor = strokeColor;
            setTextColor(textColor);
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                ripX = e.getX();
                ripY = e.getY();
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(110).start();
            } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                animate().scaleX(1f).scaleY(1f).setDuration(260)
                    .setInterpolator(new OvershootInterpolator(1.6f)).start();
                if (e.getAction() == MotionEvent.ACTION_UP) {
                    launchRipple();
                    tickHaptic(this, false);
                }
            }
            return super.onTouchEvent(e);
        }

        private void launchRipple() {
            if (ripAnim != null) ripAnim.cancel();
            final float maxR = Math.max(getWidth(), getHeight());
            ripAnim = ValueAnimator.ofFloat(0f, 1f);
            ripAnim.setDuration(420);
            ripAnim.addUpdateListener(a -> {
                float f = (float) a.getAnimatedValue();
                ripRadius = maxR * f;
                ripAlpha = (1f - f) * 0.32f;
                invalidate();
            });
            ripAnim.start();
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight(), r = h / 2f;
            bounds.set(1f, 1f, w - 1f, h - 1f);
            bgPaint.setShader(new LinearGradient(0, 0, w, h, fillStart, fillEnd, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(bounds, r, r, bgPaint);

            if (ripAlpha > 0.01f) {
                int save = canvas.save();
                android.graphics.Path clip = new android.graphics.Path();
                clip.addRoundRect(bounds, r, r, android.graphics.Path.Direction.CW);
                canvas.clipPath(clip);
                ripplePaint.setColor(Color.WHITE);
                ripplePaint.setAlpha(Math.round(ripAlpha * 255));
                canvas.drawCircle(ripX, ripY, ripRadius, ripplePaint);
                canvas.restoreToCount(save);
            }

            borderPaint.setColor(strokeColor);
            canvas.drawRoundRect(bounds, r, r, borderPaint);
            super.onDraw(canvas);
        }
    }

    /** 21-tick precision instrument gauge bar for HR threshold. */
    static final class TickGaugeView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float scale;
        private final int accent;
        private int value = 100;

        TickGaugeView(Context ctx, float scale, int initialValue) {
            super(ctx);
            this.scale = scale;
            accent = WatchStore.appPalette(ctx).accent;
            this.value = initialValue;
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setValue(int bpm) {
            this.value = bpm;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int count = 21;
            int activeIdx = Math.round(((value - 75f) / 65f) * (count - 1));
            float w = getWidth(), h = getHeight();
            float step = (w - 8f * scale) / (count - 1);
            paint.setStrokeWidth(2.6f * scale);
            for (int i = 0; i < count; i++) {
                float x = 4f * scale + i * step;
                float barH = (i == activeIdx) ? h : ((i % 5 == 0) ? h * 0.78f : h * 0.45f);
                paint.setColor(i <= activeIdx ? accent : 0x30ffffff);
                c.drawLine(x, h - barH, x, h, paint);
            }
        }
    }

    static int blendColor(int from, int to, float t) {
        int a = Math.round(Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t);
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return Color.argb(a, r, g, b);
    }
}
