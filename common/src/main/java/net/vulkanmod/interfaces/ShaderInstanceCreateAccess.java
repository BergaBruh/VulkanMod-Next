package net.vulkanmod.interfaces;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.server.packs.resources.ResourceProvider;

public interface ShaderInstanceCreateAccess {
    void vulkanmod$create(ResourceProvider resourceProvider, String name, VertexFormat format);
}
