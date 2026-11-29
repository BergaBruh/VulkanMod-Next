package net.caffeinemc.mods.sodium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap writer for packed 32-bit vertex colors.
 */
public final class ColorAttribute {
    private ColorAttribute() {
    }

    public static void set(long ptr, int color) {
        MemoryUtil.memPutInt(ptr, color);
    }
}
