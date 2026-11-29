package net.vulkanmod.mixin.render.vertex;

import com.mojang.blaze3d.vertex.*;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import net.vulkanmod.interfaces.ExtendedVertexBuilder;
import net.vulkanmod.render.vertex.VertexUtil;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(BufferBuilder.class)
public abstract class BufferBuilderM
        implements VertexConsumer, ExtendedVertexBuilder, VertexBufferWriter {

    @Shadow private boolean fastFormat;
    @Shadow private boolean fullFormat;
    @Shadow private VertexFormat format;

    @Shadow protected abstract long beginVertex();

    @Shadow private int elementsToFill;
    @Shadow @Final private int initialElementsToFill;

    @Shadow protected abstract long beginElement(VertexFormatElement vertexFormatElement);

    private long ptr;

    public void vertex(float x, float y, float z, int packedColor, float u, float v, int overlay, int light, int packedNormal) {
        this.ptr = this.beginVertex();

        if (this.format == DefaultVertexFormat.NEW_ENTITY) {
            MemoryUtil.memPutFloat(ptr + 0, x);
            MemoryUtil.memPutFloat(ptr + 4, y);
            MemoryUtil.memPutFloat(ptr + 8, z);

            MemoryUtil.memPutInt(ptr + 12, packedColor);

            MemoryUtil.memPutFloat(ptr + 16, u);
            MemoryUtil.memPutFloat(ptr + 20, v);

            MemoryUtil.memPutInt(ptr + 24, overlay);

            MemoryUtil.memPutInt(ptr + 28, light);
            MemoryUtil.memPutInt(ptr + 32, packedNormal);

        }
        else {
            this.elementsToFill = this.initialElementsToFill;

            this.position(x, y, z);
            this.fastColor(packedColor);
            this.fastUv(u, v);
            this.fastOverlay(overlay);
            this.light(light);
            this.fastNormal(packedNormal);

        }

    }

    public void vertex(float x, float y, float z, float u, float v, int packedColor, int light) {
        this.ptr = this.beginVertex();

        MemoryUtil.memPutFloat(ptr + 0, x);
        MemoryUtil.memPutFloat(ptr + 4, y);
        MemoryUtil.memPutFloat(ptr + 8, z);

        MemoryUtil.memPutFloat(ptr + 12, u);
        MemoryUtil.memPutFloat(ptr + 16, v);

        MemoryUtil.memPutInt(ptr + 20, packedColor);

        MemoryUtil.memPutInt(ptr + 24, light);
    }

    public void position(float x, float y, float z) {
        MemoryUtil.memPutFloat(ptr + 0, x);
        MemoryUtil.memPutFloat(ptr + 4, y);
        MemoryUtil.memPutFloat(ptr + 8, z);
    }

    public void fastColor(int packedColor) {
        long ptr = this.beginElement(VertexFormatElement.COLOR);
        if (ptr != -1L) {
            MemoryUtil.memPutInt(ptr, packedColor);
        }
    }

    public void fastUv(float u, float v) {
        long ptr = this.beginElement(VertexFormatElement.UV0);
        if (ptr != -1L) {
            MemoryUtil.memPutFloat(ptr, u);
            MemoryUtil.memPutFloat(ptr + 4, v);
        }
    }

    public void fastOverlay(int o) {
        long ptr = this.beginElement(VertexFormatElement.UV1);
        if (ptr != -1L) {
            MemoryUtil.memPutInt(ptr, o);
        }
    }

    public void light(int l) {
        long ptr = this.beginElement(VertexFormatElement.UV2);
        if (ptr != -1L) {
            MemoryUtil.memPutInt(ptr, l);
        }
    }

    public void fastNormal(int packedNormal) {
        long ptr = this.beginElement(VertexFormatElement.NORMAL);
        if (ptr != -1L) {
            MemoryUtil.memPutInt(ptr, packedNormal);
        }
    }

    @Overwrite
    public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light, float normalX, float normalY, float normalZ) {
        if (this.fastFormat) {
            long ptr = this.beginVertex();
            MemoryUtil.memPutFloat(ptr + 0, x);
            MemoryUtil.memPutFloat(ptr + 4, y);
            MemoryUtil.memPutFloat(ptr + 8, z);

            MemoryUtil.memPutInt(ptr + 12, color);

            MemoryUtil.memPutFloat(ptr + 16, u);
            MemoryUtil.memPutFloat(ptr + 20, v);

            byte offset;
            if (this.fullFormat) {
                MemoryUtil.memPutInt(ptr + 24, overlay);
                offset = 28;
            } else {
                offset = 24;
            }

            MemoryUtil.memPutInt(ptr + offset, light);
            MemoryUtil.memPutInt(ptr + offset + 4, VertexUtil.packNormal(normalX, normalY, normalZ));
        } else {
            VertexConsumer.super.addVertex(x, y, z, color, u, v, overlay, light, normalX, normalY, normalZ);
        }
    }

    @Override
    public void push(MemoryStack stack, long ptr, int count, VertexFormat srcFormat) {
        if (count <= 0) {
            return;
        }

        int stride = srcFormat.getVertexSize();
        if (srcFormat == this.format) {
            for (int i = 0; i < count; i++) {
                long dst = this.beginVertex();
                MemoryUtil.memCopy(ptr + (long) i * stride, dst, stride);
                this.elementsToFill = 0;
            }
            return;
        }

        int posOff = srcFormat.getOffset(VertexFormatElement.POSITION);
        int colOff = srcFormat.getOffset(VertexFormatElement.COLOR);
        int uv0Off = srcFormat.getOffset(VertexFormatElement.UV0);
        int uv1Off = srcFormat.getOffset(VertexFormatElement.UV1);
        int uv2Off = srcFormat.getOffset(VertexFormatElement.UV2);
        int nrmOff = srcFormat.getOffset(VertexFormatElement.NORMAL);

        for (int i = 0; i < count; i++) {
            long src = ptr + (long) i * stride;
            this.ptr = this.beginVertex();
            this.elementsToFill = this.initialElementsToFill;
            if (posOff >= 0) {
                this.position(
                        MemoryUtil.memGetFloat(src + posOff),
                        MemoryUtil.memGetFloat(src + posOff + 4),
                        MemoryUtil.memGetFloat(src + posOff + 8));
            }
            if (colOff >= 0) {
                this.fastColor(MemoryUtil.memGetInt(src + colOff));
            }
            if (uv0Off >= 0) {
                this.fastUv(
                        MemoryUtil.memGetFloat(src + uv0Off),
                        MemoryUtil.memGetFloat(src + uv0Off + 4));
            }
            if (uv1Off >= 0) {
                this.fastOverlay(MemoryUtil.memGetInt(src + uv1Off));
            }
            if (uv2Off >= 0) {
                this.light(MemoryUtil.memGetInt(src + uv2Off));
            }
            if (nrmOff >= 0) {
                this.fastNormal(MemoryUtil.memGetInt(src + nrmOff));
            }
            this.elementsToFill = 0;
        }
    }

}
