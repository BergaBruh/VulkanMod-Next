package net.caffeinemc.mods.sodium.api.util;

/**
 * Packed 32-bit color mixing and channel-modulation helpers.
 */
public final class ColorMixer {
    private ColorMixer() {
    }

    /**
     * Returns the component-wise average of two packed 32-bit colors without channel overflow.
     */
    public static int mix(int a, int b) {
        return (((a ^ b) & 0xFEFEFEFE) >>> 1) + (a & b);
    }

    /**
     * Returns the component-wise average of four packed 32-bit colors.
     */
    public static int mix(int a, int b, int c, int d) {
        int c0 = (((a & 0xFF) + (b & 0xFF) + (c & 0xFF) + (d & 0xFF)) >>> 2) & 0xFF;
        int c1 = ((((a >>> 8) & 0xFF) + ((b >>> 8) & 0xFF) + ((c >>> 8) & 0xFF) + ((d >>> 8) & 0xFF)) >>> 2) & 0xFF;
        int c2 = ((((a >>> 16) & 0xFF) + ((b >>> 16) & 0xFF) + ((c >>> 16) & 0xFF) + ((d >>> 16) & 0xFF)) >>> 2) & 0xFF;
        int c3 = ((((a >>> 24) & 0xFF) + ((b >>> 24) & 0xFF) + ((c >>> 24) & 0xFF) + ((d >>> 24) & 0xFF)) >>> 2) & 0xFF;
        return c0 | (c1 << 8) | (c2 << 16) | (c3 << 24);
    }

    /**
     * Multiplies the lower three bytes of {@code a} and {@code b} while preserving {@code a}'s alpha byte.
     */
    public static int mulSingleWithoutAlpha(int a, int b) {
        int c0 = ((a & 0xFF) * (b & 0xFF)) / 255;
        int c1 = (((a >>> 8) & 0xFF) * ((b >>> 8) & 0xFF)) / 255;
        int c2 = (((a >>> 16) & 0xFF) * ((b >>> 16) & 0xFF)) / 255;
        return (a & 0xFF000000) | (c2 << 16) | (c1 << 8) | c0;
    }
}
