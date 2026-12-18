package com.rexy.knowme.watch;

public final class RoundScreenTest {
    public static void main(String[] args) {
        for (int diameter = 320; diameter <= 520; diameter++) {
            float scale = diameter / 480f;
            for (int rowHeight : new int[] {45, 76, 92, 132, 170}) {
                float w = Math.round(RoundScreen.LIST_WIDTH * scale);
                float h = Math.round(rowHeight * scale);
                for (int d = 0; d <= diameter / 2; d++) {
                    float s = RoundScreen.rowScale(w, h, d, scale);
                    if (s < 0 || s > 1 || (s > 0 && Math.hypot(w*s/2, d+h*s/2) > 205*scale+.001))
                        throw new AssertionError("row crosses ring: " + diameter + "/" + d);
                    if (d == 0 && rowHeight <= 132 && s < .999f)
                        throw new AssertionError("center row shrank");
                }
            }
            for (int designHeight : new int[] {300, 320, RoundScreen.DIALOG_HEIGHT, RoundScreen.CARD_HEIGHT}) {
                int height = Math.round(diameter * designHeight / 480f);
                int width = RoundScreen.safeWidth(diameter, height);
                double maxX = Math.ceil((diameter - width) * .5) + width - diameter * .5;
                double maxY = Math.ceil((diameter - height) * .5) + height - diameter * .5;
                double farCorner = Math.hypot(maxX, maxY) * 480.0 / diameter;
                if (farCorner > 205.00001 || farCorner > RoundScreen.RING_RADIUS - 14
                        || farCorner > RoundScreen.GOLD_RADIUS - 5 || width < diameter * .51)
                    throw new AssertionError("unsafe or too narrow: " + diameter + "/" + height);
            }
        }
        if (RoundScreen.safeWidth(480, RoundScreen.DIALOG_HEIGHT) < 294
                || RoundScreen.safeWidth(480, RoundScreen.CARD_HEIGHT) < 288)
            throw new AssertionError("480px geometry changed");
        System.out.println("RoundScreenTest passed");
    }
}
