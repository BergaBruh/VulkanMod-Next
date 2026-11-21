package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.backend.RenderContext;
import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkFormatProperties;

import java.nio.ByteBuffer;
import java.util.List;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.FRAGMENT_SHADER;
import static net.vulkanmod.vulkan.shader.SPIRVUtils.ShaderKind.VERTEX_SHADER;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Weighted, order-independent transparency for Flywheel translucent materials.
 *
 * <p>Upstream renders one FBO with six colour attachments (a depth range, four coefficient layers of
 * a 2D array texture, and the accumulation target). VulkanMod render passes only expose a single
 * colour attachment, so each target is its own pass over the same geometry, and the four coefficient
 * layers become four images. The main passes still use the engine depth buffer, borrowed here.
 */
final class VulkanFlywheelOit implements AutoCloseable {
    static final int COEFFICIENT_TARGETS = 4;
    private static final int PASS_DEPTH_RANGE = 0;
    private static final int PASS_FIRST_COEFFICIENT = 1;
    private static final int PASS_ACCUMULATE = PASS_FIRST_COEFFICIENT + COEFFICIENT_TARGETS;
    private static final int TARGET_COUNT = COEFFICIENT_TARGETS + 2;
    /**
     * Debug switch that forces the alpha-blend degradation path, so the fallback can be observed
     * without real translucent content. Off unless {@code -Dvulkanmod.compat.sable.flywheel.debug.oit.unavailable=true}.
     */
    private static final boolean DEBUG_UNAVAILABLE =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.oit.unavailable");

    private static final String COMPOSITE_VERTEX = """
            #version 450
            void main() {
                vec2 corners[3] = vec2[3](vec2(-1.0, -1.0), vec2(3.0, -1.0), vec2(-1.0, 3.0));
                gl_Position = vec4(corners[gl_VertexIndex], 0.0, 1.0);
            }
            """;

    private final Framebuffer[] framebuffers = new Framebuffer[TARGET_COUNT];
    private final RenderPass[] renderPasses = new RenderPass[TARGET_COUNT];
    private final VulkanImage[] images = new VulkanImage[TARGET_COUNT];
    private VulkanImage borrowedDepth;
    private VulkanFlywheelShaderSources sources;
    private GraphicsPipeline compositePipeline;
    private ManualUBO compositeFrame;
    private int width;
    private int height;
    private boolean unsupported;
    private boolean loggedFallback;
    private boolean loggedFailure;
    private RenderPass depthPass;
    private GraphicsPipeline depthPipeline;
    private ManualUBO depthFrame;

    VulkanImage depthRange() {
        return images[PASS_DEPTH_RANGE];
    }

    VulkanImage[] coefficients() {
        VulkanImage[] result = new VulkanImage[COEFFICIENT_TARGETS];
        for (int i = 0; i < COEFFICIENT_TARGETS; i++) result[i] = images[PASS_FIRST_COEFFICIENT + i];
        return result;
    }

