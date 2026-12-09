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
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;

import java.util.ArrayList;
import java.util.List;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.*;
import static org.lwjgl.vulkan.VK10.*;

final class VulkanFlywheelPipeline {
    /**
     * ponytail: debug-only. Opaque geometry forced through the OIT passes carries alpha 1.0, which the
     * wavelet stack can only represent as an infinite absorber; the synthetic alpha keeps that input
     * inside the translucent domain the real path produces. Never enabled without the debug flag.
     */
    private static final boolean FORCED_ALPHA =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.oit.alpha");

    private final GraphicsPipeline graphics;
    private final ManualUBO frame;
    private final OitMode mode;

    // 1-slot MRU cache of PipelineState for this specialized shader variant (render-thread only).
    private RenderPass cachedPass;
    private int cachedRaster;
    private int cachedBlend;
    private int cachedDepth;
    private int cachedColorMask;
    private PipelineState cachedState;

    VulkanFlywheelPipeline(GraphicsPipeline graphics, ManualUBO frame, OitMode mode) {
        this.graphics = graphics;
        this.frame = frame;
        this.mode = mode;
    }

    GraphicsPipeline graphics() {
        return graphics;
    }

    ManualUBO frame() {
        return frame;
    }

    OitMode mode() {
        return mode;
    }

    void clearCachedState() {
        cachedPass = null;
        cachedState = null;
    }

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

    PipelineState resolveState(Material material, RenderPass pass) {
        int raster = VulkanFlywheelMaterialState.rasterState(material);
        int blend;
        int depth;
        int colorMask;
        if (mode.isOit()) {
            blend = VulkanFlywheelMaterialState.oitBlendState(mode);
            depth = VulkanFlywheelMaterialState.oitDepthState();
            colorMask = VulkanFlywheelMaterialState.colorMask(true);
        } else {
            blend = VulkanFlywheelMaterialState.blendState(material.transparency());
            depth = VulkanFlywheelMaterialState.depthState(material.depthTest(), material.writeMask().depth());
            colorMask = VulkanFlywheelMaterialState.colorMask(material.writeMask().color());
        }
        if (cachedState != null && cachedPass == pass && cachedRaster == raster && cachedBlend == blend
                && cachedDepth == depth && cachedColorMask == colorMask) {
            return cachedState;
        }
        PipelineState state = new PipelineState(raster, blend, depth, 0, 0, colorMask, pass);
        cachedPass = pass;
        cachedRaster = raster;
        cachedBlend = blend;
        cachedDepth = depth;
        cachedColorMask = colorMask;
        cachedState = state;
        return state;
    }

    void draw(VulkanFlywheelMesh mesh, StorageBuffer instances, StorageBuffer lightLut, StorageBuffer lightSections,
              int count, ByteBuffer frameBytes, Material material, VulkanImage texture, VulkanImage overlay,
              VulkanImage lightmap) {
        draw(mesh, instances, lightLut, lightSections, count, frameBytes, material, texture, overlay, lightmap,
                null, null, null);
    }

    /**
     * Standalone draw that captures and restores texture bindings and depth bias for a single draw call.
     *
     * @param crumbling    destroy-stage texture, only for the crumbling variant
     * @param depthRange   OIT depth range target, only for coefficient/accumulate passes
     * @param coefficients OIT coefficient targets, only for the accumulate pass
     */
    void draw(VulkanFlywheelMesh mesh, StorageBuffer instances, StorageBuffer lightLut, StorageBuffer lightSections,
              int count, ByteBuffer frameBytes, Material material, VulkanImage texture, VulkanImage overlay,
              VulkanImage lightmap, VulkanImage crumbling, VulkanImage depthRange, VulkanImage[] coefficients) {
        if (count <= 0 || !frameBytes.isDirect() || frameBytes.remaining() != VulkanFlywheelFrame.SIZE) {
            throw new IllegalArgumentException("Invalid Flywheel draw inputs");
        }
        var renderer = Renderer.getInstance();
        var pass = renderer.getBoundRenderPass();
        if (!Renderer.isRecording() || pass == null) {
            throw new IllegalStateException("Flywheel draw requires an active Vulkan render pass");
        }
        var saved = VTextureSelector.captureBindings(0b111_1111);
        float biasUnits = renderer.getAppliedDepthBiasUnits();
        float biasFactor = renderer.getAppliedDepthBiasFactor();
        float wantUnits = material.polygonOffset() ? -10f : 0f;
        float wantFactor = material.polygonOffset() ? -1f : 0f;
        boolean biasChanged = wantUnits != biasUnits || wantFactor != biasFactor;
        try {
            if (biasChanged) {
                Renderer.setDepthBias(wantUnits, wantFactor);
            }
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
            submitBoundDraw(renderer, pass, mesh, instances, lightLut, lightSections, count,
                    MemoryUtil.memAddress(frameBytes), material);
        } finally {
            saved.restore();
            if (biasChanged) {
                Renderer.setDepthBias(biasUnits, biasFactor);
            }
        }
    }

