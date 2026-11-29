package net.caffeinemc.mods.sodium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.ColorAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.LightAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.PositionAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.TextureAttribute;

/**
 * Vertex layout helper for {@link DefaultVertexFormat#PARTICLE}.
 */
public final class ParticleVertex {
    public static final VertexFormat FORMAT = DefaultVertexFormat.PARTICLE;
    public static final int STRIDE = 28;

    public static final int OFFSET_POSITION = 0;
    public static final int OFFSET_TEXTURE = 12;
    public static final int OFFSET_COLOR = 20;
    public static final int OFFSET_LIGHT = 24;

    private ParticleVertex() {
    }

    public static void put(long ptr, float x, float y, float z, float u, float v, int color, int light) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        TextureAttribute.put(ptr + OFFSET_TEXTURE, u, v);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
        LightAttribute.set(ptr + OFFSET_LIGHT, light);
    }
}
