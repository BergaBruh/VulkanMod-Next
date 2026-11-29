package net.caffeinemc.mods.sodium.api.vertex.buffer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryStack;

/**
 * Bulk off-heap vertex writer compatible with Sodium 0.6 {@code VertexBufferWriter}.
 */
public interface VertexBufferWriter {
    default boolean canUseIntrinsics() {
        return true;
    }

    void push(MemoryStack stack, long ptr, int count, VertexFormat format);

    static @Nullable VertexBufferWriter tryOf(VertexConsumer consumer) {
        return consumer instanceof VertexBufferWriter writer && writer.canUseIntrinsics() ? writer : null;
    }

    static VertexBufferWriter of(VertexConsumer consumer) {
        VertexBufferWriter writer = tryOf(consumer);
        if (writer == null) {
            throw new IllegalArgumentException("VertexConsumer does not support Sodium VertexBufferWriter: " + consumer);
        }
        return writer;
    }

    static void copyInto(VertexBufferWriter writer, MemoryStack stack, long ptr, int count, VertexFormat format) {
        writer.push(stack, ptr, count, format);
    }
}
