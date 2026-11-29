package net.caffeinemc.mods.sodium.api.vertex.attributes.common;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap writer for 2D float UV texture coordinates.
 */
public final class TextureAttribute {
    private TextureAttribute() {
    }

    public static void put(long ptr, float u, float v) {
        MemoryUtil.memPutFloat(ptr, u);
        MemoryUtil.memPutFloat(ptr + 4, v);
    }
}
