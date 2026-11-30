package net.caffeinemc.mods.sodium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.ColorAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.LightAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.NormalAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.OverlayAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.PositionAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.TextureAttribute;

/**
 * Vertex layout helper for {@link DefaultVertexFormat#NEW_ENTITY}.
 */
public final class EntityVertex {
    public static final VertexFormat FORMAT = DefaultVertexFormat.NEW_ENTITY;
    public static final int STRIDE = 36;

    public static final int OFFSET_POSITION = 0;
    public static final int OFFSET_COLOR = 12;
    public static final int OFFSET_TEXTURE = 16;
    public static final int OFFSET_OVERLAY = 24;
    public static final int OFFSET_LIGHT = 28;
    public static final int OFFSET_NORMAL = 32;

    private EntityVertex() {
    }

    public static void write(long ptr, float x, float y, float z, int color, float u, float v, int overlay, int light, int normal) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
        TextureAttribute.put(ptr + OFFSET_TEXTURE, u, v);
        OverlayAttribute.set(ptr + OFFSET_OVERLAY, overlay);
        LightAttribute.set(ptr + OFFSET_LIGHT, light);
        NormalAttribute.set(ptr + OFFSET_NORMAL, normal);
    }

    public static void put(long ptr, float x, float y, float z, int color, float u, float v, int overlay, int light, int normal) {
        write(ptr, x, y, z, color, u, v, overlay, light, normal);
    }
}
