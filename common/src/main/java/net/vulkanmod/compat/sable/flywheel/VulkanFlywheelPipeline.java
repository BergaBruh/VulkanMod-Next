package net.vulkanmod.compat.sable.flywheel;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.api.material.Material;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;

import java.util.ArrayList;
import java.util.List;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.*;
import static org.lwjgl.vulkan.VK10.*;

record VulkanFlywheelPipeline(GraphicsPipeline graphics, ManualUBO frame, OitMode mode) {
    /**
     * ponytail: debug-only. Opaque geometry forced through the OIT passes carries alpha 1.0, which the
     * wavelet stack can only represent as an infinite absorber; the synthetic alpha keeps that input
     * inside the translucent domain the real path produces. Never enabled without the debug flag.
     */
    private static final boolean FORCED_ALPHA =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.oit.alpha");

    /** Which target a Flywheel program writes. NONE is the plain framebuffer pass. */
    enum OitMode {
        // DEPTH_RANGE only writes its own range: it must not declare the depth-range sampler, or the shader
        // would carry a descriptor binding that no pipeline ever fills.
        NONE("", null),
        DEPTH_RANGE("#define _VKM_OIT_DEPTH_RANGE\n", null),
        COEFFICIENTS("#define _VKM_OIT_DEPTH_RANGE_READ\n", "COEFFICIENTS"),
        ACCUMULATE("#define _VKM_OIT_DEPTH_RANGE_READ\n#define _VKM_OIT_COEFFS_READ\n", null);

        private final String defines;
        private final String groupPrefix;

        OitMode(String defines, String groupPrefix) {
            this.defines = defines;
            this.groupPrefix = groupPrefix;
        }

        boolean isOit() {
            return this != NONE;
        }

        boolean readsDepthRange() {
            return this == COEFFICIENTS || this == ACCUMULATE;
        }

        boolean readsCoefficients() {
            return this == ACCUMULATE;
        }

        String defines(int group) {
            if (groupPrefix == null) return defines;
            return defines + "#define _VKM_OIT_COEFFS\n#define _VKM_OIT_GROUP " + group + '\n';
        }
    }

    static VulkanFlywheelPipeline create(VulkanFlywheelShaderSources sources, InstanceType<?> type, Material material,
                                         boolean embedded, boolean crumbling, OitMode mode, int group) {
        if ((mode == OitMode.COEFFICIENTS) != (group >= 0) || group >= VulkanFlywheelOit.COEFFICIENT_TARGETS) {
            throw new IllegalArgumentException("OIT coefficient group does not match the pass mode");
        }
        String defines = crumbling ? "#define _FLW_CRUMBLING\n" : "";
        String vertexDefines = (embedded ? "#define FLW_EMBEDDED\n" : "") + defines;
        String fragmentDefines = mode.defines(group) + defines;
        if (mode.isOit() && FORCED_ALPHA) {
            fragmentDefines = "#define _VKM_OIT_FORCE_ALPHA 0.5\n" + fragmentDefines;
        }
        String vertex = sources.vertex(type, material.shaders().vertexSource(), shader("api.vert"),
                shader("inputs.vert"), shader("main.vert"), vertexDefines, 0, 1);
        String fragment = sources.fragment(material.shaders().fragmentSource(), material.fog().source(),
                material.cutout().source(), material.light().source(), embedded, 2, fragmentDefines);
        var frame = new ManualUBO(0, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, VulkanFlywheelFrame.SIZE / 4);
        var builder = new Pipeline.Builder(DefaultVertexFormat.BLOCK, "flywheel/instancing");

        List<ImageDescriptor> images = new ArrayList<>(8);
        images.add(new ImageDescriptor(2, "sampler2D", "Material", VulkanFlywheelDraws.TEXTURE_MATERIAL));
        images.add(new ImageDescriptor(3, "sampler2D", "Overlay", VulkanFlywheelDraws.TEXTURE_OVERLAY));
        images.add(new ImageDescriptor(4, "sampler2D", "Lightmap", VulkanFlywheelDraws.TEXTURE_LIGHTMAP));
        if (crumbling) {
            images.add(new ImageDescriptor(12, "sampler2D", "Crumbling", VulkanFlywheelDraws.TEXTURE_CRUMBLING));
        }
        if (mode.readsDepthRange()) {
            images.add(new ImageDescriptor(7, "sampler2D", "DepthRange", VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE));
        }
        if (mode.readsCoefficients()) {
            for (int i = 0; i < VulkanFlywheelOit.COEFFICIENT_TARGETS; i++) {
                images.add(new ImageDescriptor(8 + i, "sampler2D", "Coefficients" + i,
                        VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i));
            }
        }

        builder.setUniforms(List.of(frame), images);
        builder.setStorageBufferBinding(1);
        builder.addStorageBufferBinding(5, VK_SHADER_STAGE_FRAGMENT_BIT);
        builder.addStorageBufferBinding(6, VK_SHADER_STAGE_FRAGMENT_BIT);
        var vert = SPIRVUtils.compileShader("flywheel.vert", vertex, VERTEX_SHADER);
        try {
            var frag = SPIRVUtils.compileShader("flywheel.frag", fragment, FRAGMENT_SHADER);
            try {
                builder.setSPIRVs(vert, frag);
                return new VulkanFlywheelPipeline(builder.createGraphicsPipeline(), frame, mode);
            } finally {
                frag.free();
            }
        } finally {
            vert.free();
        }
    }