    /**
     * Pass-scoped hot-path draw. Caller owns capturing/restoring {@link VTextureSelector} units 0..6,
     * saving/restoring depth bias via {@code depthBias}, and verifying the active {@link RenderPass}.
     */
    void drawInPass(Renderer renderer, RenderPass pass, VulkanFlywheelMesh mesh, StorageBuffer instances,
                    StorageBuffer lightLut, StorageBuffer lightSections, int count, long frameAddress,
                    Material material, VulkanImage texture, VulkanImage overlay, VulkanImage lightmap,
                    VulkanImage crumbling, VulkanImage depthRange, VulkanImage[] coefficients,
                    DepthBiasTracker depthBias) {
        if (count <= 0 || frameAddress == 0L) {
            throw new IllegalArgumentException("Invalid Flywheel draw inputs");
        }
        depthBias.apply(material.polygonOffset());
        VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_MATERIAL, texture);
        if (VTextureSelector.getImage(VulkanFlywheelDraws.TEXTURE_OVERLAY) != overlay) {
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_OVERLAY, overlay);
        }
        if (VTextureSelector.getImage(VulkanFlywheelDraws.TEXTURE_LIGHTMAP) != lightmap) {
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_LIGHTMAP, lightmap);
        }
        if (crumbling != null && VTextureSelector.getImage(VulkanFlywheelDraws.TEXTURE_CRUMBLING) != crumbling) {
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_CRUMBLING, crumbling);
        }
        if (depthRange != null && VTextureSelector.getImage(VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE) != depthRange) {
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE, depthRange);
        }
        if (coefficients != null) {
            for (int i = 0; i < coefficients.length; i++) {
                int unit = VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i;
                if (VTextureSelector.getImage(unit) != coefficients[i]) {
                    VTextureSelector.bindTexture(unit, coefficients[i]);
                }
            }
        }
        submitBoundDraw(renderer, pass, mesh, instances, lightLut, lightSections, count, frameAddress, material);
    }

    private void submitBoundDraw(Renderer renderer, RenderPass pass, VulkanFlywheelMesh mesh, StorageBuffer instances,
                                 StorageBuffer lightLut, StorageBuffer lightSections, int count, long frameAddress,
                                 Material material) {
        renderer.bindGraphicsPipeline(graphics, resolveState(material, pass));
        frame.setSrc(frameAddress, VulkanFlywheelFrame.SIZE);
        try {
            graphics.bindDescriptorSets(Renderer.getCommandBuffer(), Renderer.getCurrentFrame(),
                    instances, lightLut, lightSections);
            boolean colorWrite = mode.isOit() || material.writeMask().color();
            boolean depthWrite = !mode.isOit() && material.writeMask().depth()
                    && material.depthTest() != DepthTest.OFF;
            Renderer.getDrawer().drawIndexed(mesh.vertices().getId(), 0, mesh.indices().getId(), 0,
                    mesh.indices().indexType.type, mesh.indexCount(), count, colorWrite, depthWrite);
        } finally {
            frame.setSrc(0, 0);
        }
    }

    static final class DepthBiasTracker {
        private float savedUnits;
        private float savedFactor;
        private float currentUnits;
        private float currentFactor;
        private boolean active;

        void begin(Renderer renderer) {
            savedUnits = renderer.getAppliedDepthBiasUnits();
            savedFactor = renderer.getAppliedDepthBiasFactor();
            currentUnits = savedUnits;
            currentFactor = savedFactor;
            active = true;
        }

        void apply(boolean polygonOffset) {
            float units = polygonOffset ? -10f : 0f;
            float factor = polygonOffset ? -1f : 0f;
            if (units != currentUnits || factor != currentFactor) {
                Renderer.setDepthBias(units, factor);
                currentUnits = units;
                currentFactor = factor;
            }
        }

        void end() {
            if (!active) {
                return;
            }
            active = false;
            if (currentUnits != savedUnits || currentFactor != savedFactor) {
                Renderer.setDepthBias(savedUnits, savedFactor);
                currentUnits = savedUnits;
                currentFactor = savedFactor;
            }
        }
    }

    private static ResourceLocation shader(String file) {
        return ResourceLocation.fromNamespaceAndPath("vulkanmod", "instancing/" + file);
    }
}
