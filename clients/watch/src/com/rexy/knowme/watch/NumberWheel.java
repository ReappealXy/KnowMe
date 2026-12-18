package com.rexy.knowme.watch;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;

/**
 * A compact vertical number wheel for watch settings.
 *
 * <p>It follows the DawnUI tape-picker idea: the selected value is large and bright,
 * nearby values recede, and a swipe coasts before settling on an exact integer.
 * Touch, rotary input, bounds and wrapping are handled here so settings pages share
 * one predictable interaction.</p>
 */
final class NumberWheel extends View {
    interface OnValueChangedListener {
        void onValueChanged(NumberWheel wheel, int value);
    }

    interface OnActivatedListener {
        void onActivated(NumberWheel wheel);
    }

    private static final float DESIGN_ROW_PX = 49f;
    private static final float FLING_PROJECTION_SECONDS = 0.12f;
    private final int min;
    private final int max;
    private final boolean wrap;
    private final float scale;
    private final WatchPalette palette;
    private final int touchSlop;
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final DecelerateInterpolator settleInterpolator = new DecelerateInterpolator(1.55f);

    private float position;
    private float downY;
    private float downPosition;
    private float dragLastY;
    private long dragLastTime;
    private float dragVelocity;
    private float rotaryRemainder;
    private boolean dragging;
    private boolean active = true;
    private int lastReportedValue;
    private String unit = "";
    private ValueAnimator settleAnimator;
    private OnValueChangedListener valueChangedListener;
    private OnActivatedListener activatedListener;

    NumberWheel(Context context, float scale, int min, int max, int value, boolean wrap) {
        super(context);
        if (max < min) throw new IllegalArgumentException("max must be >= min");
        this.min = min;
        this.max = max;
        this.wrap = wrap && max > min;
        this.scale = scale;
        this.palette = WatchStore.appPalette(context);
        this.position = normalize(value, min, max, this.wrap);
        this.lastReportedValue = value();
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        guidePaint.setStrokeWidth(Math.max(1f, scale));
        setContentDescription(valueDescription(value()));
    }

    static int normalize(int value, int min, int max, boolean wrap) {
        if (max < min) throw new IllegalArgumentException("max must be >= min");
        int count = max - min + 1;
        if (!wrap || count <= 1) return Math.max(min, Math.min(max, value));
        return min + Math.floorMod(value - min, count);
    }

    static int stepValue(int value, int steps, int min, int max, boolean wrap) {
        long next = (long) value + steps;
        if (!wrap || max <= min) return (int) Math.max(min, Math.min(max, next));
        int count = max - min + 1;
        return min + (int) Math.floorMod(next - min, count);
    }

    int value() {
        return normalize(Math.round(position), min, max, wrap);
    }

    void setValue(int value) {
        cancelSettle();
        rotaryRemainder = 0f;
        setPosition(normalize(value, min, max, wrap), true);
    }

    void setUnit(String unit) {
        this.unit = unit == null ? "" : unit;
        invalidate();
        updateDescription();
    }

    void setActive(boolean active) {
        if (this.active == active) return;
        this.active = active;
        rotaryRemainder = 0f;
        setSelected(active);
        invalidate();
    }

    boolean isActive() {
        return active;
    }

    void setOnValueChangedListener(OnValueChangedListener listener) {
        this.valueChangedListener = listener;
    }

    void setOnActivatedListener(OnActivatedListener listener) {
        this.activatedListener = listener;
    }

    /** One signed detent for buttons/tests, multiple values for a fast crown turn. */
    void stepBy(int steps) {
        if (!isEnabled() || steps == 0) return;
        cancelSettle();
        int before = value();
        int next = stepValue(before, steps, min, max, wrap);
        setPosition(next, true);
        WatchChrome.crownHaptic(this, !wrap && next == before);
    }

