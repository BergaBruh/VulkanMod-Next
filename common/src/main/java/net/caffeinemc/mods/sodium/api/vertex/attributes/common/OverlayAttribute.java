package net.caffeinemc.mods.sodium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap writer for packed 32-bit overlay UV coordinates.
 */
public final class OverlayAttribute {
    private OverlayAttribute() {
    }

    public static void set(long ptr, int overlay) {
        MemoryUtil.memPutInt(ptr, overlay);
    }
}
