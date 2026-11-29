package net.caffeinemc.mods.sodium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap writer for packed 32-bit vertex normals.
 */
public final class NormalAttribute {
    private NormalAttribute() {
    }

    public static void set(long ptr, int normal) {
        MemoryUtil.memPutInt(ptr, normal);
    }
}
