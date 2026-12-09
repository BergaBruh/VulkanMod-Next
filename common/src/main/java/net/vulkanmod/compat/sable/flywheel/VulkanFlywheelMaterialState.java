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
    private static final int BLEND_ADDITIVE =
            blend(VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE);
    private static final int BLEND_LIGHTNING =
            blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE);
    private static final int BLEND_GLINT =
            blend(VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE);
    private static final int BLEND_CRUMBLING =
            blend(VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_SRC_COLOR, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ZERO);
    private static final int BLEND_ALPHA = blend(VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
            VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    private static final int BLEND_OIT_DEPTH_RANGE = new BlendInfo(true, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE,
            VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_OP_MAX).createBlendState();
    private static final int OIT_DEPTH_STATE =
            DepthState.DEPTH_TEST_BIT | (VK_COMPARE_OP_LESS_OR_EQUAL << DepthState.DEPTH_FUN_OFFSET);
    private static final int OIT_RESOLVE_DEPTH_STATE =
            DepthState.DEPTH_TEST_BIT | DepthState.DEPTH_MASK_BIT | (VK_COMPARE_OP_ALWAYS << DepthState.DEPTH_FUN_OFFSET);
    private static final int COLOR_MASK_ALL = ColorMask.getColorMask(true, true, true, true);
    private static final int COLOR_MASK_NONE = ColorMask.getColorMask(false, false, false, false);
    private static final int RASTER_CULL_CCW = AssemblyRasterState.encode(VK_CULL_MODE_BACK_BIT,
            VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK_POLYGON_MODE_FILL, VK_FRONT_FACE_COUNTER_CLOCKWISE);
    private static final int RASTER_CULL_CW = AssemblyRasterState.encode(VK_CULL_MODE_BACK_BIT,
            VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK_POLYGON_MODE_FILL, VK_FRONT_FACE_CLOCKWISE);
    private static final int RASTER_NONE_CCW = AssemblyRasterState.encode(VK_CULL_MODE_NONE,
            VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK_POLYGON_MODE_FILL, VK_FRONT_FACE_COUNTER_CLOCKWISE);
    private static final int RASTER_NONE_CW = AssemblyRasterState.encode(VK_CULL_MODE_NONE,
            VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK_POLYGON_MODE_FILL, VK_FRONT_FACE_CLOCKWISE);

    private VulkanFlywheelMaterialState() {}

    public static PipelineState create(Material material, RenderPass renderPass) {
        return new PipelineState(rasterState(material), blendState(material.transparency()),
                depthState(material.depthTest(), material.writeMask().depth()), 0, 0,
                colorMask(material.writeMask().color()), renderPass);
    }

    /** Blending and depth state for the offscreen OIT geometry passes (they never write depth). */
    public static PipelineState createOit(Material material, VulkanFlywheelPipeline.OitMode mode, RenderPass renderPass) {
        return new PipelineState(rasterState(material), oitBlendState(mode), OIT_DEPTH_STATE,
                0, 0, COLOR_MASK_ALL, renderPass);
    }

    /** Resolve pass: alpha-blend onto the main target and write the nearest transparent depth. */
    public static PipelineState createOitComposite(RenderPass renderPass) {
        return new PipelineState(fullscreenRaster(), BLEND_ALPHA, OIT_RESOLVE_DEPTH_STATE,
                0, 0, COLOR_MASK_ALL, renderPass);
    }

    /** Depth reconstruction pass: writes only gl_FragDepth, so nothing may reach the colour target. */
    public static PipelineState createOitDepth(RenderPass renderPass) {
        return new PipelineState(fullscreenRaster(), 0, OIT_RESOLVE_DEPTH_STATE,
                0, 0, COLOR_MASK_NONE, renderPass);
    }

    static int oitBlendState(VulkanFlywheelPipeline.OitMode mode) {
        return mode == VulkanFlywheelPipeline.OitMode.DEPTH_RANGE ? BLEND_OIT_DEPTH_RANGE : BLEND_ADDITIVE;
    }

    static int oitDepthState() {
        return OIT_DEPTH_STATE;
    }

    static int colorMask(boolean color) {
        return color ? COLOR_MASK_ALL : COLOR_MASK_NONE;
    }

    private static int fullscreenRaster() {
        return Renderer.isRasterRowsBottomUp() ? RASTER_NONE_CW : RASTER_NONE_CCW;
    }

    static int rasterState(Material material) {
        boolean bottomUp = Renderer.isRasterRowsBottomUp();
        if (material.backfaceCulling()) {
            return bottomUp ? RASTER_CULL_CW : RASTER_CULL_CCW;
        }
        return bottomUp ? RASTER_NONE_CW : RASTER_NONE_CCW;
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
            case ADDITIVE -> BLEND_ADDITIVE;
            case LIGHTNING -> BLEND_LIGHTNING;
            case GLINT -> BLEND_GLINT;
            case CRUMBLING -> BLEND_CRUMBLING;
            // Fallback only: translucent draws go through the OIT passes whenever they are available.
            case TRANSLUCENT, ORDER_INDEPENDENT -> BLEND_ALPHA;
        };
    }

    private static int blend(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        return new BlendInfo(true, srcRgb, dstRgb, srcAlpha, dstAlpha, VK_BLEND_OP_ADD).createBlendState();
    }
}
