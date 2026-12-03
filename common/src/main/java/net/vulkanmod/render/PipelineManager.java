package net.vulkanmod.render;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderType;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.SPIRVUtils;

import java.util.function.Function;

import static net.vulkanmod.vulkan.shader.SPIRVUtils.compileShaderAbsoluteFile;

public abstract class PipelineManager {
    private static final String shaderPath = "/assets/vulkanmod/shaders/";
    public static VertexFormat TERRAIN_VERTEX_FORMAT;

    public static void setTerrainVertexFormat(VertexFormat format) {
        TERRAIN_VERTEX_FORMAT = format;
    }

    static GraphicsPipeline terrainShaderEarlyZ, terrainShader, fastBlitPipeline, renderScaleBlitPipeline,
            externalLodPipeline, externalLodCompositePipeline, externalLodCompositeGlPipeline;
    private static GraphicsPipeline glFramebufferBlitPipeline;

    private static Function<TerrainRenderType, GraphicsPipeline> shaderGetter;

    public static void init() {
        setTerrainVertexFormat(CustomVertexFormat.COMPRESSED_TERRAIN);
        createBasicPipelines();
        setDefaultShader();
        ThreadBuilderPack.defaultTerrainBuilderConstructor();
    }

    public static void setDefaultShader() {
        setShaderGetter(renderType -> terrainShader);
    }

    private static void createBasicPipelines() {
        terrainShaderEarlyZ = createPipeline("terrain","terrain", "terrain_z", TERRAIN_VERTEX_FORMAT);
        terrainShader = createPipeline("terrain", "terrain", "terrain", TERRAIN_VERTEX_FORMAT);
        fastBlitPipeline = createPipeline("blit", "blit", "blit", CustomVertexFormat.NONE);
        glFramebufferBlitPipeline = createPipeline("blit", "blit_gl", "blit", CustomVertexFormat.NONE);
        renderScaleBlitPipeline = createPipeline("render_scale_blit", "render_scale_blit", "render_scale_blit", CustomVertexFormat.NONE);
        if (ExternalRenderPathSupport.shouldCreateExternalLodPipeline()) {
            externalLodPipeline = createPipeline("external_lod", "lod", "lod", CustomVertexFormat.EXTERNAL_LOD);
            externalLodCompositePipeline = createPipeline("external_lod_composite", "composite", "composite", CustomVertexFormat.NONE);
            externalLodCompositeGlPipeline = createPipeline("external_lod_composite", "composite_gl", "composite", CustomVertexFormat.NONE);
        }
    }

    private static GraphicsPipeline createPipeline(String baseName, String vertName, String fragName,VertexFormat vertexFormat) {
        String pathB = String.format("basic/%s/%s", baseName, baseName);
        String pathV = String.format("basic/%s/%s", baseName, vertName);
        String pathF = String.format("basic/%s/%s", baseName, fragName);

        Pipeline.Builder pipelineBuilder = new Pipeline.Builder(vertexFormat, pathB);
        pipelineBuilder.parseBindingsJSON();

        SPIRVUtils.SPIRV vertShaderSPIRV = null;
        SPIRVUtils.SPIRV fragShaderSPIRV = null;
        try {
            vertShaderSPIRV = compileShaderAbsoluteFile(String.format("%s%s.vsh", shaderPath, pathV), SPIRVUtils.ShaderKind.VERTEX_SHADER);
            fragShaderSPIRV = compileShaderAbsoluteFile(String.format("%s%s.fsh", shaderPath, pathF), SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
            pipelineBuilder.setSPIRVs(vertShaderSPIRV, fragShaderSPIRV);

            return pipelineBuilder.createGraphicsPipeline();
        } finally {
            if (vertShaderSPIRV != null) {
                vertShaderSPIRV.free();
            }
            if (fragShaderSPIRV != null) {
                fragShaderSPIRV.free();
            }
        }
    }

    public static GraphicsPipeline getTerrainShader(TerrainRenderType renderType) {
        return shaderGetter.apply(renderType);
    }

    public static void setShaderGetter(Function<TerrainRenderType, GraphicsPipeline> consumer) {
        shaderGetter = consumer;
    }

    public static GraphicsPipeline getTerrainDirectShader(RenderType renderType) {
        return terrainShader;
    }

    public static GraphicsPipeline getTerrainIndirectShader(RenderType renderType) {
        return terrainShaderEarlyZ;
    }

    public static GraphicsPipeline getFastBlitPipeline() { return fastBlitPipeline; }

    public static GraphicsPipeline getGlFramebufferBlitPipeline() { return glFramebufferBlitPipeline; }

    public static GraphicsPipeline getRenderScaleBlitPipeline() { return renderScaleBlitPipeline; }

    public static GraphicsPipeline getExternalLodPipeline() { return externalLodPipeline; }

    public static GraphicsPipeline getExternalLodCompositePipeline() { return externalLodCompositePipeline; }

    public static GraphicsPipeline getExternalLodCompositeGlPipeline() { return externalLodCompositeGlPipeline; }

    public static synchronized void ensureExternalLodPipeline() {
        if (!ExternalRenderPathSupport.shouldCreateExternalLodPipeline()) {
            return;
        }
        if (externalLodPipeline == null) {
            externalLodPipeline = createPipeline("external_lod", "lod", "lod", CustomVertexFormat.EXTERNAL_LOD);
        }
        if (externalLodCompositePipeline == null) {
            externalLodCompositePipeline = createPipeline("external_lod_composite", "composite", "composite", CustomVertexFormat.NONE);
        }
        if (externalLodCompositeGlPipeline == null) {
            externalLodCompositeGlPipeline = createPipeline("external_lod_composite", "composite_gl", "composite", CustomVertexFormat.NONE);
        }
    }

    public static synchronized void evictExternalLodRenderPass(RenderPass deadPass) {
        if (deadPass == null) {
            return;
        }
        if (externalLodPipeline != null) {
            externalLodPipeline.evictRenderPass(deadPass);
        }
        if (externalLodCompositePipeline != null) {
            externalLodCompositePipeline.evictRenderPass(deadPass);
        }
        if (externalLodCompositeGlPipeline != null) {
            externalLodCompositeGlPipeline.evictRenderPass(deadPass);
        }
    }

    public static synchronized void invalidateExternalLodPipelines() {
        if (externalLodPipeline != null) {
            externalLodPipeline.scheduleCleanUp();
            externalLodPipeline = null;
        }
        if (externalLodCompositePipeline != null) {
            externalLodCompositePipeline.scheduleCleanUp();
            externalLodCompositePipeline = null;
        }
        if (externalLodCompositeGlPipeline != null) {
            externalLodCompositeGlPipeline.scheduleCleanUp();
            externalLodCompositeGlPipeline = null;
        }
    }

    public static void destroyPipelines() {
        terrainShaderEarlyZ.cleanUp();
        terrainShader.cleanUp();
        fastBlitPipeline.cleanUp();
        glFramebufferBlitPipeline.cleanUp();
        renderScaleBlitPipeline.cleanUp();
        if (externalLodPipeline != null) {
            externalLodPipeline.cleanUp();
            externalLodPipeline = null;
        }
        if (externalLodCompositePipeline != null) {
            externalLodCompositePipeline.cleanUp();
            externalLodCompositePipeline = null;
        }
        if (externalLodCompositeGlPipeline != null) {
            externalLodCompositeGlPipeline.cleanUp();
            externalLodCompositeGlPipeline = null;
        }
        ExternalTerrainRenderBridge.clearBuffers();
    }
}
