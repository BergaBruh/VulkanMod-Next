package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.material.DepthTest;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.PipelineState.AssemblyRasterState;
import net.vulkanmod.vulkan.shader.PipelineState.BlendInfo;
import net.vulkanmod.vulkan.shader.PipelineState.ColorMask;
import net.vulkanmod.vulkan.shader.PipelineState.DepthState;

import static org.lwjgl.vulkan.VK10.*;

public final class VulkanFlywheelMaterialState {
    private VulkanFlywheelMaterialState() {}

    public static PipelineState create(Material material, RenderPass renderPass) {
        int raster = rasterState(material);
        boolean color = material.writeMask().color();
        return new PipelineState(raster, blendState(material.transparency()),
                depthState(material.depthTest(), material.writeMask().depth()), 0, 0,
                ColorMask.getColorMask(color, color, color, color), renderPass);
    }

    /** Blending and depth state for the offscreen OIT geometry passes (they never write depth). */
    public static PipelineState createOit(Material material, VulkanFlywheelPipeline.OitMode mode, RenderPass renderPass) {
        int blend = mode == VulkanFlywheelPipeline.OitMode.DEPTH_RANGE
                ? new BlendInfo(true, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE,
                        VK_BLEND_FACTOR_ONE, VK_BLEND_OP_MAX).createBlendState()
                : blend(VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE);
        return new PipelineState(rasterState(material), blend,
                DepthState.DEPTH_TEST_BIT | (VK_COMPARE_OP_LESS_OR_EQUAL << DepthState.DEPTH_FUN_OFFSET),
                0, 0, ColorMask.getColorMask(true, true, true, true), renderPass);
    }

    /** Resolve pass: alpha-blend onto the main target and write the nearest transparent depth. */
    public static PipelineState createOitComposite(RenderPass renderPass) {
        return new PipelineState(fullscreenRaster(), new BlendInfo(true, VK_BLEND_FACTOR_SRC_ALPHA,
                VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                VK_BLEND_OP_ADD).createBlendState(),
                DepthState.DEPTH_TEST_BIT | DepthState.DEPTH_MASK_BIT | (VK_COMPARE_OP_ALWAYS << DepthState.DEPTH_FUN_OFFSET),
                0, 0, ColorMask.getColorMask(true, true, true, true), renderPass);
    }

    /** Depth reconstruction pass: writes only gl_FragDepth, so nothing may reach the colour target. */
    public static PipelineState createOitDepth(RenderPass renderPass) {
        return new PipelineState(fullscreenRaster(), 0,
                DepthState.DEPTH_TEST_BIT | DepthState.DEPTH_MASK_BIT | (VK_COMPARE_OP_ALWAYS << DepthState.DEPTH_FUN_OFFSET),
                0, 0, ColorMask.getColorMask(false, false, false, false), renderPass);
    }

    private static int fullscreenRaster() {
        return AssemblyRasterState.encode(VK_CULL_MODE_NONE, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
                VK_POLYGON_MODE_FILL,
                Renderer.isRasterRowsBottomUp() ? VK_FRONT_FACE_CLOCKWISE : VK_FRONT_FACE_COUNTER_CLOCKWISE);
    }

    private static int rasterState(Material material) {
        return AssemblyRasterState.encode(material.backfaceCulling() ? VK_CULL_MODE_BACK_BIT : VK_CULL_MODE_NONE,
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK_POLYGON_MODE_FILL,
                Renderer.isRasterRowsBottomUp() ? VK_FRONT_FACE_CLOCKWISE : VK_FRONT_FACE_COUNTER_CLOCKWISE);
    }

    static int depthState(DepthTest depthTest, boolean writeDepth) {
        if (depthTest == DepthTest.OFF) return 0;
        int compare = switch (depthTest) {
            case OFF, NEVER -> VK_COMPARE_OP_NEVER;
            case LESS -> VK_COMPARE_OP_LESS;
            case EQUAL -> VK_COMPARE_OP_EQUAL;
            case LEQUAL -> VK_COMPARE_OP_LESS_OR_EQUAL;
            case GREATER -> VK_COMPARE_OP_GREATER;
            case NOTEQUAL -> VK_COMPARE_OP_NOT_EQUAL;
            case GEQUAL -> VK_COMPARE_OP_GREATER_OR_EQUAL;
            case ALWAYS -> VK_COMPARE_OP_ALWAYS;
        };
        return DepthState.DEPTH_TEST_BIT | (writeDepth ? DepthState.DEPTH_MASK_BIT : 0)
                | (compare << DepthState.DEPTH_FUN_OFFSET);
    }

    static int blendState(Transparency transparency) {
        return switch (transparency) {
            case OPAQUE -> 0;
            case ADDITIVE -> blend(VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE);
            case LIGHTNING -> blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE);
            case GLINT -> blend(VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE);
            case CRUMBLING -> blend(VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO);
            // Fallback only: translucent draws go through the OIT passes whenever they are available.
            case TRANSLUCENT, ORDER_INDEPENDENT -> blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                    VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
        };
    }

    private static int blend(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        return new BlendInfo(true, srcRgb, dstRgb, srcAlpha, dstAlpha, VK_BLEND_OP_ADD).createBlendState();
    }
}
