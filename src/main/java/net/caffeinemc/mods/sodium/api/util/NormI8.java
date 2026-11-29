package net.caffeinemc.mods.sodium.api.util;

import org.joml.Vector3fc;

/**
 * Signed 8-bit normal vector packing and unpacking helpers.
 */
public final class NormI8 {
    private static final float INV_SCALE = 1.0f / 127.0f;

    private NormI8() {
    }

    public static int pack(Vector3fc normal) {
        return pack(normal.x(), normal.y(), normal.z());
    }

    public static int pack(float x, float y, float z) {
        int nx = packComponent(x);
        int ny = packComponent(y);
        int nz = packComponent(z);
        return (nz << 16) | (ny << 8) | nx;
    }

    public static float unpackX(int norm) {
        return ((byte) (norm & 0xFF)) * INV_SCALE;
    }

    public static float unpackY(int norm) {
        return ((byte) ((norm >>> 8) & 0xFF)) * INV_SCALE;
    }

    public static float unpackZ(int norm) {
        return ((byte) ((norm >>> 16) & 0xFF)) * INV_SCALE;
    }

    private static int packComponent(float value) {
        float clamped = Math.max(-1.0f, Math.min(1.0f, value));
        return Math.round(clamped * 127.0f) & 0xFF;
    }
}
