package net.caffeinemc.mods.sodium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.ColorAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.PositionAttribute;

/**
 * Vertex layout helper for {@link DefaultVertexFormat#POSITION_COLOR}.
 */
public final class ColorVertex {
    public static final VertexFormat FORMAT = DefaultVertexFormat.POSITION_COLOR;
    public static final int STRIDE = 16;

    public static final int OFFSET_POSITION = 0;
    public static final int OFFSET_COLOR = 12;

    private ColorVertex() {
    }

    public static void put(long ptr, float x, float y, float z, int color) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
    }
}