    void draw(VulkanFlywheelMesh mesh, StorageBuffer instances, StorageBuffer lightLut, StorageBuffer lightSections,
              int count, ByteBuffer frameBytes, Material material, VulkanImage texture, VulkanImage overlay,
              VulkanImage lightmap) {
        draw(mesh, instances, lightLut, lightSections, count, frameBytes, material, texture, overlay, lightmap,
                null, null, null);
    }

    /**
     * @param crumbling   destroy-stage texture, only for the crunching variant
     * @param depthRange  OIT depth range target, only for coefficient/accumulate passes
     * @param coefficients OIT coefficient targets, only for the accumulate pass
     */
    void draw(VulkanFlywheelMesh mesh, StorageBuffer instances, StorageBuffer lightLut, StorageBuffer lightSections,
              int count, ByteBuffer frameBytes, Material material, VulkanImage texture, VulkanImage overlay,
              VulkanImage lightmap, VulkanImage crumbling, VulkanImage depthRange, VulkanImage[] coefficients) {
        if (count <= 0 || !frameBytes.isDirect() || frameBytes.remaining() != VulkanFlywheelFrame.SIZE) {
            throw new IllegalArgumentException("Invalid Flywheel draw inputs");
        }
        var renderer = Renderer.getInstance();
        if (!Renderer.isRecording() || renderer.getBoundRenderPass() == null) {
            throw new IllegalStateException("Flywheel draw requires an active Vulkan render pass");
        }
        var saved = VTextureSelector.captureBindings(0b111_1111);
        float biasUnits = renderer.getAppliedDepthBiasUnits();
        float biasFactor = renderer.getAppliedDepthBiasFactor();
        try {
            Renderer.setDepthBias(material.polygonOffset() ? -10f : 0f, material.polygonOffset() ? -1f : 0f);
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_MATERIAL, texture);
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_OVERLAY, overlay);
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_LIGHTMAP, lightmap);
            if (crumbling != null) {
                VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_CRUMBLING, crumbling);
            }
            if (depthRange != null) {
                VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE, depthRange);
            }
            if (coefficients != null) {
                for (int i = 0; i < coefficients.length; i++) {
                    VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i, coefficients[i]);
                }
            }
            var pass = renderer.getBoundRenderPass();
            renderer.bindGraphicsPipeline(graphics, mode.isOit()
                    ? VulkanFlywheelMaterialState.createOit(material, mode, pass)
                    : VulkanFlywheelMaterialState.create(material, pass));
            frame.setSrc(MemoryUtil.memAddress(frameBytes), frameBytes.remaining());
            graphics.bindDescriptorSets(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(), instances, lightLut, lightSections);
            boolean colorWrite = mode.isOit() || material.writeMask().color();
            boolean depthWrite = !mode.isOit() && material.writeMask().depth() && material.depthTest() != DepthTest.OFF;
            Renderer.getDrawer().drawIndexed(mesh.vertices().getId(), 0, mesh.indices().getId(), 0,
                    mesh.indices().indexType.type, mesh.indexCount(), count, colorWrite, depthWrite);
        } finally {
            frame.setSrc(0, 0);
            saved.restore();
            Renderer.setDepthBias(biasUnits, biasFactor);
        }
    }

    private static ResourceLocation shader(String file) {
        return ResourceLocation.fromNamespaceAndPath("vulkanmod", "instancing/" + file);
    }
}
