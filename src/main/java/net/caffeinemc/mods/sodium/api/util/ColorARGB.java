package net.caffeinemc.mods.sodium.api.util;

/**
 * Helpers for 32-bit colors packed in ARGB order ({@code A<<24 | R<<16 | G<<8 | B}).
 */
public final class ColorARGB {
    private static final int ALPHA_GREEN_MASK = 0xFF00FF00;
    private static final int RED_MASK = 0x00FF0000;
    private static final int BLUE_MASK = 0x000000FF;
    private static final int RGB_MASK = 0x00FFFFFF;

    private ColorARGB() {
    }

    public static int pack(int r, int g, int b, int a) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    public static int pack(int r, int g, int b) {
        return pack(r, g, b, 0xFF);
    }

    public static int unpackAlpha(int color) {
        return (color >>> 24) & 0xFF;
    }

    public static int unpackRed(int color) {
        return (color >>> 16) & 0xFF;
    }

    public static int unpackGreen(int color) {
        return (color >>> 8) & 0xFF;
    }

    public static int unpackBlue(int color) {
        return color & 0xFF;
    }

    public static int toABGR(int color) {
        return (color & ALPHA_GREEN_MASK) | ((color & RED_MASK) >>> 16) | ((color & BLUE_MASK) << 16);
    }

    public static int toABGR(int color, int alpha) {
        return (toABGR(color) & RGB_MASK) | ((alpha & 0xFF) << 24);
    }

    public static int fromABGR(int color) {
        return toABGR(color);
    }

    public static int withAlpha(int color, int alpha) {
        return (color & RGB_MASK) | ((alpha & 0xFF) << 24);
    }

    public static int mulRGB(int color, float factor) {
        int r = ColorABGR.mulComponent(unpackRed(color), factor);
        int g = ColorABGR.mulComponent(unpackGreen(color), factor);
        int b = ColorABGR.mulComponent(unpackBlue(color), factor);
        return (color & 0xFF000000) | (r << 16) | (g << 8) | b;
    }
}
