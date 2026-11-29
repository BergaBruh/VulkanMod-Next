package net.caffeinemc.mods.sodium.api.util;

/**
 * Utilities for converting normalized floating-point color channels to and from unsigned bytes.
 */
public final class ColorU8 {
    private static final float COMPONENT_MASK = 1.0f / 255.0f;

    private ColorU8() {
    }

    /**
     * Converts a normalized color channel in {@code [0, 1]} to an unsigned 8-bit integer in {@code [0, 255]}.
     */
    public static int normalizedFloatToByte(float value) {
        float clamped = Math.max(0.0f, Math.min(1.0f, value));
        return Math.round(clamped * 255.0f) & 0xFF;
    }

    /**
     * Converts an unsigned 8-bit color channel in {@code [0, 255]} to a normalized float in {@code [0, 1]}.
     */
    public static float byteToNormalizedFloat(int value) {
        return (value & 0xFF) * COMPONENT_MASK;
    }
}