    /**
     * Runs the OIT passes and resolves them into the resumed main pass.
     *
     * @return {@code true} when the deferred draws were consumed here, {@code false} when the caller
     * must draw them with ordinary alpha blending instead (unsupported device, no depth to borrow,
     * or a previous pass failed). Geometry is never dropped silently.
     */
    boolean render(VulkanFlywheelDraws draws, RenderContext context) {
        if (!draws.hasOitDraws()) return true;
        if (DEBUG_UNAVAILABLE) {
            // ponytail: synthetic hook that exercises the alpha-blend degradation path; it is not a
            // substitute for real translucent content and stays off unless explicitly requested.
            if (!loggedFallback) {
                loggedFallback = true;
                Initializer.LOGGER.info("Flywheel OIT disabled by the debug flag,"
                        + " translucent Flywheel instances use alpha blending");
            }
            return false;
        }
        var renderer = Renderer.getInstance();
        var destinationPass = renderer.getBoundRenderPass();
        if (destinationPass == null || unsupported) return false;
        var destination = destinationPass.getFramebuffer();
        var depth = destination.getDepthAttachment();
        if (depth == null) {
            if (!loggedFallback) {
                loggedFallback = true;
                Initializer.LOGGER.warn("Flywheel OIT unavailable: the main pass has no depth attachment,"
                        + " translucent Flywheel instances use alpha blending");
            }
            return false;
        }
        int w = destination.getWidth();
        int h = destination.getHeight();
        if (sources == null) sources = new VulkanFlywheelShaderSources(Minecraft.getInstance().getResourceManager());
        if (!ensureTargets(w, h, depth, draws)) return false;

        int viewportX = Renderer.getViewportBox(0);
        int viewportY = Renderer.getViewportBox(1);
        int viewportWidth = Renderer.getViewportBox(2);
        int viewportHeight = Renderer.getViewportBox(3);
        boolean viewportInitialized = Renderer.isViewportInitialized();
        long viewportRevision = Renderer.getViewportRevision();
        boolean glViewportSelection = Renderer.isGlViewportSelection();
        int logicalWidth = renderer.getViewportLogicalWidth();
        int logicalHeight = renderer.getViewportLogicalHeight();
        float clearR = VRenderSystem.clearColor.get(0);
        float clearG = VRenderSystem.clearColor.get(1);
        float clearB = VRenderSystem.clearColor.get(2);
        float clearA = VRenderSystem.clearColor.get(3);

        boolean completed = false;
        renderer.endRenderPass();
        try {
            float far = Minecraft.getInstance().gameRenderer.getDepthFar();
            // Clearing both weights to -far matches upstream: the MAX blend keeps the closest surface.
            VRenderSystem.setClearColor(-far, -far, 0f, 0f);
            drawPass(renderer, PASS_DEPTH_RANGE, VulkanFlywheelPipeline.OitMode.DEPTH_RANGE, draws);
            VRenderSystem.setClearColor(0f, 0f, 0f, 0f);
            for (int i = 0; i < COEFFICIENT_TARGETS; i++) {
                drawPass(renderer, PASS_FIRST_COEFFICIENT + i, VulkanFlywheelPipeline.OitMode.COEFFICIENTS, draws);
            }
            depthFromTransmittance(renderer, context);
            drawPass(renderer, PASS_ACCUMULATE, VulkanFlywheelPipeline.OitMode.ACCUMULATE, draws);
            completed = true;
        } catch (RuntimeException e) {
            // Losing the OIT passes must not take the client down: disable them for good and let the
            // caller blend the deferred draws.
            unsupported = true;
            if (!loggedFailure) {
                loggedFailure = true;
                Initializer.LOGGER.error("Flywheel OIT passes failed, translucent Flywheel instances fall back"
                        + " to alpha blending", e);
            }
        } finally {
            VRenderSystem.setClearColor(clearR, clearG, clearB, clearA);
            if (renderer.getBoundRenderPass() != null && renderer.getBoundRenderPass() != destinationPass) {
                renderer.endRenderPass();
            }
            Renderer.setViewportScale(logicalWidth, logicalHeight);
            if (viewportInitialized) {
                Renderer.setViewport(viewportX, viewportY, viewportWidth, viewportHeight);
            }
            var resumePass = renderer.getMainPass().resumeRenderPass(destinationPass);
            if (resumePass == null || !renderer.beginRenderingPreservingRasterState(resumePass, destination)) {
                throw new IllegalStateException("Unable to resume the main render pass after the Flywheel OIT passes");
            }
            Renderer.restoreViewportRevision(viewportRevision, glViewportSelection);
        }

        if (!completed) {
            // Nothing here can be reused after a failure, and the deferred draws are still pending.
            dropTargets(draws);
            return false;
        }
        composite(renderer, context);
        return true;
    }

