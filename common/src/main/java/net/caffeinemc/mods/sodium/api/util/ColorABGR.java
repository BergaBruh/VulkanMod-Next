package net.caffeinemc.mods.sodium.api.util;

/**
 * Helpers for 32-bit colors packed in little-endian ABGR order ({@code A<<24 | B<<16 | G<<8 | R}).
 */
public final class ColorABGR {
    private static final int ALPHA_MASK = 0xFF000000;
    private static final int RGB_MASK = 0x00FFFFFF;

    private ColorABGR() {
    }

    public static int pack(int r, int g, int b, int a) {
        return ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((g & 0xFF) << 8) | (r & 0xFF);
    }

    public static int pack(int r, int g, int b) {
        return pack(r, g, b, 0xFF);
    }

    public static int pack(float r, float g, float b, float a) {
        return pack(
                ColorU8.normalizedFloatToByte(r),
                ColorU8.normalizedFloatToByte(g),
                ColorU8.normalizedFloatToByte(b),
                ColorU8.normalizedFloatToByte(a));
    }

    public static int unpackRed(int color) {
        return color & 0xFF;
    }

    public static int unpackGreen(int color) {
        return (color >>> 8) & 0xFF;
    }

    public static int unpackBlue(int color) {
        return (color >>> 16) & 0xFF;
    }

    public static int unpackAlpha(int color) {
        return (color >>> 24) & 0xFF;
    }

    public static int withAlpha(int color, float alpha) {
        return withAlpha(color, ColorU8.normalizedFloatToByte(alpha));
    }

    public static int withAlpha(int color, int alpha) {
        return (color & RGB_MASK) | ((alpha & 0xFF) << 24);
    }

    public static int mulComponent(int component, float factor) {
        float scaled = (component & 0xFF) * factor;
        return Math.round(Math.max(0.0f, Math.min(255.0f, scaled))) & 0xFF;
    }
}