    /** Feed MotionEvent.AXIS_SCROLL from a watch crown. */
    boolean rotate(float axis) {
        if (!isEnabled() || !Float.isFinite(axis) || axis == 0f) return false;
        if (!active) activate();
        rotaryRemainder += axis;
        int steps = rotaryRemainder > 0 ? (int) Math.floor(rotaryRemainder)
            : (int) Math.ceil(rotaryRemainder);
        if (steps == 0) return true;
        rotaryRemainder -= steps;
        stepBy(steps);
        return true;
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_SCROLL
                && (event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
                || (event.getSource() & InputDevice.SOURCE_CLASS_POINTER) != 0)) {
            float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
            if (axis == 0f) axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            return rotate(axis);
        }
        return super.onGenericMotionEvent(event);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancelSettle();
                activate();
                rotaryRemainder = 0f;
                downY = dragLastY = event.getY();
                downPosition = position;
                dragLastTime = event.getEventTime();
                dragVelocity = 0f;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                float dy = event.getY() - downY;
                if (!dragging && Math.abs(dy) > touchSlop) dragging = true;
                if (dragging) {
                    float nextPosition = normalizePosition(downPosition - dy / rowPx());
                    float elapsed = (event.getEventTime() - dragLastTime) / 1000f;
                    if (elapsed > 0f) {
                        float instantaneous = -(event.getY() - dragLastY) / rowPx() / elapsed;
                        dragVelocity = dragVelocity * 0.42f + instantaneous * 0.58f;
                    }
                    dragLastY = event.getY();
                    dragLastTime = event.getEventTime();
                    setPosition(nextPosition, true);
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    // A pause before release means the user stopped on the visible row.
                    if (event.getEventTime() - dragLastTime > 80) dragVelocity = 0f;
                    float projected = position + Math.max(-12f, Math.min(12f,
                        dragVelocity * FLING_PROJECTION_SECONDS));
                    settleTo(Math.round(normalizePosition(projected)), dragVelocity);
                } else {
                    performClick();
                    int row = Math.round((downY - getHeight() / 2f) / rowPx());
                    if (row == 0) settleTo(Math.round(position), 0f);
                    else stepBy(Integer.signum(row));
                }
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                settleTo(Math.round(position), 0f);
                return true;
            default:
                return true;
        }
    }

    private void activate() {
        setActive(true);
        if (activatedListener != null) activatedListener.onActivated(this);
        requestFocus();
    }

    @Override public boolean performClick() {
        if (!isEnabled()) return false;
        activate();
        super.performClick();
        return true;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.NumberPicker");
        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, min, max, value()));
        if (!isEnabled()) return;
        info.setScrollable(true);
        if (wrap || value() < max) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        if (wrap || value() > min) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (isEnabled() && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            activate();
            stepBy(action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? 1 : -1);
            return true;
        }
        return super.performAccessibilityAction(action, args);
    }

    @Override protected void onDetachedFromWindow() {
        cancelSettle();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float centerY = getHeight() * 0.5f;
        float centerX = getWidth() * 0.5f;
        float row = rowPx();
        guidePaint.setColor(palette.tint(active ? 0x98 : 0x34));
        canvas.drawLine(getWidth() * 0.16f, centerY - row * 0.5f,
            getWidth() * 0.84f, centerY - row * 0.5f, guidePaint);
        canvas.drawLine(getWidth() * 0.16f, centerY + row * 0.5f,
            getWidth() * 0.84f, centerY + row * 0.5f, guidePaint);

        int rounded = Math.round(position);
        for (int offset = -2; offset <= 2; offset++) {
            float itemPosition = rounded + offset;
            float distance = itemPosition - position;
            if (Math.abs(distance) > 2.45f) continue;
            int itemValue = normalize(rounded + offset, min, max, wrap);
            if (!wrap && (rounded + offset < min || rounded + offset > max)) continue;
            float y = centerY + distance * row;
            float strength = Math.max(0f, 1f - Math.abs(distance) / 2.5f);
            int alpha = Math.round((active ? 255f : 215f) * strength);
            textPaint.setColor(active && offset == 0 ? palette.accent : palette.body);
            float textSize = (16f + 22f * strength * strength) * scale;
            textPaint.setTextSize(textSize);
            textPaint.setTypeface(Typeface.create("sans-serif-medium",
                offset == 0 && Math.abs(distance) < 0.55f ? Typeface.BOLD : Typeface.NORMAL));
            String label = min == 0 ? twoDigits(itemValue) : String.valueOf(itemValue);
            String suffix = offset == 0 && Math.abs(distance) < 0.55f ? unit : "";
            float numberWidth = textPaint.measureText(label);
            float unitWidth = 0f;
            if (!suffix.isEmpty()) {
                textPaint.setTextSize(16f * scale);
                unitWidth = textPaint.measureText(suffix);
                textPaint.setTextSize(textSize);
            }
            float gap = suffix.isEmpty() ? 0 : 4f * scale;
            float baseline = y - (textPaint.ascent() + textPaint.descent()) * 0.5f;
            textPaint.setAlpha(alpha);
            canvas.drawText(label, centerX - (numberWidth + unitWidth + gap) / 2f + numberWidth / 2f,
                baseline, textPaint);
            if (!suffix.isEmpty()) {
                textPaint.setTextSize(16f * scale);
                textPaint.setTypeface(Typeface.DEFAULT);
                canvas.drawText(suffix, centerX + (numberWidth + unitWidth + gap) / 2f - unitWidth / 2f,
                    baseline, textPaint);
            }
        }
    }

    private void settleTo(float target, float velocity) {
        float bounded = normalizePosition(target);
        cancelSettle();
        if (Math.abs(bounded - position) < 0.001f) {
            setPosition(bounded, true);
            return;
        }
        float from = position;
        long duration = Math.max(110L, Math.min(360L,
            150L + Math.round(Math.min(1f, Math.abs(velocity) / 20f) * 210L)));
        settleAnimator = ValueAnimator.ofFloat(from, bounded);
        settleAnimator.setDuration(duration);
        settleAnimator.setInterpolator(settleInterpolator);
        settleAnimator.addUpdateListener(animator ->
            setPosition((float) animator.getAnimatedValue(), true));
        settleAnimator.start();
    }

    private void cancelSettle() {
        if (settleAnimator != null) {
            settleAnimator.cancel();
            settleAnimator = null;
        }
    }

    private float normalizePosition(float next) {
        if (wrap) return next;
        return Math.max(min, Math.min(max, next));
    }

    private void setPosition(float next, boolean notify) {
        position = normalizePosition(next);
        int value = value();
        invalidate();
        if (value != lastReportedValue) {
            lastReportedValue = value;
            updateDescription();
            if (notify && valueChangedListener != null) valueChangedListener.onValueChanged(this, value);
        }
    }

    private String valueDescription(int current) {
        return unit.isEmpty() ? String.valueOf(current) : current + " " + unit;
    }

    private void updateDescription() {
        setContentDescription(valueDescription(value()));
    }

    private float rowPx() {
        return Math.max(1f, DESIGN_ROW_PX * scale);
    }

    private static String twoDigits(int value) {
        return value >= 0 && value < 10 ? "0" + value : String.valueOf(value);
    }
}