    /** Writes the reconstructed transparent depth into the borrowed main depth attachment. */
    private void depthFromTransmittance(Renderer renderer, RenderContext context) {
        if (depthPass == null || depthPipeline == null) return;
        renderer.beginRendering(depthPass, framebuffers[PASS_ACCUMULATE]);
        VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE, images[PASS_DEPTH_RANGE]);
        for (int i = 0; i < COEFFICIENT_TARGETS; i++) {
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i,
                    images[PASS_FIRST_COEFFICIENT + i]);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer frame = writeDepthFrame(stack, context);
            renderer.bindGraphicsPipeline(depthPipeline, VulkanFlywheelMaterialState.createOitDepth(depthPass));
            depthFrame.setSrc(MemoryUtil.memAddress(frame), frame.remaining());
            try {
                depthPipeline.bindDescriptorSets(Renderer.getCommandBuffer(), Renderer.getCurrentFrame());
                Renderer.recordRasterWrite();
                org.lwjgl.vulkan.VK11.vkCmdDraw(Renderer.getCommandBuffer(), 3, 1, 0, 0);
            } finally {
                depthFrame.setSrc(0, 0);
            }
        }
    }

    /** The fullscreen passes only need the depth contract fields of the frame uniform. */
    private static ByteBuffer writeDepthFrame(MemoryStack stack, RenderContext context) {
        ByteBuffer frame = stack.malloc(VulkanFlywheelFrame.SIZE);
        MemoryUtil.memSet(MemoryUtil.memAddress(frame), 0, VulkanFlywheelFrame.SIZE);
        VulkanFlywheelFrame.writeDepthZW(frame, context.projection());
        return frame;
    }

    private void drawPass(Renderer renderer, int target, VulkanFlywheelPipeline.OitMode mode, VulkanFlywheelDraws draws) {
        renderer.beginRendering(renderPasses[target], framebuffers[target]);
        int group = mode == VulkanFlywheelPipeline.OitMode.COEFFICIENTS ? target - PASS_FIRST_COEFFICIENT : -1;
        draws.drawOitPass(mode, group, depthRange(), coefficients());
    }

    private void composite(Renderer renderer, RenderContext context) {
        var pass = renderer.getBoundRenderPass();
        if (pass == null || compositePipeline == null) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer frame = writeDepthFrame(stack, context);
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_COMPOSITE_ACCUMULATE, images[PASS_ACCUMULATE]);
            VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE, images[PASS_DEPTH_RANGE]);
            for (int i = 0; i < COEFFICIENT_TARGETS; i++) {
                VTextureSelector.bindTexture(VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i, images[PASS_FIRST_COEFFICIENT + i]);
            }
            renderer.bindGraphicsPipeline(compositePipeline, VulkanFlywheelMaterialState.createOitComposite(pass));
            compositeFrame.setSrc(MemoryUtil.memAddress(frame), frame.remaining());
            try {
                compositePipeline.bindDescriptorSets(Renderer.getCommandBuffer(), Renderer.getCurrentFrame());
                Renderer.recordRasterWrite();
                org.lwjgl.vulkan.VK11.vkCmdDraw(Renderer.getCommandBuffer(), 3, 1, 0, 0);
            } finally {
                compositeFrame.setSrc(0, 0);
            }
        }
    }

    /**
     * Creates the six offscreen targets, or reports that the OIT passes cannot run. Target creation is
     * all-or-nothing: a half-built target set must never be used (the passes, framebuffers and the pipelines
     * compiled against them are dropped together), otherwise the next frame would draw into a stale pass.
     */
    private boolean ensureTargets(int w, int h, VulkanImage depth, VulkanFlywheelDraws draws) {
        if (unsupported) return false;
        if (framebuffers[0] != null && width == w && height == h && borrowedDepth == depth) return true;
        dropTargets(draws);
        if (!supportsColorBlend(VK_FORMAT_R32G32_SFLOAT) || !supportsColorBlend(VK_FORMAT_R16G16B16A16_SFLOAT)) {
            unsupported = true;
            Initializer.LOGGER.warn("Flywheel OIT disabled: this device cannot blend floating-point colour"
                    + " attachments, so translucent instances fall back to alpha blending");
            return false;
        }
        try {
            for (int i = 0; i < TARGET_COUNT; i++) {
                int format = i == PASS_DEPTH_RANGE ? VK_FORMAT_R32G32_SFLOAT : VK_FORMAT_R16G16B16A16_SFLOAT;
                images[i] = VulkanImage.builder(w, h)
                        .setFormat(format)
                        .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                        .setClamp(true)
                        .createVulkanImage();
                framebuffers[i] = new Framebuffer.Builder(images[i], depth).build();
                var builder = RenderPass.builder(framebuffers[i]);
                builder.getColorAttachmentInfo()
                        .setOps(VK_ATTACHMENT_LOAD_OP_CLEAR, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                builder.getDepthAttachmentInfo()
                        .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
                renderPasses[i] = builder.build();
            }
            // The depth pass must not sample an image that is also its colour attachment, so it borrows the
            // accumulate target (which is cleared right afterwards) instead of the depth-range target. Vulkan
            // requires the attachment count to match, and createOitDepth masks every colour channel, so its
            // colour content is never read: DONT_CARE avoids fetching it for nothing.
            var depthBuilder = RenderPass.builder(framebuffers[PASS_ACCUMULATE]);
            depthBuilder.getColorAttachmentInfo()
                    .setOps(VK_ATTACHMENT_LOAD_OP_DONT_CARE, VK_ATTACHMENT_STORE_OP_STORE)
                    .setFinalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            depthBuilder.getDepthAttachmentInfo()
                    .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                    .setFinalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            depthPass = depthBuilder.build();
            ensureCompositePipeline();
            ensureDepthPipeline();
        } catch (RuntimeException e) {
            dropTargets(draws);
            unsupported = true;
            if (!loggedFailure) {
                loggedFailure = true;
                Initializer.LOGGER.error("Flywheel OIT targets could not be created, translucent Flywheel instances"
                        + " fall back to alpha blending", e);
            }
            return false;
        }
        width = w;
        height = h;
        borrowedDepth = depth;
        Initializer.LOGGER.info("Flywheel OIT targets created: {}x{}, {} coefficient layers", w, h, COEFFICIENT_TARGETS);
        return true;
    }

    private void ensureCompositePipeline() {
        if (compositePipeline != null) return;
        compositeFrame = new ManualUBO(0, VK_SHADER_STAGE_FRAGMENT_BIT, VulkanFlywheelFrame.SIZE / 4);
        var builder = new Pipeline.Builder(net.vulkanmod.render.vertex.CustomVertexFormat.NONE, "flywheel/oit_composite");
        var images = new java.util.ArrayList<ImageDescriptor>(6);
        images.add(new ImageDescriptor(6, "sampler2D", "Accumulate", VulkanFlywheelDraws.TEXTURE_COMPOSITE_ACCUMULATE));
        images.add(new ImageDescriptor(7, "sampler2D", "DepthRange", VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE));
        for (int i = 0; i < COEFFICIENT_TARGETS; i++) {
            images.add(new ImageDescriptor(8 + i, "sampler2D", "Coefficients" + i,
                    VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i));
        }
        builder.setUniforms(List.of(compositeFrame), images);
        var vert = SPIRVUtils.compileShader("flywheel_oit_composite.vert", COMPOSITE_VERTEX, VERTEX_SHADER);
        try {
            var frag = SPIRVUtils.compileShader("flywheel_oit_composite.frag", sources.oitComposite(), FRAGMENT_SHADER);
            try {
                builder.setSPIRVs(vert, frag);
                compositePipeline = builder.createGraphicsPipeline();
            } finally {
                frag.free();
            }
        } finally {
            vert.free();
        }
    }

    private void ensureDepthPipeline() {
        if (depthPipeline != null) return;
        depthFrame = new ManualUBO(0, VK_SHADER_STAGE_FRAGMENT_BIT, VulkanFlywheelFrame.SIZE / 4);
        var builder = new Pipeline.Builder(net.vulkanmod.render.vertex.CustomVertexFormat.NONE, "flywheel/oit_depth");
        var descriptors = new java.util.ArrayList<ImageDescriptor>(1 + COEFFICIENT_TARGETS);
        descriptors.add(new ImageDescriptor(7, "sampler2D", "DepthRange", VulkanFlywheelDraws.TEXTURE_DEPTH_RANGE));
        for (int i = 0; i < COEFFICIENT_TARGETS; i++) {
            descriptors.add(new ImageDescriptor(8 + i, "sampler2D", "Coefficients" + i,
                    VulkanFlywheelDraws.TEXTURE_COEFFICIENTS + i));
        }
        builder.setUniforms(List.of(depthFrame), descriptors);
        var vert = SPIRVUtils.compileShader("flywheel_oit_depth.vert", COMPOSITE_VERTEX, VERTEX_SHADER);
        try {
            var frag = SPIRVUtils.compileShader("flywheel_oit_depth.frag", sources.oitDepth(), FRAGMENT_SHADER);
            try {
                builder.setSPIRVs(vert, frag);
                depthPipeline = builder.createGraphicsPipeline();
            } finally {
                frag.free();
            }
        } finally {
            vert.free();
        }
    }

    private static boolean supportsColorBlend(int format) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkFormatProperties properties = VkFormatProperties.malloc(stack);
            vkGetPhysicalDeviceFormatProperties(net.vulkanmod.vulkan.device.DeviceManager.physicalDevice, format, properties);
            return (properties.optimalTilingFeatures() & VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT) != 0;
        }
    }

    private void cleanupTargets() {
        for (int i = 0; i < TARGET_COUNT; i++) {
            if (renderPasses[i] != null) renderPasses[i].cleanUp();
            if (framebuffers[i] != null) framebuffers[i].cleanUp(false);
            if (images[i] != null) images[i].free();
            renderPasses[i] = null;
            framebuffers[i] = null;
            images[i] = null;
        }
        borrowedDepth = null;
        if (depthPass != null) {
            depthPass.cleanUp();
            depthPass = null;
        }
    }

    /**
     * Disables the OIT passes after a failure outside their own try/catch (e.g. the resolve draw throwing),
     * so the caller can alpha-blend the deferred meshes instead. The backend itself is not demoted.
     */
    void disable(VulkanFlywheelDraws draws, String reason, RuntimeException cause) {
        if (!loggedFailure) {
            loggedFailure = true;
            Initializer.LOGGER.error(reason + ", translucent Flywheel instances fall back to alpha blending",
                    cause);
        }
        unsupported = true;
        dropTargets(draws);
    }

    /**
     * Drops the targets together with every pipeline compiled against them: the composite and depth programs
     * reference the destroyed {@code RenderPass} objects, and the per-mode geometry pipelines cached in the
     * draws object do too. Without this a resize would leak one pipeline variant set per frame size.
     */
    private void dropTargets(VulkanFlywheelDraws draws) {
        cleanupTargets();
        if (compositePipeline != null) {
            compositePipeline.scheduleCleanUp();
            compositePipeline = null;
            compositeFrame = null;
        }
        if (depthPipeline != null) {
            depthPipeline.scheduleCleanUp();
            depthPipeline = null;
            depthFrame = null;
        }
        if (draws != null) draws.invalidateOitPipelines();
    }

    @Override
    public void close() {
        dropTargets(null);
        sources = null;
    }
}
