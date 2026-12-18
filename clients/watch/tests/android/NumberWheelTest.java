package com.rexy.knowme.watch;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.MotionEvent;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, qualifiers = "zh-rCN-w240dp-h240dp-small-round-watch-xhdpi")
public class NumberWheelTest {
    @Test public void valuesWrapAndClampAtTheirBounds() {
        assertEquals(0, NumberWheel.normalize(24, 0, 23, true));
        assertEquals(23, NumberWheel.normalize(-1, 0, 23, true));
        assertEquals(59, NumberWheel.normalize(-1, 0, 59, true));
        assertEquals(0, NumberWheel.normalize(-1, 0, 59, false));
        assertEquals(140, NumberWheel.normalize(500, 75, 140, false));
        assertEquals(0, NumberWheel.stepValue(23, 1, 0, 23, true));
        assertEquals(23, NumberWheel.stepValue(0, -1, 0, 23, true));
        assertEquals(140, NumberWheel.stepValue(139, 8, 75, 140, false));
        assertEquals(75, NumberWheel.stepValue(76, -8, 75, 140, false));
    }

    @Test public void settingAndRotaryAdjustmentsProduceExactValues() {
        NumberWheel hours = new NumberWheel(RuntimeEnvironment.getApplication(), 1f, 0, 23, 23, true);
        assertEquals(23, hours.value());
        hours.stepBy(1);
        assertEquals(0, hours.value());
        assertTrue(hours.rotate(0.4f));
        assertEquals(0, hours.value());
        assertTrue(hours.rotate(0.6f));
        assertEquals(1, hours.value());
        hours.setValue(23);
        assertEquals(23, hours.value());
        assertTrue(hours.rotate(2f));
        assertEquals(1, hours.value());

        NumberWheel threshold = new NumberWheel(RuntimeEnvironment.getApplication(), 1f, 75, 140, 140, false);
        assertTrue(threshold.rotate(0.49f));
        assertTrue(threshold.rotate(0.51f));
        assertEquals(140, threshold.value());
        threshold.setValue(75);
        threshold.stepBy(-1);
        assertEquals(75, threshold.value());
    }

    @Test public void emitsWorkingValuesDuringDragAndDrawsOnWatchCanvas() {
        NumberWheel wheel = new NumberWheel(RuntimeEnvironment.getApplication(), 1f, 0, 59, 30, true);
        wheel.setUnit("分");
        int[] latest = {-1};
        wheel.setOnValueChangedListener((view, value) -> latest[0] = value);
        wheel.measure(
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY));
        wheel.layout(0, 0, 120, 150);
        send(wheel, MotionEvent.ACTION_DOWN, 120, 60);
        send(wheel, MotionEvent.ACTION_MOVE, 220, 10);
        assertEquals(31, wheel.value());
        assertEquals(31, latest[0]);
        send(wheel, MotionEvent.ACTION_UP, 240, 10);

        Bitmap bitmap = Bitmap.createBitmap(120, 150, Bitmap.Config.ARGB_8888);
        wheel.draw(new Canvas(bitmap));
        assertNotNull(bitmap);
        assertTrue(wheel.getContentDescription().toString().contains("分"));
        assertTrue(wheel.isFocusable());
    }

    private static void send(NumberWheel wheel, int action, long time, float y) {
        MotionEvent event = MotionEvent.obtain(time - 16, time, action, 60, y, 0);
        wheel.onTouchEvent(event);
        event.recycle();
    }
}
