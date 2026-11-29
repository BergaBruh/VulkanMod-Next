package net.caffeinemc.mods.sodium.api.memory;

import org.lwjgl.system.MemoryUtil;

/**
 * Off-heap memory copy helpers backed by LWJGL {@link MemoryUtil}.
 */
public final class MemoryIntrinsics {
    private MemoryIntrinsics() {
    }

    public static void copyMemory(long src, long dst, int length) {
        if (length <= 0) {
            return;
        }
        MemoryUtil.memCopy(src, dst, length);
    }
}
