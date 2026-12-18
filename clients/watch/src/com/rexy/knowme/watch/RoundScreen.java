package com.rexy.knowme.watch;

/** Geometry shared by the painted rings and centered content, in 480px design units. */
final class RoundScreen {
    private RoundScreen() {}

    static final int RING_RADIUS = 223;
    static final int GOLD_RADIUS = 210;
    // The pulse reaches 4px inward (10px at the home dot). The gold arc
    // reaches 1px inward. Leave 4px free even on the tightest theme.
    private static final int CONTENT_RADIUS = Math.min(RING_RADIUS - 10, GOLD_RADIUS - 1) - 4;
    static final int DIALOG_HEIGHT = 280;
    static final int CARD_HEIGHT = 280;
    static final int LIST_WIDTH = 380;
    static final int LIST_HEIGHT = 364;

    // Fit the farthest corner of this row inside the ring. The same scale on
    // both axes keeps glyphs and switches round without reflow during scrolling.
    static float rowScale(float width, float height, float distance, float scale) {
        float r = CONTENT_RADIUS * scale;
        float x = width / 2f, y = height / 2f;
        if (x <= 0 || y <= 0 || distance >= r) return 0f;
        if (x * x + (distance + y) * (distance + y) <= r * r) return 1f;
        // (x*s)^2 + (distance + y*s)^2 = r^2
        double a = x * x + y * y;
        double b = distance * y;
        return (float) ((Math.sqrt(b * b + a * (r * r - distance * distance)) - b) / a);
    }

    static int safeWidth(int diameter, int height) {
        // Match pixel parity to account for integer centering on odd-sized displays.
        double radius = diameter * CONTENT_RADIUS / 480.0;
        int farY = height + ((height ^ diameter) & 1);
        double square = 4 * radius * radius - (double) farY * farY;
        if (square <= 0) return 0;
        int width = (int) Math.sqrt(square);
        return width - ((width ^ diameter) & 1);
    }
}
