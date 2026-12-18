package com.rexy.knowme.watchtest;

import android.content.Context;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

/** Helpers for watch rotary crown scrolling on circular displays. */
final class WatchUi {
    static void enableRotaryScroll(ScrollView scroll) {
        if (scroll == null) return;
        scroll.setFocusable(true);
        scroll.setFocusableInTouchMode(true);
        scroll.setOnGenericMotionListener((v, event) -> handleRotaryMotion(scroll, event));
        scroll.requestFocus();
    }

    static boolean handleRotaryMotion(ScrollView scroll, MotionEvent event) {
        if (scroll == null || event == null) return false;
        if (event.getAction() != MotionEvent.ACTION_SCROLL) return false;
        int source = event.getSource();
        boolean rotary = (source & InputDevice.SOURCE_ROTARY_ENCODER) != 0;
        boolean pointer = (source & InputDevice.SOURCE_CLASS_POINTER) != 0;
        if (!rotary && !pointer) return false;

        float axis = event.getAxisValue(MotionEvent.AXIS_SCROLL);
        if (axis == 0f) axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if (axis == 0f) return false;

        Context ctx = scroll.getContext();
        float factor = ViewConfiguration.get(ctx).getScaledVerticalScrollFactor();
        if (factor <= 0f) factor = 64f;
        int delta = Math.round(-axis * factor);
        if (delta == 0) delta = axis > 0f ? -12 : 12;
        scroll.scrollBy(0, delta);
        return true;
    }
}
