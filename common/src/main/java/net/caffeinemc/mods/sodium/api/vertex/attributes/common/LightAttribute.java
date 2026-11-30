package net.caffeinemc.mods.sodium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap writer for packed 32-bit lightmap UV coordinates.
 */
public final class LightAttribute {
    private LightAttribute() {
    }

    public static void set(long ptr, int light) {
        MemoryUtil.memPutInt(ptr, light);
    }
}
