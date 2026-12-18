package com.rexy.knowme.watch;

/** Shared colors for the backdrop, controls and text. Scene selection lives in WatchStore. */
final class WatchPalette {
    private static final WatchPalette SEA = new WatchPalette(WatchStore.THEME_DEEP_SEA,
        0xff78edc8, 0xff8df4d4, 0xff54d8b1, 0xff102424, 0xff9bbdb6, 0xffe4f5f1);
    private static final WatchPalette MOON = new WatchPalette(WatchStore.THEME_MIDNIGHT,
        0xff9fb7ff, 0xffc0d2ff, 0xff859ff6, 0xff151e40, 0xffb4c1e4, 0xffedf1ff);
    private static final WatchPalette SUN = new WatchPalette(WatchStore.THEME_SUNSET,
        0xffffb673, 0xffffce98, 0xffff974f, 0xff351c13, 0xffedc6ae, 0xfffff1e7);
    private static final WatchPalette GOLD = new WatchPalette(WatchStore.THEME_GOLD,
        0xffe6c98a, 0xfff6dfab, 0xffd0a558, 0xff211d16, 0xffcbbda2, 0xfffff6df);

    final String id;
    final int accent, light, strong, surface, muted, body;

    private WatchPalette(String id, int accent, int light, int strong, int surface, int muted, int body) {
        this.id = id;
        this.accent = accent;
        this.light = light;
        this.strong = strong;
        this.surface = surface;
        this.muted = muted;
        this.body = body;
    }

    static WatchPalette forTheme(String id) {
        if (WatchStore.THEME_MIDNIGHT.equals(id)) return MOON;
        if (WatchStore.THEME_SUNSET.equals(id)) return SUN;
        if (WatchStore.THEME_GOLD.equals(id)) return GOLD;
        return SEA;
    }

    int tint(int alpha) {
        return (accent & 0x00ffffff) | (alpha << 24);
    }

    int panel() {
        return (surface & 0x00ffffff) | 0xc8000000;
    }
}
