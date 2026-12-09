package net.vulkanmod.compat.external;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.minecraft.client.Minecraft;
import net.vulkanmod.compat.observer.CompatProfiler;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;
import net.vulkanmod.gl.GlBuffer;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.gl.GlVertexArray;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.MainDepthSnapshot;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.memory.IndexBuffer;
import net.vulkanmod.vulkan.memory.MemoryType;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.VertexBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.SamplerTextureSlot;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

public final class ExternalTerrainRenderBridge {
    private static final Logger LOGGER = LogManager.getLogger("VulkanMod");
    private static final String DEBUG_DRAW_PROPERTY = "vulkanmod.compat.externalLod.debugDraw";
    private static final boolean DEBUG_DRAW_ENABLED = Boolean.getBoolean(DEBUG_DRAW_PROPERTY);
    private static final long DIAGNOSTIC_INTERVAL_MS = 2_000L;
    private static final long FOG_CACHE_TTL_MS = 5_000L;
    private static final float DEFAULT_FAR_CLIP = 2048.0f;
    private static final float DENSE_VANILLA_FOG_END_MAX = 48.0f;
    private static final float MIN_NON_DENSE_FOG_END = 128.0f;
    private static final float MIN_NON_DENSE_FOG_SPAN = 32.0f;
    private static final float MAX_NOISE_INTENSITY = 0.25f;

    private static final Int2ReferenceOpenHashMap<VertexUpload> VERTEX_UPLOADS = new Int2ReferenceOpenHashMap<>();
    private static final Int2ReferenceOpenHashMap<IndexUpload> INDEX_UPLOADS = new Int2ReferenceOpenHashMap<>();
    private static GlBuffer lastIndexGlBuffer;
    private static IndexUpload lastIndexUpload;
    private static final DrawDiagnostics DIAGNOSTICS = new DrawDiagnostics();
    private static long dhSubmittedDraws;

    private static final MappedBuffer COMBINED_MATRIX = new MappedBuffer(16 * Float.BYTES);
    private static final FloatBuffer COMBINED_MATRIX_FLOAT_VIEW = COMBINED_MATRIX.buffer.asFloatBuffer();
    private static final MappedBuffer MODEL_OFFSET_AND_Y_OFFSET = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer RENDER_PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer FOG_COLOR = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer FOG_PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer FOG_CONFIG = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer HEIGHT_FOG_PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer HEIGHT_FOG_CONFIG = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer NOISE_PARAMS = new MappedBuffer(4 * Float.BYTES);

    private static final CachedDhFogState CACHED_DH_FOG = new CachedDhFogState();
    private static final FallbackOffscreenTarget FALLBACK_TARGET = new FallbackOffscreenTarget();

    private static GlFramebuffer trackedDhFramebuffer;
    private static GlFramebuffer dirtyDhSourceFbo;
    private static VulkanImage dirtyDhColorImage;
    private static boolean dirtyDhColorBottomUp;
    private static long retiredRenderPassCount;
    private static boolean dirtyFallbackTarget;
    private static boolean fallbackDepthInitialized;
    private static long fallbackDepthFrameStamp = Long.MIN_VALUE;
    private static int fallbackDepthFrameIndex = -1;
    private static long fallbackDepthCommandBuffer;
    private static boolean resizeCallbackRegistered;
    private static boolean loggedFirstDraw;
    private static boolean loggedFirstComposite;

    private static long fogCaptureGeneration;
    private static boolean passCacheValid;
    private static long passFrameStamp = Long.MIN_VALUE;
    private static int passFrameIndex = -1;
    private static long passCommandBuffer;
    private static long passCommandBufferEpoch = -1L;
    private static int passProgramId;
    private static long passProgramStateToken;
    private static boolean passClipDepthZeroToOne;
    private static boolean passBlendEnabled;
    private static long passFogCaptureGeneration = -1L;
    private static GraphicsPipeline passPipeline;
    private static RenderPass passRenderPass;
    private static PipelineState passPipelineState;
    private static boolean passBlendConstantsValid;
    private static float passBlendR;
    private static float passBlendG;
    private static float passBlendB;
    private static float passBlendA;
    private static VulkanImage passLightMap;
    private static VulkanImage passBlockAtlas;
    private static int passLightMapSourceUnit = -1;
    private static VulkanImage passLightMapSourceImage;
    private static int passBlockAtlasSourceUnit = -1;
    private static VulkanImage passBlockAtlasSourceImage;
    private static final float[] PASS_MATRIX_SNAPSHOT = new float[16];
    private static boolean passMatrixFromGl;
    private static GlProgram.UniformSlot passMatrixSlot;
    private static long passMatrixWriteVersion = Long.MIN_VALUE;

    private static int cachedUniformProgramId;
    private static long cachedUniformStateToken;
    private static int cachedUniformStorageRevision = -1;
    private static boolean cachedIsDhProgram;
    private static boolean cachedIsApplyPassProgram;
    private static GlProgram.UniformSlot cachedCombinedMatrix;
    private static GlProgram.UniformSlot cachedModelOffset;
    private static GlProgram.UniformSlot cachedCameraPos;
    private static GlProgram.UniformSlot cachedWorldYOffset;

    static {
        GlProgram.addLifecycleListener(ExternalTerrainRenderBridge::onProgramLifecycleChanged);
    }

    private ExternalTerrainRenderBridge() {
    }

    public static boolean isDebugDrawEnabled() {
        return DEBUG_DRAW_ENABLED;
    }

    public static MappedBuffer getCombinedMatrix() {
        return COMBINED_MATRIX;
    }

    public static MappedBuffer getModelOffsetAndYOffset() {
        return MODEL_OFFSET_AND_Y_OFFSET;
    }

    public static MappedBuffer getRenderParams() {
        return RENDER_PARAMS;
    }

    public static MappedBuffer getFogColor() {
        return FOG_COLOR;
    }

    public static MappedBuffer getFogParams() {
        return FOG_PARAMS;
    }

    public static MappedBuffer getFogConfig() {
        return FOG_CONFIG;
    }

    public static MappedBuffer getHeightFogParams() {
        return HEIGHT_FOG_PARAMS;
    }

    public static MappedBuffer getHeightFogConfig() {
        return HEIGHT_FOG_CONFIG;
    }

    public static MappedBuffer getNoiseParams() {
        return NOISE_PARAMS;
    }

    public static void drawElements(int mode, int count, int type, long indicesOffset) {
        if (!ExternalRenderPathSupport.shouldDrawExternalLodBridge()) {
            record(DrawOutcome.BRIDGE_DISABLED);
            return;
        }

        if (!RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
            record(DrawOutcome.NO_ACTIVE_LOD_ADAPTER,
                    DEBUG_DRAW_ENABLED ? "owner=" + RenderPathOwnership.getPathOwner(RenderPath.LOD_TERRAIN) : "");
            return;
        }

        Renderer renderer;
        try {
            renderer = Renderer.getInstance();
            if (renderer == null || !Renderer.isRecording() || Renderer.skipRendering) {
                record(DrawOutcome.NOT_RECORDING);
                return;
            }
        } catch (NullPointerException ignored) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.NOT_RECORDING, "renderer missing");
            }
            return;
        }

        ensureProgramUniformCache();
        int currentProgram = cachedUniformProgramId;
        long currentProgramStateToken = cachedUniformStateToken;
        boolean dhProgram = cachedIsDhProgram;
        if (hasPendingComposite()
                && GlFramebuffer.getBoundId() == 0
                && !dhProgram
                && !hasRequiredUniformsFromCache(false)
                && (cachedIsApplyPassProgram || count <= 6)) {
            compositePendingTarget();
            return;
        }

        if (!LodRenderContract.supportedMode(mode) || count <= 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.UNSUPPORTED_MODE_OR_COUNT, "mode=%d count=%d".formatted(mode, count));
            }
            return;
        }

        GlBuffer vertexGlBuffer = GlVertexArray.resolveExternalLodVertexBuffer(GlBuffer.getArrayBufferBound());
        GlBuffer indexGlBuffer = GlVertexArray.elementBuffer();
        if (indexGlBuffer == null) {
            indexGlBuffer = GlBuffer.getElementArrayBufferBound();
        }
        if (vertexGlBuffer == null || indexGlBuffer == null || vertexGlBuffer.getSize() == 0 || indexGlBuffer.getSize() == 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.MISSING_BUFFERS, "vertex=%s index=%s".formatted(bufferInfo(vertexGlBuffer), bufferInfo(indexGlBuffer)));
            }
            return;
        }

        if (!GlVertexArray.isCompatibleExternalLodLayout(vertexGlBuffer.getSize())) {
            if (hasPendingComposite() && GlFramebuffer.getBoundId() == 0) {
                compositePendingTarget();
                return;
            }
            record(DrawOutcome.UNSUPPORTED_DH_VERTEX_LAYOUT,
                    DEBUG_DRAW_ENABLED ? "vertexBytes=%d".formatted(vertexGlBuffer.getSize()) : "");
            return;
        }

        int vertexCount = LodRenderContract.vertexCount(vertexGlBuffer.getSize());
        if (vertexCount <= 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.EMPTY_VERTEX_BUFFER, "vertexBytes=%d".formatted(vertexGlBuffer.getSize()));
            }
            return;
        }

        IndexBuffer.IndexType indexType = switch (type) {
            case LodRenderContract.UNSIGNED_INT -> IndexBuffer.IndexType.INT;
            case LodRenderContract.UNSIGNED_SHORT -> IndexBuffer.IndexType.SHORT;
            default -> null;
        };
        if (indexType == null) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.UNSUPPORTED_INDEX_TYPE, "type=%d".formatted(type));
            }
            return;
        }

        if (indicesOffset < 0L || indicesOffset >= indexGlBuffer.getSize()) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.EMPTY_INDEX_RANGE, "count=%d offset=%d indexBytes=%d".formatted(count, indicesOffset, indexGlBuffer.getSize()));
            }
            return;
        }
        if ((indicesOffset % indexType.size) != 0L) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.MISALIGNED_INDEX_RANGE, "offset=%d indexSize=%d".formatted(indicesOffset, indexType.size));
            }
            return;
        }

        int offsetBytes = (int) indicesOffset;
        long requestedBytes = (long) count * indexType.size;
        int availableBytes = indexGlBuffer.getSize() - offsetBytes;
        int indexBytes = (int) Math.min(requestedBytes, availableBytes);
        if (indexBytes <= 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.EMPTY_INDEX_RANGE, "count=%d offset=%d indexBytes=%d".formatted(count, indicesOffset, indexGlBuffer.getSize()));
            }
            return;
        }
        if (indexBytes % indexType.size != 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.MISALIGNED_INDEX_RANGE, "bytes=%d indexSize=%d".formatted(indexBytes, indexType.size));
            }
            return;
        }

        float[] matrix = cachedCombinedMatrix != null ? cachedCombinedMatrix.writtenFloats() : null;
        float[] modelOffset = cachedModelOffset != null ? cachedModelOffset.writtenFloats() : null;
        float[] cameraPos = (dhProgram || cachedCameraPos == null) ? null : cachedCameraPos.writtenFloats();
        float[] worldYOffset = cachedWorldYOffset != null ? cachedWorldYOffset.writtenFloats() : null;
        if (!DistantHorizonsUniformContract.hasRequiredUniformValues(dhProgram, matrix, modelOffset, cameraPos, worldYOffset)) {
            record(DrawOutcome.UNSUPPORTED_UNIFORM_CONTRACT, "missing required LOD uniforms");
            return;
        }

        ensureResizeCallbackRegistered();
        GraphicsPipeline pipeline = PipelineManager.getExternalLodPipeline();
        if (pipeline == null) {
            PipelineManager.ensureExternalLodPipeline();
            pipeline = PipelineManager.getExternalLodPipeline();
            if (pipeline == null) {
                record(DrawOutcome.MISSING_PIPELINE);
                return;
            }
        }

        int firstIndex = offsetBytes / indexType.size;
        int indexCount = indexBytes / indexType.size;
        int requiredIndices = firstIndex + indexCount;
        IndexUpload upload = getOrUploadFullIndexBuffer(indexGlBuffer, indexType, requiredIndices);
        if (upload == null || upload.prefixMax == null || requiredIndices > upload.prefixMax.length) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
            }
            return;
        }
        int prefixEndMax = upload.prefixMax[requiredIndices - 1];
        if (prefixEndMax < 0 || prefixEndMax >= vertexCount) {
            if (firstIndex == 0) {
                if (DEBUG_DRAW_ENABLED) {
                    record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
                }
                return;
            }
            ByteBuffer indexData = indexGlBuffer.copyData();
            indexData.position(offsetBytes);
            indexData.limit(offsetBytes + indexBytes);
            ByteBuffer indexSlice = indexData.slice();
            indexSlice.order(indexData.order());
            if (maxIndexWithinVertexBounds(indexSlice, indexType, vertexCount) < 0) {
                if (DEBUG_DRAW_ENABLED) {
                    record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
                }
                return;
            }
        }
        IndexBuffer indexBuffer = upload.buffer;

        VertexBuffer vertexBuffer = getOrUploadVertexBuffer(vertexGlBuffer, vertexCount);

        long frameStamp = CompatProfiler.cpuFrameStart;
        int frameIndex = Renderer.getCurrentFrame();
        VkCommandBuffer currentCmd = Renderer.getCommandBuffer();
        long cmdHandle = currentCmd != null ? currentCmd.address() : 0L;
        long cmdEpoch = renderer.getCommandBufferEpoch();
        boolean clipDepthZeroToOne = VRenderSystem.isClipDepthZeroToOne();
        boolean blendEnabled = PipelineState.blendInfo.enabled;

        boolean passHit = passCacheValid
                && frameStamp == passFrameStamp
                && frameIndex == passFrameIndex
                && cmdHandle == passCommandBuffer
                && cmdEpoch == passCommandBufferEpoch
                && currentProgram == passProgramId
                && currentProgramStateToken == passProgramStateToken
                && clipDepthZeroToOne == passClipDepthZeroToOne
                && blendEnabled == passBlendEnabled
                && fogCaptureGeneration == passFogCaptureGeneration
                && matrixMatchesPassSnapshot(matrix, cachedCombinedMatrix)
                && passLightMap != null
                && passBlockAtlas != null
                && VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT) == passLightMap
                && VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT) == passBlockAtlas
                && (passLightMapSourceUnit < 0 || VTextureSelector.getImage(passLightMapSourceUnit) == passLightMapSourceImage)
                && (passBlockAtlasSourceUnit < 0 || VTextureSelector.getImage(passBlockAtlasSourceUnit) == passBlockAtlasSourceImage);

        if (!passHit) {
            int lightMapUnit = resolveUniformTextureUnit("uLightMap", 0);
            VulkanImage lightMapSource = VTextureSelector.getImage(lightMapUnit);
            VulkanImage lightMap = resolveLightMapImage(lightMapSource);

            int blockAtlasUnit = hasDeclaredOrWrittenUniform("uBlockAtlas")
                    ? resolveUniformTextureUnit("uBlockAtlas", 1)
                    : -1;
            VulkanImage blockAtlasSource = blockAtlasUnit >= 0 ? VTextureSelector.getImage(blockAtlasUnit) : null;
            VulkanImage blockAtlas = (blockAtlasSource != null && blockAtlasSource != lightMap && isValidBlockAtlas(blockAtlasSource))
                    ? blockAtlasSource
                    : null;
            boolean hasBlockAtlas = blockAtlas != null;
            VulkanImage atlasBinding = hasBlockAtlas ? blockAtlas : lightMap;

            syncPassUniforms(matrix, cachedCombinedMatrix, clipDepthZeroToOne, hasBlockAtlas);
            if (VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT) != lightMap) {
                VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT, lightMap);
            }
            if (VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT) != atlasBinding) {
                VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT, atlasBinding);
            }

            passFrameStamp = frameStamp;
            passFrameIndex = frameIndex;
            passCommandBuffer = cmdHandle;
            passCommandBufferEpoch = cmdEpoch;
            passProgramId = currentProgram;
            passProgramStateToken = currentProgramStateToken;
            passClipDepthZeroToOne = clipDepthZeroToOne;
            passBlendEnabled = blendEnabled;
            passFogCaptureGeneration = fogCaptureGeneration;
            passLightMap = lightMap;
            passBlockAtlas = atlasBinding;
            passLightMapSourceUnit = lightMapUnit;
            passLightMapSourceImage = lightMapSource;
            passBlockAtlasSourceUnit = blockAtlasUnit;
            passBlockAtlasSourceImage = blockAtlasSource;
            passPipeline = null;
            passRenderPass = null;
            passPipelineState = null;
            passBlendConstantsValid = false;
            passCacheValid = true;
        }

        writeModelOffsetAndYOffset(MODEL_OFFSET_AND_Y_OFFSET, dhProgram, modelOffset, cameraPos, worldYOffset);

        boolean directToMain = ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer();
        GlFramebuffer boundFbo = GlFramebuffer.getBoundFramebuffer();
        boolean hasIsolatedOffscreenFbo = boundFbo != null
                && !boundFbo.usesMainTargetOrientation()
                && boundFbo.getColorAttachment() != null
                && boundFbo.getDepthAttachment() != null
                && boundFbo.getFramebuffer() != null
                && boundFbo.getRenderPass() != null;

        boolean clearBoundPipelineOnClose = directToMain || !hasIsolatedOffscreenFbo;
        int prevTopology = VRenderSystem.topology;
        boolean topologyChanged = prevTopology != VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
        int prevSrcAlpha = PipelineState.blendInfo.srcAlphaFactor;
        int prevDstAlpha = PipelineState.blendInfo.dstAlphaFactor;
        boolean blendAlphaOverridden = !directToMain && blendEnabled;

        try {
            if (topologyChanged) {
                VRenderSystem.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
            }
            if (blendAlphaOverridden) {
                PipelineState.blendInfo.srcAlphaFactor = VK_BLEND_FACTOR_ONE;
                PipelineState.blendInfo.dstAlphaFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
            }

            boolean submitted;
            if (directToMain) {
                if (GlFramebuffer.getBoundId() != 0) {
                    GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                }
                GlFramebuffer.ensureDrawFramebufferRendering();
                submitLodDraw(renderer, pipeline, vertexBuffer, indexBuffer, indexCount, offsetBytes, !passHit);
                submitted = true;
            } else if (hasIsolatedOffscreenFbo) {
                GlFramebuffer.ensureDrawFramebufferRendering();
                submitLodDraw(renderer, pipeline, vertexBuffer, indexBuffer, indexCount, offsetBytes, !passHit);
                VulkanImage colorImage = boundFbo.getColorAttachment();
                trackedDhFramebuffer = boundFbo;
                dirtyDhSourceFbo = boundFbo;
                dirtyDhColorImage = colorImage;
                dirtyDhColorBottomUp = colorImage != null && colorImage.isRowsBottomUp();
                dirtyFallbackTarget = false;
                submitted = true;
            } else {
                submitted = drawIntoFallbackOffscreenTarget(renderer, vertexBuffer, indexBuffer, indexCount, offsetBytes);
            }

            if (!submitted) {
                return;
            }
            if (!loggedFirstDraw) {
                loggedFirstDraw = true;
                logFirstDrawState(GlFramebuffer.getBoundId(), hasIsolatedOffscreenFbo,
                        Renderer.isRasterRowsBottomUp());
            }
            if (dhProgram) {
                dhSubmittedDraws++;
            }
            record(DrawOutcome.SUBMITTED, DEBUG_DRAW_ENABLED
                    ? "vertices=%d indices=%d type=%s offset=%d fbo=%d direct=%s clipZ01=%s depthFun=%d blend=%s".formatted(
                            vertexCount,
                            indexCount,
                            indexType,
                            indicesOffset,
                            GlFramebuffer.getBoundId(),
                            directToMain,
                            clipDepthZeroToOne,
                            VRenderSystem.depthFun,
                            blendEnabled)
                    : "");
        } finally {
            if (topologyChanged) {
                VRenderSystem.topology = prevTopology;
            }
            if (blendAlphaOverridden) {
                PipelineState.blendInfo.srcAlphaFactor = prevSrcAlpha;
                PipelineState.blendInfo.dstAlphaFactor = prevDstAlpha;
            }
            if (clearBoundPipelineOnClose) {
                renderer.restoreGraphicsPipeline(null);
                passPipeline = null;
                passRenderPass = null;
                passPipelineState = null;
                passBlendConstantsValid = false;
            }
        }
    }

    public static void drawArrays(int mode, int first, int count) {
        if (!ExternalRenderPathSupport.shouldDrawExternalLodBridge()
                || !RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
            record(DrawOutcome.UNSUPPORTED_DRAW_ARRAYS,
                    DEBUG_DRAW_ENABLED ? "mode=%d first=%d count=%d".formatted(mode, first, count) : "");
            return;
        }

        if (GlFramebuffer.getBoundId() != 0) {
            if (captureDhFogUniforms()) {
                record(DrawOutcome.CAPTURED_DH_FOG_PASS,
                        DEBUG_DRAW_ENABLED ? "mode=%d first=%d count=%d fbo=%d".formatted(mode, first, count, GlFramebuffer.getBoundId()) : "");
            } else {
                record(DrawOutcome.SKIPPED_INTERNAL_POST_PASS,
                        DEBUG_DRAW_ENABLED ? "mode=%d first=%d count=%d fbo=%d".formatted(mode, first, count, GlFramebuffer.getBoundId()) : "");
            }
            return;
        }

        if (hasPendingComposite()) {
            compositePendingTarget();
            return;
        }

        record(DrawOutcome.UNSUPPORTED_DRAW_ARRAYS,
                DEBUG_DRAW_ENABLED ? "mode=%d first=%d count=%d".formatted(mode, first, count) : "");
    }

    public static void flushPendingCompositeIfNeeded() {
        if (!hasPendingComposite()) {
            return;
        }
        if (!ExternalRenderPathSupport.shouldDrawExternalLodBridge()
                || !RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
            clearDirtyDhTarget();
            dirtyFallbackTarget = false;
            return;
        }
        compositePendingTarget();
    }

    public static void onDrawFramebufferUnbound(GlFramebuffer previousDraw) {
        // Keep persistent GL clearDepth state intact across offscreen/main FBO transitions so
        // reverse-Z DH passes (glClearDepth(0.0)) are not clobbered before their next clear.
    }

    public static void onRenderPassEnded() {
        passPipeline = null;
        passRenderPass = null;
        passPipelineState = null;
        passBlendConstantsValid = false;
    }

    public static void onFramebufferRenderPassRetired(GlFramebuffer framebuffer, RenderPass deadRenderPass) {
        if (framebuffer == null) {
            return;
        }
        retiredRenderPassCount++;
        boolean wasTracked = framebuffer == trackedDhFramebuffer || framebuffer == dirtyDhSourceFbo;
        if (framebuffer == dirtyDhSourceFbo) {
            dirtyDhSourceFbo = null;
        }
        if (framebuffer == trackedDhFramebuffer) {
            trackedDhFramebuffer = null;
        }
        if (deadRenderPass != null && deadRenderPass == passRenderPass) {
            passRenderPass = null;
            passPipeline = null;
            passPipelineState = null;
            passBlendConstantsValid = false;
        }
        if (wasTracked && deadRenderPass != null) {
            PipelineManager.evictExternalLodRenderPass(deadRenderPass);
        }
    }

    public static void onTextureImageInvalidated(VulkanImage image) {
        if (image == null) {
            return;
        }
        if (image == dirtyDhColorImage) {
            clearDirtyDhTarget();
        }
        if (image == passLightMap || image == passBlockAtlas
                || image == passLightMapSourceImage || image == passBlockAtlasSourceImage) {
            invalidatePassCache();
        }
        if (VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT) == image) {
            VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT, null);
        }
        if (VTextureSelector.getImage(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT) == image) {
            VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT, null);
        }
    }

    public static void onBufferDeleted(int id) {
        VertexUpload vertexUpload = VERTEX_UPLOADS.remove(id);
        if (vertexUpload != null) {
            if (vertexUpload.owner != null) {
                vertexUpload.owner.setExternalLodVertexUpload(null);
            }
            vertexUpload.buffer.freeBuffer();
        }

        IndexUpload indexUpload = INDEX_UPLOADS.remove(id);
        if (indexUpload != null) {
            if (lastIndexUpload == indexUpload || (lastIndexGlBuffer != null && lastIndexGlBuffer.getId() == id)) {
                lastIndexGlBuffer = null;
                lastIndexUpload = null;
            }
            indexUpload.buffer.freeBuffer();
        }
    }

    public static void clearBuffers() {
        for (VertexUpload upload : VERTEX_UPLOADS.values()) {
            if (upload != null) {
                if (upload.owner != null) {
                    upload.owner.setExternalLodVertexUpload(null);
                }
                upload.buffer.freeBuffer();
            }
        }
        VERTEX_UPLOADS.clear();

        for (IndexUpload upload : INDEX_UPLOADS.values()) {
            if (upload != null) {
                upload.buffer.freeBuffer();
            }
        }
        INDEX_UPLOADS.clear();
        lastIndexGlBuffer = null;
        lastIndexUpload = null;

        clearDirtyDhTarget();
        invalidatePassCache();
        invalidateProgramUniformCache();
        VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT, null);
        VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT, null);
        trackedDhFramebuffer = null;
        dirtyFallbackTarget = false;
        resetFallbackDepthTracking();
        loggedFirstDraw = false;
        loggedFirstComposite = false;
        CACHED_DH_FOG.reset();
        fogCaptureGeneration++;
        FALLBACK_TARGET.dispose();
    }

    private static void onProgramLifecycleChanged(int program) {
        if (program == cachedUniformProgramId) {
            invalidateProgramUniformCache();
        }
        if (program == passProgramId) {
            invalidatePassCache();
        }
    }

    private static void invalidateProgramUniformCache() {
        cachedUniformProgramId = 0;
        cachedUniformStateToken = 0L;
        cachedUniformStorageRevision = -1;
        cachedIsDhProgram = false;
        cachedIsApplyPassProgram = false;
        cachedCombinedMatrix = null;
        cachedModelOffset = null;
        cachedCameraPos = null;
        cachedWorldYOffset = null;
    }

    private static void ensureProgramUniformCache() {
        int currentProgram = GlProgram.currentProgramId();
        long stateToken = GlProgram.currentProgramStateToken();
        int storageRevision = GlProgram.currentProgramStorageRevision();
        if (currentProgram == cachedUniformProgramId
                && stateToken == cachedUniformStateToken
                && storageRevision == cachedUniformStorageRevision) {
            return;
        }
        refreshProgramUniformCache(currentProgram, stateToken, storageRevision);
    }

    private static void refreshProgramUniformCache(int programId, long stateToken, int storageRevision) {
        cachedUniformProgramId = programId;
        cachedUniformStateToken = stateToken;
        cachedUniformStorageRevision = storageRevision;
        if (programId == 0 || stateToken == 0L) {
            cachedIsDhProgram = false;
            cachedIsApplyPassProgram = false;
            cachedCombinedMatrix = null;
            cachedModelOffset = null;
            cachedCameraPos = null;
            cachedWorldYOffset = null;
            return;
        }
        cachedIsDhProgram = hasDeclaredOrWrittenUniform("uWhiteWorld")
                || hasDeclaredOrWrittenUniform("uIsWhiteWorld")
                || hasDeclaredOrWrittenUniform("uDitherDhRendering");
        cachedIsApplyPassProgram = hasDeclaredOrWrittenUniform("uColorTexture")
                || hasDeclaredOrWrittenUniform("uDhColorTexture")
                || hasDeclaredOrWrittenUniform("gColorTexture")
                || hasDeclaredOrWrittenUniform("uCopyTexture")
                || hasDeclaredOrWrittenUniform("uSourceColorTexture");
        cachedCombinedMatrix = GlProgram.resolveCurrentUniformSlot("uCombinedMatrix");
        cachedModelOffset = GlProgram.resolveCurrentUniformSlot("uModelOffset");
        cachedCameraPos = GlProgram.resolveCurrentUniformSlot("uCameraPos");
        cachedWorldYOffset = GlProgram.resolveCurrentUniformSlot("uWorldYOffset");
    }

    private static void invalidatePassCache() {
        passCacheValid = false;
        passCommandBufferEpoch = -1L;
        passProgramStateToken = 0L;
        passMatrixSlot = null;
        passMatrixWriteVersion = Long.MIN_VALUE;
        passPipeline = null;
        passRenderPass = null;
        passPipelineState = null;
        passBlendConstantsValid = false;
        passLightMap = null;
        passBlockAtlas = null;
        passLightMapSourceUnit = -1;
        passLightMapSourceImage = null;
        passBlockAtlasSourceUnit = -1;
        passBlockAtlasSourceImage = null;
    }

    private static void clearDirtyDhTarget() {
        dirtyDhSourceFbo = null;
        dirtyDhColorImage = null;
        dirtyDhColorBottomUp = false;
    }

    private static void resetFallbackDepthTracking() {
        fallbackDepthInitialized = false;
        fallbackDepthFrameStamp = Long.MIN_VALUE;
        fallbackDepthFrameIndex = -1;
        fallbackDepthCommandBuffer = 0L;
    }

    private static boolean hasPendingComposite() {
        return dirtyDhColorImage != null || dirtyFallbackTarget;
    }

    private static void submitLodDraw(Renderer renderer, GraphicsPipeline pipeline,
                                      VertexBuffer vertexBuffer, IndexBuffer indexBuffer,
                                      int indexCount, long indexByteOffset, boolean forceUboUpload) {
        RenderPass activePass = renderer.getBoundRenderPass();
        long cmdEpoch = renderer.getCommandBufferEpoch();
        if (activePass != null) {
            PipelineState currentState = PipelineState.getCurrentPipelineState(activePass);
            float blendR = VRenderSystem.blendColor.get(0);
            float blendG = VRenderSystem.blendColor.get(1);
            float blendB = VRenderSystem.blendColor.get(2);
            float blendA = VRenderSystem.blendColor.get(3);
            boolean pipelineAlreadyBound = !forceUboUpload
                    && passPipeline == pipeline
                    && passRenderPass == activePass
                    && passPipelineState == currentState
                    && passBlendConstantsValid
                    && blendR == passBlendR
                    && blendG == passBlendG
                    && blendB == passBlendB
                    && blendA == passBlendA
                    && !currentState.stencilTestEnabled()
                    && cmdEpoch == passCommandBufferEpoch
                    && renderer.getBoundPipeline() == pipeline
                    && renderer.getBoundDescriptorPipeline() == pipeline;
            if (!pipelineAlreadyBound) {
                renderer.bindGraphicsPipeline(pipeline, currentState);
                passPipelineState = currentState;
                passBlendR = blendR;
                passBlendG = blendG;
                passBlendB = blendB;
                passBlendA = blendA;
                passBlendConstantsValid = true;
                if (forceUboUpload
                        || renderer.getBoundDescriptorPipeline() != pipeline
                        || cmdEpoch != passCommandBufferEpoch
                        || passPipeline != pipeline
                        || passRenderPass != activePass) {
                    renderer.uploadAndBindUBOs(pipeline);
                    passPipeline = pipeline;
                    passRenderPass = activePass;
                    passCommandBufferEpoch = cmdEpoch;
                }
            }
        } else {
            renderer.bindGraphicsPipeline(pipeline);
            activePass = renderer.getBoundRenderPass();
            passPipelineState = null;
            passBlendConstantsValid = false;
            if (forceUboUpload
                    || renderer.getBoundDescriptorPipeline() != pipeline
                    || cmdEpoch != passCommandBufferEpoch
                    || passPipeline != pipeline
                    || passRenderPass != activePass) {
                renderer.uploadAndBindUBOs(pipeline);
                passPipeline = pipeline;
                passRenderPass = activePass;
                passCommandBufferEpoch = cmdEpoch;
            }
        }
        renderer.pushConstants(pipeline);
        if (indexByteOffset == 0L) {
            Renderer.getDrawer().drawIndexed(vertexBuffer, indexBuffer, indexCount);
        } else {
            Renderer.getDrawer().drawIndexed(
                    vertexBuffer.getId(),
                    vertexBuffer.getOffset(),
                    indexBuffer.getId(),
                    indexBuffer.getOffset() + indexByteOffset,
                    indexBuffer.indexType.type,
                    indexCount);
        }
    }

    private static boolean drawIntoFallbackOffscreenTarget(Renderer renderer,
                                                           VertexBuffer vertexBuffer, IndexBuffer indexBuffer,
                                                           int indexCount, long indexByteOffset) {
        VulkanImage mainColor = renderer.getMainPass() != null ? renderer.getMainPass().getColorAttachment() : null;
        if (mainColor == null || mainColor.width <= 0 || mainColor.height <= 0) {
            return false;
        }
        if (!FALLBACK_TARGET.ensure(mainColor.width, mainColor.height)) {
            return false;
        }
        PipelineManager.ensureExternalLodPipeline();
        GraphicsPipeline activePipeline = PipelineManager.getExternalLodPipeline();
        if (activePipeline == null) {
            record(DrawOutcome.MISSING_PIPELINE);
            return false;
        }

        long frameStamp = CompatProfiler.cpuFrameStart;
        int frameIndex = Renderer.getCurrentFrame();
        VkCommandBuffer currentCmd = Renderer.getCommandBuffer();
        long cmdHandle = currentCmd != null ? currentCmd.address() : 0L;
        boolean newFrame = !fallbackDepthInitialized
                || frameStamp != fallbackDepthFrameStamp
                || frameIndex != fallbackDepthFrameIndex
                || cmdHandle != fallbackDepthCommandBuffer;

        try (Renderer.RenderTargetScope ignored = renderer.temporaryRenderTarget()) {
            if (!renderer.beginRendering(FALLBACK_TARGET.renderPass, FALLBACK_TARGET.framebuffer)) {
                return false;
            }
            Renderer.clearViewportScale();
            Renderer.setViewport(0, 0, FALLBACK_TARGET.width, FALLBACK_TARGET.height);
            Renderer.resetScissor();

            if (!dirtyFallbackTarget) {
                clearFallbackTarget(newFrame);
                fallbackDepthInitialized = true;
                fallbackDepthFrameStamp = frameStamp;
                fallbackDepthFrameIndex = frameIndex;
                fallbackDepthCommandBuffer = cmdHandle;
            }

            submitLodDraw(renderer, activePipeline, vertexBuffer, indexBuffer, indexCount, indexByteOffset, true);
            passPipeline = null;
            passRenderPass = null;
            passPipelineState = null;
            passBlendConstantsValid = false;
            dirtyFallbackTarget = true;
            clearDirtyDhTarget();
            return true;
        }
    }

    private static void clearFallbackTarget(boolean clearDepth) {
        float prevR = VRenderSystem.clearColor.get(0);
        float prevG = VRenderSystem.clearColor.get(1);
        float prevB = VRenderSystem.clearColor.get(2);
        float prevA = VRenderSystem.clearColor.get(3);
        float prevDepth = VRenderSystem.clearDepthValue;
        try {
            VRenderSystem.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            int mask = GL11.GL_COLOR_BUFFER_BIT;
            if (clearDepth) {
                boolean reverseZ = VRenderSystem.depthFun == GL11.GL_GREATER || VRenderSystem.depthFun == GL11.GL_GEQUAL;
                VRenderSystem.clearDepth(reverseZ ? 0.0 : 1.0);
                mask |= GL11.GL_DEPTH_BUFFER_BIT;
            }
            Renderer.clearAttachments(mask);
        } finally {
            VRenderSystem.setClearColor(prevR, prevG, prevB, prevA);
            VRenderSystem.clearDepth(prevDepth);
        }
    }

    private static void compositePendingTarget() {
        Renderer renderer;
        try {
            renderer = Renderer.getInstance();
            if (renderer == null || !Renderer.isRecording() || Renderer.skipRendering || renderer.getMainPass() == null) {
                clearDirtyDhTarget();
                dirtyFallbackTarget = false;
                return;
            }
        } catch (NullPointerException ignored) {
            clearDirtyDhTarget();
            dirtyFallbackTarget = false;
            return;
        }

        VulkanImage sourceColor = dirtyDhColorImage;
        boolean sourceBottomUp = dirtyDhColorBottomUp;
        boolean useFallback = dirtyFallbackTarget && sourceColor == null;
        clearDirtyDhTarget();
        dirtyFallbackTarget = false;
        passPipeline = null;
        passRenderPass = null;
        passPipelineState = null;
        passBlendConstantsValid = false;

        if (sourceColor == null && useFallback) {
            sourceColor = FALLBACK_TARGET.colorImage;
            sourceBottomUp = false;
        }

        if (sourceColor == null || sourceColor.getId() == 0 || sourceColor.getImageView() == 0) {
            return;
        }

        PipelineManager.ensureExternalLodPipeline();
        GraphicsPipeline compositePipeline = sourceBottomUp
                ? PipelineManager.getExternalLodCompositeGlPipeline()
                : PipelineManager.getExternalLodCompositePipeline();
        if (compositePipeline == null) {
            record(DrawOutcome.MISSING_PIPELINE, "composite pipeline missing");
            return;
        }

        int entryBoundFbo = GlFramebuffer.getBoundId();
        int entryDepthFun = VRenderSystem.depthFun;
        float entryClearDepth = VRenderSystem.clearDepthValue;
        boolean entryClipZ01 = VRenderSystem.isClipDepthZeroToOne();
        boolean entryCull = VRenderSystem.cull;
        int entryCullFace = VRenderSystem.cullFace;
        int entryFrontFace = VRenderSystem.frontFace;

        int savedVx = Renderer.getViewportBox(0);
        int savedVy = Renderer.getViewportBox(1);
        int savedVw = Renderer.getViewportBox(2);
        int savedVh = Renderer.getViewportBox(3);
        boolean savedVpInit = Renderer.isViewportInitialized();
        long savedVpRev = Renderer.getViewportRevision();
        boolean savedGlVp = Renderer.isGlViewportSelection();
        int savedLogicalW = renderer.getViewportLogicalWidth();
        int savedLogicalH = renderer.getViewportLogicalHeight();

        // Ensure any non-main pass (such as dhFbo) is ended so sourceColor reaches SHADER_READ_ONLY_OPTIMAL.
        RenderPass activePass = renderer.getBoundRenderPass();
        VulkanImage mainColor = renderer.getMainPass().getColorAttachment();
        if (activePass != null && activePass.getFramebuffer().getColorAttachment() != mainColor) {
            renderer.endRenderPass();
            activePass = null;
        }

        if (sourceColor.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) {
            if (renderer.getBoundRenderPass() != null) {
                renderer.endRenderPass();
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkCommandBuffer cmd = Renderer.getCommandBuffer();
                if (cmd != null) {
                    sourceColor.readOnlyLayout(stack, cmd);
                }
            }
        }

        if (renderer.getBoundRenderPass() == null) {
            renderer.getMainPass().rebindMainTarget();
        }
        RenderPass mainPass = renderer.getBoundRenderPass();
        if (mainPass == null) {
            return;
        }
        int policyLogicalW = renderer.getViewportLogicalWidth();
        int policyLogicalH = renderer.getViewportLogicalHeight();

        try (PipelineStateGuard ignored = new PipelineStateGuard(1L << SamplerTextureSlot.EXTERNAL_LOD_COLOR_SLOT, true)) {
            if (policyLogicalW > 0 && policyLogicalH > 0) {
                Renderer.setViewport(0, 0, policyLogicalW, policyLogicalH);
            } else {
                Framebuffer target = mainPass.getFramebuffer();
                Renderer.setViewport(0, 0, target.getWidth(), target.getHeight());
            }
            Renderer.resetScissor();

            VTextureSelector.bindTexture(SamplerTextureSlot.EXTERNAL_LOD_COLOR_SLOT, sourceColor);
            VRenderSystem.setPrimitiveTopologyGL(GL11.GL_TRIANGLES);
            VRenderSystem.disableCull();
            VRenderSystem.enableDepthTest();
            VRenderSystem.depthMask(false);
            VRenderSystem.depthFunc(GL11.GL_EQUAL);
            VRenderSystem.colorMask(true, true, true, true);
            VRenderSystem.disableStencilTest();
            VRenderSystem.enableBlend();
            VRenderSystem.blendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            VRenderSystem.blendEquation(GL14.GL_FUNC_ADD);

            renderer.bindGraphicsPipeline(compositePipeline);
            renderer.uploadAndBindUBOs(compositePipeline);
            Renderer.recordRasterWrite();
            VK11.vkCmdDraw(Renderer.getCommandBuffer(), 3, 1, 0, 0);

            if (!loggedFirstComposite) {
                loggedFirstComposite = true;
                logFirstCompositeState(sourceColor.width, sourceColor.height, sourceBottomUp, useFallback,
                        entryBoundFbo, entryDepthFun, entryClearDepth, entryClipZ01,
                        entryCull, entryCullFace, entryFrontFace);
            }
            record(DrawOutcome.COMPOSITED, DEBUG_DRAW_ENABLED
                    ? "src=%dx%d bottomUp=%s fallback=%s".formatted(sourceColor.width, sourceColor.height, sourceBottomUp, useFallback)
                    : "");
        } finally {
            int restoreLogicalW = savedLogicalW > 0 && savedLogicalH > 0 ? savedLogicalW : policyLogicalW;
            int restoreLogicalH = savedLogicalW > 0 && savedLogicalH > 0 ? savedLogicalH : policyLogicalH;
            Renderer.setViewportScale(restoreLogicalW, restoreLogicalH);
            if (savedVpInit && savedVh > 0) {
                Renderer.setViewport(savedVx, savedVy, savedVw, savedVh);
                Renderer.restoreViewportRevision(savedVpRev, savedGlVp);
            }
        }
    }

    private static void logFirstDrawState(int boundFbo, boolean hasIsolatedOffscreenFbo, boolean bottomUp) {
        int flags = Math.round(RENDER_PARAMS.getFloat(8));
        boolean isWhiteWorld = (flags & 1) != 0;
        boolean clipZ01 = (flags & 2) != 0;
        boolean hasBlockAtlas = (flags & 4) != 0;
        LOGGER.info(
                "[VulkanMod][external_lod] first draw: boundFbo={} hasIsolatedOffscreenFbo={} bottomUp={} depthFun={} clearDepth={} clipZ01={} cull={} cullFace={} frontFace={} isWhiteWorld={} hasBlockAtlas={} fogRange=[{}..{}] fogFalloff={} heightMix={} fogColor=({},{},{},{}) noise=({},{})",
                boundFbo,
                hasIsolatedOffscreenFbo,
                bottomUp,
                VRenderSystem.depthFun,
                VRenderSystem.clearDepthValue,
                clipZ01,
                VRenderSystem.cull,
                VRenderSystem.cullFace,
                VRenderSystem.frontFace,
                isWhiteWorld,
                hasBlockAtlas,
                FOG_PARAMS.getFloat(0),
                FOG_PARAMS.getFloat(4),
                Math.round(FOG_CONFIG.getFloat(4)),
                Math.round(FOG_CONFIG.getFloat(12)),
                FOG_COLOR.getFloat(0),
                FOG_COLOR.getFloat(4),
                FOG_COLOR.getFloat(8),
                FOG_COLOR.getFloat(12),
                NOISE_PARAMS.getFloat(0) > 0.5f,
                NOISE_PARAMS.getFloat(8));
    }

    private static void logFirstCompositeState(int srcW, int srcH, boolean bottomUp, boolean fallback,
                                               int boundFbo, int depthFun, float clearDepth, boolean clipZ01,
                                               boolean cull, int cullFace, int frontFace) {
        int flags = Math.round(RENDER_PARAMS.getFloat(8));
        boolean isWhiteWorld = (flags & 1) != 0;
        LOGGER.info(
                "[VulkanMod][external_lod] first composite: src={}x{} boundFbo={} hasIsolatedOffscreenFbo={} bottomUp={} fallback={} depthFun={} clearDepth={} clipZ01={} cull={} cullFace={} frontFace={} isWhiteWorld={} fogRange=[{}..{}] fogColor=({},{},{},{}) noise=({},{})",
                srcW,
                srcH,
                boundFbo,
                !fallback,
                bottomUp,
                fallback,
                depthFun,
                clearDepth,
                clipZ01,
                cull,
                cullFace,
                frontFace,
                isWhiteWorld,
                FOG_PARAMS.getFloat(0),
                FOG_PARAMS.getFloat(4),
                FOG_COLOR.getFloat(0),
                FOG_COLOR.getFloat(4),
                FOG_COLOR.getFloat(8),
                FOG_COLOR.getFloat(12),
                NOISE_PARAMS.getFloat(0) > 0.5f,
                NOISE_PARAMS.getFloat(8));
    }

    private static void ensureResizeCallbackRegistered() {
        if (resizeCallbackRegistered) {
            return;
        }
        Renderer renderer = Renderer.getInstance();
        if (renderer != null) {
            resizeCallbackRegistered = true;
            renderer.addOnResizeCallback(() -> {
                clearDirtyDhTarget();
                invalidatePassCache();
                trackedDhFramebuffer = null;
                dirtyFallbackTarget = false;
                resetFallbackDepthTracking();
                FALLBACK_TARGET.dispose();
                PipelineManager.invalidateExternalLodPipelines();
            });
        }
    }

    private static int resolveUniformTextureUnit(String uniformName, int defaultUnit) {
        int[] uniform = GlProgram.getWrittenIntUniform(uniformName);
        int requested = (uniform != null && uniform.length > 0) ? uniform[0] : defaultUnit;
        return (requested >= 0 && requested < VTextureSelector.SIZE) ? requested : defaultUnit;
    }

    private static VulkanImage resolveLightMapImage(VulkanImage candidate) {
        if (isValidLightMap(candidate)) {
            return candidate;
        }

        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.gameRenderer != null && minecraft.gameRenderer.lightTexture() != null) {
                int lightTexId = minecraft.gameRenderer.lightTexture().lightTexture.getId();
                GlTexture glLightTex = GlTexture.getTexture(lightTexId);
                if (glLightTex != null && isValidLightMap(glLightTex.getVulkanImage())) {
                    return glLightTex.getVulkanImage();
                }
            }
        } catch (RuntimeException ignored) {
        }

        VulkanImage vanillaSlot = VTextureSelector.getImage(2);
        if (isValidLightMap(vanillaSlot)) {
            return vanillaSlot;
        }
        if (candidate != null && candidate.getId() != 0 && candidate.getImageView() != 0) {
            return candidate;
        }
        return VTextureSelector.getWhiteTexture();
    }

    private static boolean isValidLightMap(VulkanImage image) {
        return image != null
                && image.getId() != 0
                && image.getImageView() != 0
                && image.width == 16
                && image.height == 16;
    }

    static boolean isValidBlockAtlas(VulkanImage image) {
        return image != null
                && image.getId() != 0
                && image.getImageView() != 0
                && image.width >= 256
                && image.height >= 16;
    }

    static GlBuffer resolveVertexBuffer(List<GlVertexArray.Attribute> attributes, GlBuffer boundArrayBuffer) {
        if (attributes != null) {
            for (GlVertexArray.Attribute attr : attributes) {
                if (attr.location() == 0 && attr.buffer() != null) {
                    return attr.buffer();
                }
            }
            if (!attributes.isEmpty() && attributes.get(0).buffer() != null) {
                return attributes.get(0).buffer();
            }
        }
        return boundArrayBuffer;
    }

    static boolean isCompatibleVertexLayout(List<GlVertexArray.Attribute> attributes, int vertexBufferBytes) {
        if (vertexBufferBytes <= 0 || vertexBufferBytes % LodRenderContract.VERTEX_SIZE_BYTES != 0) {
            return false;
        }
        if (attributes == null || attributes.isEmpty()) {
            return true;
        }
        GlVertexArray.Attribute posAttr = null;
        for (GlVertexArray.Attribute attr : attributes) {
            if (attr.stride() != 0 && attr.stride() != LodRenderContract.VERTEX_SIZE_BYTES) {
                return false;
            }
            if (attr.divisor() != 0) {
                return false;
            }
            if (attr.location() == 0) {
                posAttr = attr;
            }
        }
        if (posAttr != null) {
            if (posAttr.offset() != 0L) {
                return false;
            }
            if (posAttr.type() == GL11.GL_FLOAT || posAttr.type() == GL11.GL_DOUBLE) {
                return false;
            }
        }
        return true;
    }

    private static VertexBuffer getOrUploadVertexBuffer(GlBuffer glBuffer, int vertexCount) {
        int version = glBuffer.getVersion();
        Object cached = glBuffer.getExternalLodVertexUpload();
        if (cached instanceof VertexUpload fastUpload && fastUpload.version == version) {
            return fastUpload.buffer;
        }

        VertexUpload upload = VERTEX_UPLOADS.get(glBuffer.getId());
        if (upload != null && upload.version == version) {
            glBuffer.setExternalLodVertexUpload(upload);
            return upload.buffer;
        }

        if (upload != null) {
            upload.buffer.freeBuffer();
        }

        int uploadBytes = vertexCount * CustomVertexFormat.EXTERNAL_LOD.getVertexSize();
        int allocBytes = Math.max(glBuffer.getSize(), uploadBytes);
        ByteBuffer data = glBuffer.copyData();
        VertexBuffer vertexBuffer = createAndUploadVertexBuffer(allocBytes, vertexCount, uploadBytes, data);
        VertexUpload created = new VertexUpload(glBuffer, vertexBuffer, version);
        VERTEX_UPLOADS.put(glBuffer.getId(), created);
        glBuffer.setExternalLodVertexUpload(created);
        return vertexBuffer;
    }

    private static VertexBuffer createAndUploadVertexBuffer(int allocBytes, int vertexCount, int uploadBytes, ByteBuffer data) {
        MemoryType gpuMem = MemoryTypes.GPU_MEM;
        UploadManager uploadManager = UploadManager.INSTANCE;
        if (shouldUseBatchedGpuUpload(gpuMem, uploadManager != null)) {
            VertexBuffer vertexBuffer = new VertexBuffer(allocBytes, gpuMem);
            ByteBuffer uploadSlice = data.duplicate();
            uploadSlice.limit(uploadSlice.position() + uploadBytes);
            uploadManager.recordUpload(vertexBuffer, 0L, uploadBytes, uploadSlice);
            return vertexBuffer;
        }
        MemoryType directMem = (gpuMem != null && !isDeviceLocalOnly(gpuMem)) ? gpuMem : MemoryTypes.HOST_MEM;
        VertexBuffer vertexBuffer = new VertexBuffer(allocBytes, directMem);
        vertexBuffer.copyToVertexBuffer(CustomVertexFormat.EXTERNAL_LOD.getVertexSize(), vertexCount, data);
        return vertexBuffer;
    }

    private static IndexUpload getOrUploadFullIndexBuffer(GlBuffer glBuffer, IndexBuffer.IndexType indexType, int minIndexCount) {
        int version = glBuffer.getVersion();
        IndexUpload upload = (glBuffer == lastIndexGlBuffer) ? lastIndexUpload : INDEX_UPLOADS.get(glBuffer.getId());
        if (upload != null
                && upload.version == version
                && upload.type == indexType
                && upload.prefixMax != null
                && minIndexCount <= upload.prefixMax.length) {
            lastIndexGlBuffer = glBuffer;
            lastIndexUpload = upload;
            return upload;
        }

        ByteBuffer fullData = glBuffer.copyData();
        int totalIndices = fullData.remaining() / indexType.size;
        if (totalIndices <= 0) {
            return null;
        }

        int totalBytes = totalIndices * indexType.size;
        int[] prefixMax = computePrefixMax(fullData, indexType, totalIndices);

        if (upload != null) {
            upload.buffer.freeBuffer();
        }

        ByteBuffer fullSlice = fullData.duplicate();
        fullSlice.limit(fullSlice.position() + totalBytes);
        IndexBuffer indexBuffer = createAndUploadIndexBuffer(totalBytes, indexType, fullSlice);

        IndexUpload created = new IndexUpload(indexBuffer, version, indexType, prefixMax);
        INDEX_UPLOADS.put(glBuffer.getId(), created);
        lastIndexGlBuffer = glBuffer;
        lastIndexUpload = created;
        return created;
    }

    private static IndexBuffer createAndUploadIndexBuffer(int totalBytes, IndexBuffer.IndexType indexType, ByteBuffer fullSlice) {
        MemoryType gpuMem = MemoryTypes.GPU_MEM;
        UploadManager uploadManager = UploadManager.INSTANCE;
        if (shouldUseBatchedGpuUpload(gpuMem, uploadManager != null)) {
            IndexBuffer indexBuffer = new IndexBuffer(totalBytes, gpuMem, indexType);
            uploadManager.recordUpload(indexBuffer, 0L, totalBytes, fullSlice);
            return indexBuffer;
        }
        MemoryType directMem = (gpuMem != null && !isDeviceLocalOnly(gpuMem)) ? gpuMem : MemoryTypes.HOST_MEM;
        IndexBuffer indexBuffer = new IndexBuffer(totalBytes, directMem, indexType);
        indexBuffer.copyBuffer(fullSlice);
        return indexBuffer;
    }

    private static boolean isDeviceLocalOnly(MemoryType memoryType) {
        return memoryType instanceof MemoryTypes.DeviceLocalMemory;
    }

    static boolean shouldUseBatchedGpuUpload(MemoryType gpuMem, boolean hasUploadManager) {
        return isDeviceLocalOnly(gpuMem) && hasUploadManager;
    }

    private static int[] computePrefixMax(ByteBuffer fullData, IndexBuffer.IndexType indexType, int totalIndices) {
        int[] prefixMax = new int[totalIndices];
        ByteBuffer indices = fullData.duplicate();
        indices.order(fullData.order());
        int currentMax = 0;
        boolean overflow = false;
        for (int i = 0; i < totalIndices; i++) {
            long index = switch (indexType) {
                case SHORT -> Short.toUnsignedInt(indices.getShort());
                case INT -> Integer.toUnsignedLong(indices.getInt());
            };
            if (overflow || index > Integer.MAX_VALUE) {
                overflow = true;
                prefixMax[i] = -1;
            } else {
                int signedIndex = (int) index;
                if (i == 0 || signedIndex > currentMax) {
                    currentMax = signedIndex;
                }
                prefixMax[i] = currentMax;
            }
        }
        return prefixMax;
    }

    private static boolean matrixMatchesPassSnapshot(float[] matrix, GlProgram.UniformSlot matrixSlot) {
        if (passMatrixFromGl && matrixSlot != null && matrixSlot == passMatrixSlot
                && matrixSlot.writeVersion() == passMatrixWriteVersion) {
            return true;
        }
        if (matrixMatchesPassSnapshot(matrix)) {
            if (matrixSlot != null) {
                passMatrixSlot = matrixSlot;
                passMatrixWriteVersion = matrixSlot.writeVersion();
            }
            return true;
        }
        return false;
    }

    private static boolean matrixMatchesPassSnapshot(float[] matrix) {
        boolean fromGl = matrix != null && matrix.length >= 16;
        if (fromGl != passMatrixFromGl) {
            return false;
        }
        if (!fromGl) {
            return false;
        }
        for (int i = 0; i < 16; i++) {
            if (Float.floatToRawIntBits(matrix[i]) != Float.floatToRawIntBits(PASS_MATRIX_SNAPSHOT[i])) {
                return false;
            }
        }
        return true;
    }

    private static void syncPassUniforms(float[] matrix, GlProgram.UniformSlot matrixSlot,
                                         boolean clipDepthZeroToOne, boolean hasBlockAtlas) {
        if (matrix != null && matrix.length >= 16) {
            COMBINED_MATRIX_FLOAT_VIEW.position(0);
            COMBINED_MATRIX_FLOAT_VIEW.put(matrix, 0, 16);
            System.arraycopy(matrix, 0, PASS_MATRIX_SNAPSHOT, 0, 16);
            passMatrixFromGl = true;
            passMatrixSlot = matrixSlot;
            passMatrixWriteVersion = matrixSlot != null ? matrixSlot.writeVersion() : Long.MIN_VALUE;
        } else {
            ByteBuffer src = VRenderSystem.getMVP().buffer.duplicate();
            src.position(0);
            src.limit(16 * Float.BYTES);
            COMBINED_MATRIX.buffer.position(0);
            COMBINED_MATRIX.buffer.put(src);
            COMBINED_MATRIX.buffer.position(0);
            passMatrixFromGl = false;
            passMatrixSlot = null;
            passMatrixWriteVersion = Long.MIN_VALUE;
        }

        boolean isWhiteWorld = getBooleanUniform("uIsWhiteWorld", "uWhiteWorld");
        RENDER_PARAMS.putFloat(0, firstFloatUniform(0.01f, "uMircoOffset", "uMicroOffset"));
        RENDER_PARAMS.putFloat(4, getFloat(GlProgram.getWrittenFloatUniform("uClipDistance"), 0, 0.0f));
        RENDER_PARAMS.putFloat(8, (float) ((isWhiteWorld ? 1 : 0) | (clipDepthZeroToOne ? 2 : 0) | (hasBlockAtlas ? 4 : 0)));
        RENDER_PARAMS.putFloat(12, getBooleanUniform("uDitherExternalLodRendering", "uDitherDhRendering") ? 1.0f : 0.0f);

        syncFogUniforms(matrix, clipDepthZeroToOne);
        syncNoiseUniforms();
    }

    private static void syncFogUniforms(float[] combinedMatrix, boolean clipDepthZeroToOne) {
        long nowMs = System.currentTimeMillis();
        float farClip = extractFarClip(combinedMatrix, clipDepthZeroToOne);

        // Live shader fog color tracks sky/horizon/underwater/Nether/End with zero frame lag.
        MappedBuffer liveFog = VRenderSystem.getShaderFogColor();
        float fogR = liveFog.getFloat(0);
        float fogG = liveFog.getFloat(4);
        float fogB = liveFog.getFloat(8);
        float fogA = liveFog.getFloat(12);

        boolean hasCachedFog = CACHED_DH_FOG.isFresh(nowMs);
        if (fogA <= 0.001f && hasCachedFog && CACHED_DH_FOG.hasColor) {
            fogR = CACHED_DH_FOG.r;
            fogG = CACHED_DH_FOG.g;
            fogB = CACHED_DH_FOG.b;
            fogA = CACHED_DH_FOG.a;
        }

        float vanillaFogStart = 0.0f;
        float vanillaFogEnd = Float.POSITIVE_INFINITY;
        try {
            vanillaFogStart = RenderSystem.getShaderFogStart();
            vanillaFogEnd = RenderSystem.getShaderFogEnd();
        } catch (RuntimeException ignored) {
        }

        float farStart;
        float farEnd;
        float farMin = 0.0f;
        float farRangeVal = 1.0f;
        float farDensity = 2.5f;
        int farFalloffType = 2;
        boolean useSphericalFog = true;
        int heightMixMode = 0;

        float heightStart = 0.0f;
        float heightEnd = 128.0f;
        float heightRefY = 64.0f;
        float heightDensity = 0.0f;
        float heightMin = 0.0f;
        float heightRangeVal = 1.0f;
        int heightFalloffType = 0;
        int heightFlags = 0;

        if (isDenseVanillaFog(vanillaFogStart, vanillaFogEnd)) {
            // Underwater, lava, blindness, or very short dense fog takes precedence.
            farStart = Math.max(0.0f, vanillaFogStart);
            farEnd = Math.max(farStart + 1.0f, vanillaFogEnd);
            farDensity = 1.0f;
            farFalloffType = 0;
        } else if (hasCachedFog && CACHED_DH_FOG.hasFarRange) {
            float scale = resolveFogScale(CACHED_DH_FOG.fogScale, farClip);
            float[] farRange = resolveFogRange(
                    CACHED_DH_FOG.farStart, CACHED_DH_FOG.farLength, CACHED_DH_FOG.farRangeIsEnd, scale, 16.0f);
            farRange = enforceNonDenseFarFogFloor(farRange[0], farRange[1]);
            farStart = farRange[0];
            farEnd = farRange[1];
            farMin = clamp01(CACHED_DH_FOG.farMin);
            farRangeVal = clamp01(CACHED_DH_FOG.farRange);
            farDensity = Math.max(0.0f, CACHED_DH_FOG.farDensity);
            farFalloffType = clampFalloffType(CACHED_DH_FOG.farFalloffType);
            useSphericalFog = CACHED_DH_FOG.useSphericalFog;

            if (CACHED_DH_FOG.isHeightFogActive()) {
                float vScale = resolveVerticalScale(CACHED_DH_FOG.verticalScale, 256.0f);
                float[] heightRange = resolveFogRange(
                        CACHED_DH_FOG.heightStart, CACHED_DH_FOG.heightLength, CACHED_DH_FOG.heightRangeIsEnd, vScale, 1.0f);
                heightStart = heightRange[0];
                heightEnd = heightRange[1];
                heightDensity = Math.max(0.0f, CACHED_DH_FOG.heightDensity);
                heightMin = clamp01(CACHED_DH_FOG.heightMin);
                heightRangeVal = clamp01(CACHED_DH_FOG.heightRange);
                heightFalloffType = clampFalloffType(CACHED_DH_FOG.heightFalloffType);
                heightMixMode = CACHED_DH_FOG.heightMixMode;
                heightFlags = 1
                        | (CACHED_DH_FOG.heightBasedOnCamera ? 2 : 0)
                        | (CACHED_DH_FOG.heightAppliesUp ? 4 : 0)
                        | (CACHED_DH_FOG.heightAppliesDown ? 8 : 0);
                if (!CACHED_DH_FOG.heightBasedOnCamera && CACHED_DH_FOG.hasCameraBlockYPos) {
                    heightRefY = CACHED_DH_FOG.heightBase - CACHED_DH_FOG.cameraBlockYPos;
                    heightFlags |= 16;
                } else {
                    heightRefY = CACHED_DH_FOG.heightBase;
                }
            }
        } else {
            float[] farRange = enforceNonDenseFarFogFloor(farClip * 0.45f, farClip * 0.98f);
            farStart = farRange[0];
            farEnd = farRange[1];
        }

        FOG_COLOR.putFloat(0, clamp01(fogR));
        FOG_COLOR.putFloat(4, clamp01(fogG));
        FOG_COLOR.putFloat(8, clamp01(fogB));
        FOG_COLOR.putFloat(12, clamp01(fogA));

        FOG_PARAMS.putFloat(0, farStart);
        FOG_PARAMS.putFloat(4, farEnd);
        FOG_PARAMS.putFloat(8, farMin);
        FOG_PARAMS.putFloat(12, farRangeVal);

        FOG_CONFIG.putFloat(0, farDensity);
        FOG_CONFIG.putFloat(4, (float) farFalloffType);
        FOG_CONFIG.putFloat(8, useSphericalFog ? 1.0f : 0.0f);
        FOG_CONFIG.putFloat(12, (float) heightMixMode);

        HEIGHT_FOG_PARAMS.putFloat(0, heightStart);
        HEIGHT_FOG_PARAMS.putFloat(4, heightEnd);
        HEIGHT_FOG_PARAMS.putFloat(8, heightRefY);
        HEIGHT_FOG_PARAMS.putFloat(12, heightDensity);

        HEIGHT_FOG_CONFIG.putFloat(0, heightMin);
        HEIGHT_FOG_CONFIG.putFloat(4, heightRangeVal);
        HEIGHT_FOG_CONFIG.putFloat(8, (float) heightFalloffType);
        HEIGHT_FOG_CONFIG.putFloat(12, (float) heightFlags);
    }

    static float resolveFogScale(float rawScale, float fallback) {
        if (!Float.isFinite(rawScale) || rawScale <= 0.0f) {
            return fallback;
        }
        if (rawScale > 16.0f) {
            return rawScale;
        }
        if (rawScale <= 1.0f && rawScale >= 1e-6f) {
            return Math.min(65536.0f, Math.max(16.0f, 1.0f / rawScale));
        }
        return fallback;
    }

    static float resolveVerticalScale(float rawScale, float fallback) {
        if (!Float.isFinite(rawScale) || rawScale <= 0.0f) {
            return fallback;
        }
        if (rawScale > 1.0f) {
            return rawScale;
        }
        if (rawScale >= 1e-6f) {
            return Math.min(4096.0f, Math.max(16.0f, 1.0f / rawScale));
        }
        return fallback;
    }

    private static int clampFalloffType(int type) {
        if (type <= 0) {
            return 0;
        }
        return Math.min(2, type);
    }

    static boolean isDenseVanillaFog(float vanillaFogStart, float vanillaFogEnd) {
        return Float.isFinite(vanillaFogEnd)
                && Float.isFinite(vanillaFogStart)
                && vanillaFogEnd > 0.0f
                && vanillaFogEnd <= DENSE_VANILLA_FOG_END_MAX
                && vanillaFogStart < vanillaFogEnd;
    }

    static float[] enforceNonDenseFarFogFloor(float farStart, float farEnd) {
        float safeStart = Float.isFinite(farStart) ? Math.max(0.0f, farStart) : 0.0f;
        float safeEnd = Float.isFinite(farEnd) ? farEnd : safeStart + MIN_NON_DENSE_FOG_END;
        float minEnd = Math.max(safeStart + MIN_NON_DENSE_FOG_SPAN, MIN_NON_DENSE_FOG_END);
        return new float[] { safeStart, Math.max(safeEnd, minEnd) };
    }

    static float normalizeNoiseIntensity(float rawIntensity) {
        if (!Float.isFinite(rawIntensity) || rawIntensity <= 0.0f) {
            return 0.0f;
        }
        float normalized = rawIntensity > 1.0f ? rawIntensity / 100.0f : rawIntensity;
        return Math.max(0.0f, Math.min(MAX_NOISE_INTENSITY, normalized));
    }

    private static void syncNoiseUniforms() {
        boolean noiseEnabled = getBooleanUniform("uNoiseEnabled");
        float noiseSteps = Math.max(1.0f, firstFloatUniform(4.0f, "uNoiseSteps"));
        float noiseIntensity = normalizeNoiseIntensity(firstFloatUniform(0.05f, "uNoiseIntensity"));
        float noiseDropoff = Math.max(0.0f, firstFloatUniform(1024.0f, "uNoiseDropoff"));

        NOISE_PARAMS.putFloat(0, noiseEnabled ? 1.0f : 0.0f);
        NOISE_PARAMS.putFloat(4, noiseSteps);
        NOISE_PARAMS.putFloat(8, noiseIntensity);
        NOISE_PARAMS.putFloat(12, noiseDropoff);
    }

    static float[] resolveFogRange(float start, float rangeValue, boolean rangeIsEnd, float scale, float minSpan) {
        boolean normalized = Math.abs(start) <= 2.0f && Math.abs(rangeValue) <= 2.0f && scale > 16.0f;
        float resolvedStart;
        float resolvedEnd;
        if (normalized) {
            resolvedStart = Math.max(0.0f, start * scale);
            float rawEnd = rangeIsEnd ? rangeValue : (start + Math.max(rangeValue, 0.05f));
            resolvedEnd = Math.max(resolvedStart + minSpan, rawEnd * scale);
        } else {
            resolvedStart = Math.max(0.0f, start);
            float rawEnd = rangeIsEnd ? rangeValue : (resolvedStart + Math.max(rangeValue, minSpan));
            resolvedEnd = Math.max(resolvedStart + minSpan, rawEnd);
        }
        return new float[] { resolvedStart, resolvedEnd };
    }

    static boolean captureDhFogUniforms() {
        float[] fogColor = GlProgram.getWrittenFloatUniform("uFogColor");
        float[] farStart = GlProgram.getWrittenFloatUniform("uFarFogStart");
        float[] farLength = GlProgram.getWrittenFloatUniform("uFarFogLength");
        float[] farEnd = GlProgram.getWrittenFloatUniform("uFarFogEnd");
        float[] fogScale = firstFloatArray("uFogScale", "uClipLength", "uFarClipDistance");
        float[] heightStart = GlProgram.getWrittenFloatUniform("uHeightFogStart");
        float[] heightLength = GlProgram.getWrittenFloatUniform("uHeightFogLength");
        float[] heightEnd = GlProgram.getWrittenFloatUniform("uHeightFogEnd");
        float[] heightDensity = GlProgram.getWrittenFloatUniform("uHeightFogDensity");

        if (fogColor == null && farStart == null && farLength == null && farEnd == null && fogScale == null
                && heightStart == null && heightLength == null && heightEnd == null && heightDensity == null) {
            return false;
        }

        CACHED_DH_FOG.resetPerPass(System.currentTimeMillis());
        if (fogColor != null && fogColor.length >= 3) {
            CACHED_DH_FOG.r = fogColor[0];
            CACHED_DH_FOG.g = fogColor[1];
            CACHED_DH_FOG.b = fogColor[2];
            CACHED_DH_FOG.a = fogColor.length >= 4 ? fogColor[3] : 1.0f;
            CACHED_DH_FOG.hasColor = Float.isFinite(CACHED_DH_FOG.r)
                    && Float.isFinite(CACHED_DH_FOG.g)
                    && Float.isFinite(CACHED_DH_FOG.b)
                    && CACHED_DH_FOG.a > 0.001f;
        }
        if (fogScale != null && fogScale.length > 0 && Float.isFinite(fogScale[0]) && fogScale[0] > 0.0f) {
            CACHED_DH_FOG.fogScale = fogScale[0];
        }
        float[] verticalScale = GlProgram.getWrittenFloatUniform("uFogVerticalScale");
        if (verticalScale != null && verticalScale.length > 0 && Float.isFinite(verticalScale[0]) && verticalScale[0] > 0.0f) {
            CACHED_DH_FOG.verticalScale = verticalScale[0];
        }
        if (farStart != null && farStart.length > 0 && Float.isFinite(farStart[0])) {
            CACHED_DH_FOG.farStart = farStart[0];
            CACHED_DH_FOG.hasFarRange = true;
        }
        if (farLength != null && farLength.length > 0 && Float.isFinite(farLength[0])) {
            CACHED_DH_FOG.farLength = farLength[0];
            CACHED_DH_FOG.farRangeIsEnd = false;
            CACHED_DH_FOG.hasFarRange = true;
        } else if (farEnd != null && farEnd.length > 0 && Float.isFinite(farEnd[0])) {
            CACHED_DH_FOG.farLength = farEnd[0];
            CACHED_DH_FOG.farRangeIsEnd = true;
            CACHED_DH_FOG.hasFarRange = true;
        }

        float[] farMin = GlProgram.getWrittenFloatUniform("uFarFogMin");
        float[] farRange = GlProgram.getWrittenFloatUniform("uFarFogRange");
        float[] farDensity = GlProgram.getWrittenFloatUniform("uFarFogDensity");
        Integer farFalloffType = readWrittenInt("uFogFalloffType", "uFarFogFalloffType");
        Boolean useSphericalFog = readWrittenBoolean("uUseSphericalFog");
        if (farMin != null && farMin.length > 0 && Float.isFinite(farMin[0])) {
            CACHED_DH_FOG.farMin = clamp01(farMin[0]);
        }
        if (farRange != null && farRange.length > 0 && Float.isFinite(farRange[0])) {
            CACHED_DH_FOG.farRange = clamp01(farRange[0]);
        } else if (farDensity != null && farDensity.length > 0 && Float.isFinite(farDensity[0]) && farDensity[0] <= 0.0f) {
            CACHED_DH_FOG.farRange = 0.0f;
        }
        if (farDensity != null && farDensity.length > 0 && Float.isFinite(farDensity[0])) {
            CACHED_DH_FOG.farDensity = Math.max(0.0f, farDensity[0]);
        }
        if (farFalloffType != null) {
            CACHED_DH_FOG.farFalloffType = clampFalloffType(farFalloffType);
        }
        if (useSphericalFog != null) {
            CACHED_DH_FOG.useSphericalFog = useSphericalFog;
        }

        Boolean heightFogEnabled = readWrittenBoolean("uHeightFogEnabled");
        Integer heightMixMode = readWrittenInt("uHeightFogMixingMode", "uHeightFogMixMode");
        Integer heightFalloffType = readWrittenInt("uHeightFogFalloffType");
        float[] heightMin = GlProgram.getWrittenFloatUniform("uHeightFogMin");
        float[] heightRange = GlProgram.getWrittenFloatUniform("uHeightFogRange");
        Boolean heightBasedOnCamera = readWrittenBoolean("uHeightBasedOnCamera");
        Boolean heightAppliesUp = readWrittenBoolean("uHeightFogAppliesUp");
        Boolean heightAppliesDown = readWrittenBoolean("uHeightFogAppliesDown");
        Float cameraBlockYPos = readWrittenFloat("uCameraBlockYPos");

        if (heightMixMode != null) {
            CACHED_DH_FOG.heightMixMode = Math.max(0, Math.min(9, heightMixMode));
        }
        if (heightFogEnabled != null) {
            CACHED_DH_FOG.heightFogEnabled = heightFogEnabled;
        } else if (heightMixMode != null) {
            CACHED_DH_FOG.heightFogEnabled = heightMixMode > 1;
        }
        if (heightFalloffType != null) {
            CACHED_DH_FOG.heightFalloffType = clampFalloffType(heightFalloffType);
        }
        if (heightStart != null && heightStart.length > 0 && Float.isFinite(heightStart[0])) {
            CACHED_DH_FOG.heightStart = heightStart[0];
        }
        if (heightLength != null && heightLength.length > 0 && Float.isFinite(heightLength[0])) {
            CACHED_DH_FOG.heightLength = heightLength[0];
            CACHED_DH_FOG.heightRangeIsEnd = false;
        } else if (heightEnd != null && heightEnd.length > 0 && Float.isFinite(heightEnd[0])) {
            CACHED_DH_FOG.heightLength = heightEnd[0];
            CACHED_DH_FOG.heightRangeIsEnd = true;
        }
        float[] heightBase = firstFloatArray("uHeightFogBaseHeight", "uHeightFogBase");
        if (heightBase != null && heightBase.length > 0 && Float.isFinite(heightBase[0])) {
            CACHED_DH_FOG.heightBase = heightBase[0];
        }
        if (heightMin != null && heightMin.length > 0 && Float.isFinite(heightMin[0])) {
            CACHED_DH_FOG.heightMin = clamp01(heightMin[0]);
        }
        if (heightRange != null && heightRange.length > 0 && Float.isFinite(heightRange[0])) {
            CACHED_DH_FOG.heightRange = clamp01(heightRange[0]);
        }
        if (heightDensity != null && heightDensity.length > 0 && Float.isFinite(heightDensity[0])) {
            CACHED_DH_FOG.heightDensity = Math.max(0.0f, heightDensity[0]);
        }
        if (heightBasedOnCamera != null) {
            CACHED_DH_FOG.heightBasedOnCamera = heightBasedOnCamera;
        }
        if (heightAppliesUp != null) {
            CACHED_DH_FOG.heightAppliesUp = heightAppliesUp;
        }
        if (heightAppliesDown != null) {
            CACHED_DH_FOG.heightAppliesDown = heightAppliesDown;
        }
        if (cameraBlockYPos != null && Float.isFinite(cameraBlockYPos)) {
            CACHED_DH_FOG.cameraBlockYPos = cameraBlockYPos;
            CACHED_DH_FOG.hasCameraBlockYPos = true;
        }

        fogCaptureGeneration++;
        return true;
    }

    static boolean hasCachedDhFogForTest() {
        return CACHED_DH_FOG.hasFarRange || CACHED_DH_FOG.hasColor || CACHED_DH_FOG.isHeightFogActive();
    }

    static boolean cachedDhHeightFogActiveForTest() {
        return CACHED_DH_FOG.isHeightFogActive();
    }

    static int cachedDhFogFalloffTypeForTest() {
        return CACHED_DH_FOG.farFalloffType;
    }

    static int cachedDhHeightFogMixModeForTest() {
        return CACHED_DH_FOG.heightMixMode;
    }

    static float cachedDhFarFogDensityForTest() {
        return CACHED_DH_FOG.farDensity;
    }

    static void setPendingDhColorForTest(GlFramebuffer sourceFbo, VulkanImage colorImage, boolean bottomUp) {
        trackedDhFramebuffer = sourceFbo;
        dirtyDhSourceFbo = sourceFbo;
        dirtyDhColorImage = colorImage;
        dirtyDhColorBottomUp = bottomUp;
        dirtyFallbackTarget = false;
    }

    static boolean hasPendingCompositeForTest() {
        return hasPendingComposite();
    }

    static VulkanImage pendingDhColorImageForTest() {
        return dirtyDhColorImage;
    }

    static long retiredRenderPassCountForTest() {
        return retiredRenderPassCount;
    }

    static float[] cachedDhFarRangeForTest() {
        if (!CACHED_DH_FOG.hasFarRange) {
            return null;
        }
        float scale = resolveFogScale(CACHED_DH_FOG.fogScale, DEFAULT_FAR_CLIP);
        float[] range = resolveFogRange(
                CACHED_DH_FOG.farStart, CACHED_DH_FOG.farLength, CACHED_DH_FOG.farRangeIsEnd, scale, 16.0f);
        return enforceNonDenseFarFogFloor(range[0], range[1]);
    }

    static float extractFarClip(float[] matrix, boolean clipDepthZeroToOne) {
        if (matrix == null || matrix.length < 16) {
            return DEFAULT_FAR_CLIP;
        }
        // Column-major M = P * V: row 2 spatial = A * r2, row 3 spatial = -r2, m14 = A * t_z + B, m15 = -t_z.
        float r3x = matrix[3];
        float r3y = matrix[7];
        float r3z = matrix[11];
        float r3LenSq = r3x * r3x + r3y * r3y + r3z * r3z;
        if (!Float.isFinite(r3LenSq) || r3LenSq < 1e-6f) {
            return DEFAULT_FAR_CLIP;
        }
        float dot23 = matrix[2] * r3x + matrix[6] * r3y + matrix[10] * r3z;
        float a = -dot23 / r3LenSq;
        float b = matrix[14] + a * matrix[15];
        if (!Float.isFinite(a) || !Float.isFinite(b) || Math.abs(b) < 1e-6f) {
            return DEFAULT_FAR_CLIP;
        }

        float z0 = clipDepthZeroToOne ? 0.0f : -1.0f;
        float z1 = 1.0f;
        float d0 = Math.abs(a + z0) > 1e-6f ? b / (a + z0) : Float.NaN;
        float d1 = Math.abs(a + z1) > 1e-6f ? b / (a + z1) : Float.NaN;

        float best = -1.0f;
        if (Float.isFinite(d0) && d0 > best) {
            best = d0;
        }
        if (Float.isFinite(d1) && d1 > best) {
            best = d1;
        }
        if (best <= 16.0f || !Float.isFinite(best)) {
            return DEFAULT_FAR_CLIP;
        }
        return Math.min(32768.0f, Math.max(128.0f, best));
    }

    static void writeModelOffsetAndYOffset(MappedBuffer dst, boolean dhProgram, float[] modelOffset, float[] cameraPos, float[] worldYOffset) {
        float camX = dhProgram ? 0.0f : getFloat(cameraPos, 0, 0.0f);
        float camY = dhProgram ? 0.0f : getFloat(cameraPos, 1, 0.0f);
        float camZ = dhProgram ? 0.0f : getFloat(cameraPos, 2, 0.0f);
        dst.putFloat(0, getFloat(modelOffset, 0, 0.0f) - camX);
        dst.putFloat(4, getFloat(modelOffset, 1, 0.0f) - camY);
        dst.putFloat(8, getFloat(modelOffset, 2, 0.0f) - camZ);
        dst.putFloat(12, getFloat(worldYOffset, 0, 0.0f));
    }

    static void writeModelOffsetAndYOffset(MappedBuffer dst, float[] modelOffset, float[] cameraPos, float[] worldYOffset) {
        writeModelOffsetAndYOffset(dst, false, modelOffset, cameraPos, worldYOffset);
    }

    static boolean indicesWithinVertexBounds(ByteBuffer indexData, IndexBuffer.IndexType indexType, int vertexCount) {
        return maxIndexWithinVertexBounds(indexData, indexType, vertexCount) >= 0;
    }

    static int maxIndexWithinVertexBounds(ByteBuffer indexData, IndexBuffer.IndexType indexType, int vertexCount) {
        if (vertexCount <= 0) {
            return -1;
        }

        ByteBuffer indices = indexData.duplicate();
        indices.order(indexData.order());
        int maxIndex = -1;
        while (indices.remaining() >= indexType.size) {
            long index = switch (indexType) {
                case SHORT -> Short.toUnsignedInt(indices.getShort());
                case INT -> Integer.toUnsignedLong(indices.getInt());
            };

            if (index >= vertexCount) {
                return -1;
            }

            if (index > maxIndex) {
                maxIndex = (int) index;
            }
        }

        return indices.hasRemaining() ? -1 : maxIndex;
    }

    private static boolean hasRequiredUniformsFromCache(boolean dhProgram) {
        return DistantHorizonsUniformContract.hasRequiredUniformValues(dhProgram,
                cachedCombinedMatrix != null ? cachedCombinedMatrix.writtenFloats() : null,
                cachedModelOffset != null ? cachedModelOffset.writtenFloats() : null,
                (dhProgram || cachedCameraPos == null) ? null : cachedCameraPos.writtenFloats(),
                cachedWorldYOffset != null ? cachedWorldYOffset.writtenFloats() : null);
    }

    static boolean hasRequiredUniforms(boolean dhProgram) {
        ensureProgramUniformCache();
        return hasRequiredUniformsFromCache(dhProgram);
    }

    static boolean isDhProgram() {
        ensureProgramUniformCache();
        return cachedIsDhProgram;
    }

    static boolean isApplyPassProgram() {
        ensureProgramUniformCache();
        return cachedIsApplyPassProgram;
    }

    private static boolean hasDeclaredOrWrittenUniform(String name) {
        return GlProgram.getFloatUniform(name) != null || GlProgram.getIntUniform(name) != null;
    }

    private static float[] firstFloatArray(String... names) {
        for (String name : names) {
            float[] values = GlProgram.getWrittenFloatUniform(name);
            if (values != null && values.length > 0) {
                return values;
            }
        }
        return null;
    }

    private static float firstFloatUniform(float fallback, String... names) {
        for (String name : names) {
            float[] values = GlProgram.getWrittenFloatUniform(name);
            if (values != null && values.length > 0) {
                return getFloat(values, 0, fallback);
            }
        }
        return fallback;
    }

    private static float getFloat(float[] values, int index, float fallback) {
        return values != null && values.length > index ? values[index] : fallback;
    }

    private static float clamp01(float value) {
        if (!Float.isFinite(value)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    static boolean getBooleanUniform(String... names) {
        for (String name : names) {
            int[] ints = GlProgram.getWrittenIntUniform(name);
            if (ints != null && ints.length > 0 && ints[0] != 0) return true;
            float[] floats = GlProgram.getWrittenFloatUniform(name);
            if (floats != null && floats.length > 0 && floats[0] != 0.0f) return true;
        }
        return false;
    }

    private static Boolean readWrittenBoolean(String... names) {
        for (String name : names) {
            int[] ints = GlProgram.getWrittenIntUniform(name);
            if (ints != null && ints.length > 0) return ints[0] != 0;
            float[] floats = GlProgram.getWrittenFloatUniform(name);
            if (floats != null && floats.length > 0) return floats[0] != 0.0f;
        }
        return null;
    }

    private static Integer readWrittenInt(String... names) {
        for (String name : names) {
            int[] ints = GlProgram.getWrittenIntUniform(name);
            if (ints != null && ints.length > 0) return ints[0];
            float[] floats = GlProgram.getWrittenFloatUniform(name);
            if (floats != null && floats.length > 0 && Float.isFinite(floats[0])) return Math.round(floats[0]);
        }
        return null;
    }

    private static Float readWrittenFloat(String... names) {
        for (String name : names) {
            float[] floats = GlProgram.getWrittenFloatUniform(name);
            if (floats != null && floats.length > 0 && Float.isFinite(floats[0])) return floats[0];
            int[] ints = GlProgram.getWrittenIntUniform(name);
            if (ints != null && ints.length > 0) return (float) ints[0];
        }
        return null;
    }

    private static String bufferInfo(GlBuffer buffer) {
        return buffer == null ? "null" : "id=%d size=%d".formatted(buffer.getId(), buffer.getSize());
    }

    private static void record(DrawOutcome outcome) {
        record(outcome, "");
    }

    public static long submittedDraws() {
        return DIAGNOSTICS.count(DrawOutcome.SUBMITTED);
    }

    public static long dhSubmittedDraws() {
        return dhSubmittedDraws;
    }

    public static String lastDrawOutcome() {
        return DIAGNOSTICS.lastOutcomeName();
    }

    private static void record(DrawOutcome outcome, String detail) {
        DIAGNOSTICS.record(outcome, detail == null ? "" : detail);
        if (DEBUG_DRAW_ENABLED && DIAGNOSTICS.shouldLog(System.currentTimeMillis(), DIAGNOSTIC_INTERVAL_MS)) {
            System.out.println("[VulkanMod][external_lod] bridge " + DIAGNOSTICS.summary());
        }
    }

    static boolean record(DrawDiagnostics diagnostics, DrawOutcome outcome, String detail, boolean debugEnabled, long nowMs) {
        if (!debugEnabled) {
            return false;
        }
        diagnostics.record(outcome, detail == null ? "" : detail);
        return diagnostics.shouldLog(nowMs, DIAGNOSTIC_INTERVAL_MS);
    }

    private static final class PipelineStateGuard implements AutoCloseable {
        private final Renderer renderer = Renderer.getInstance();
        private final boolean clearBoundPipelineOnClose;
        private final int previousTopology = VRenderSystem.topology;
        private final boolean previousDepthTest = VRenderSystem.depthTest;
        private final boolean previousDepthMask = VRenderSystem.depthMask;
        private final int previousDepthFun = VRenderSystem.depthFun;
        private final boolean previousCull = VRenderSystem.cull;
        private final int previousCullFace = VRenderSystem.cullFace;
        private final int previousFrontFace = VRenderSystem.frontFace;
        private final int previousColorMask = VRenderSystem.colorMask;
        private final boolean previousStencilTest = VRenderSystem.stencilTest;
        private final boolean previousBlendEnabled = PipelineState.blendInfo.enabled;
        private final int previousSrcRgb = PipelineState.blendInfo.srcRgbFactor;
        private final int previousDstRgb = PipelineState.blendInfo.dstRgbFactor;
        private final int previousSrcAlpha = PipelineState.blendInfo.srcAlphaFactor;
        private final int previousDstAlpha = PipelineState.blendInfo.dstAlphaFactor;
        private final int previousBlendOp = PipelineState.blendInfo.blendOp;
        private final int previousBlendOpRgb = PipelineState.blendInfo.blendOpRgb;
        private final int previousBlendOpAlpha = PipelineState.blendInfo.blendOpAlpha;
        private final boolean previousScissorEnabled = Renderer.isScissorEnabled();
        private final int previousScissorX = Renderer.getScissorBox(0);
        private final int previousScissorY = Renderer.getScissorBox(1);
        private final int previousScissorW = Renderer.getScissorBox(2);
        private final int previousScissorH = Renderer.getScissorBox(3);
        private final VTextureSelector.BindingSnapshot textureBindings;

        PipelineStateGuard(long textureUnitMask, boolean clearBoundPipelineOnClose) {
            this.textureBindings = textureUnitMask != 0L ? VTextureSelector.captureBindings(textureUnitMask) : null;
            this.clearBoundPipelineOnClose = clearBoundPipelineOnClose;
        }

        @Override
        public void close() {
            if (textureBindings != null) {
                textureBindings.restore();
            }
            VRenderSystem.topology = previousTopology;
            VRenderSystem.depthTest = previousDepthTest;
            VRenderSystem.depthMask = previousDepthMask;
            VRenderSystem.depthFun = previousDepthFun;
            VRenderSystem.cull = previousCull;
            VRenderSystem.cullFace = previousCullFace;
            VRenderSystem.frontFace = previousFrontFace;
            VRenderSystem.colorMask = previousColorMask;
            VRenderSystem.stencilTest = previousStencilTest;

            PipelineState.blendInfo.enabled = previousBlendEnabled;
            PipelineState.blendInfo.srcRgbFactor = previousSrcRgb;
            PipelineState.blendInfo.dstRgbFactor = previousDstRgb;
            PipelineState.blendInfo.srcAlphaFactor = previousSrcAlpha;
            PipelineState.blendInfo.dstAlphaFactor = previousDstAlpha;
            PipelineState.blendInfo.blendOp = previousBlendOp;
            PipelineState.blendInfo.blendOpRgb = previousBlendOpRgb;
            PipelineState.blendInfo.blendOpAlpha = previousBlendOpAlpha;
            VRenderSystem.syncGlStateCache();

            Renderer.setScissor(previousScissorX, previousScissorY, previousScissorW, previousScissorH);
            Renderer.setScissorEnabled(previousScissorEnabled);

            if (clearBoundPipelineOnClose && renderer != null) {
                renderer.restoreGraphicsPipeline(null);
            }
        }
    }

    private static final class FallbackOffscreenTarget {
        VulkanImage colorImage;
        VulkanImage depthImage;
        Framebuffer framebuffer;
        RenderPass renderPass;
        int width;
        int height;

        boolean ensure(int w, int h) {
            if (w <= 0 || h <= 0) {
                return false;
            }
            if (framebuffer != null && renderPass != null && width == w && height == h) {
                return true;
            }
            dispose();
            VulkanImage newColor = null;
            VulkanImage newDepth = null;
            Framebuffer newFramebuffer = null;
            RenderPass newRenderPass = null;
            try {
                newColor = VulkanImage.builder(w, h)
                        .setFormat(Framebuffer.DEFAULT_FORMAT)
                        .setUsage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                        .setLinearFiltering(true)
                        .setClamp(true)
                        .createVulkanImage();
                newDepth = VulkanImage.createDepthImage(Vulkan.getDefaultDepthFormat(), w, h,
                        MainDepthSnapshot.depthAttachmentUsage(), false, true);
                newFramebuffer = Framebuffer.builder(newColor, newDepth).setLinearFiltering(true).build();
                RenderPass.Builder builder = RenderPass.builder(newFramebuffer);
                builder.getColorAttachmentInfo()
                        .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                builder.getDepthAttachmentInfo()
                        .setOps(VK_ATTACHMENT_LOAD_OP_LOAD, VK_ATTACHMENT_STORE_OP_STORE)
                        .setFinalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                newRenderPass = builder.build();
                this.colorImage = newColor;
                this.depthImage = newDepth;
                this.framebuffer = newFramebuffer;
                this.renderPass = newRenderPass;
                this.width = w;
                this.height = h;
                return true;
            } catch (RuntimeException | Error failure) {
                if (newRenderPass != null) newRenderPass.cleanUp();
                if (newFramebuffer != null) newFramebuffer.cleanUp(false);
                if (newColor != null) newColor.free();
                if (newDepth != null) newDepth.free();
                return false;
            }
        }

        void dispose() {
            RenderPass oldPass = this.renderPass;
            Framebuffer oldFb = this.framebuffer;
            VulkanImage oldColor = this.colorImage;
            VulkanImage oldDepth = this.depthImage;
            this.renderPass = null;
            this.framebuffer = null;
            this.colorImage = null;
            this.depthImage = null;
            this.width = 0;
            this.height = 0;
            resetFallbackDepthTracking();
            if (oldPass != null) {
                PipelineManager.evictExternalLodRenderPass(oldPass);
                oldPass.cleanUp();
            }
            if (oldFb != null) oldFb.cleanUp(false);
            if (oldColor != null) oldColor.free();
            if (oldDepth != null) oldDepth.free();
        }
    }

    private static final class CachedDhFogState {
        long updatedAtMs;
        boolean hasColor;
        float r, g, b, a = 1.0f;
        boolean hasFarRange;
        float fogScale;
        float verticalScale;
        float farStart;
        float farLength;
        boolean farRangeIsEnd;
        float farMin;
        float farRange = 1.0f;
        float farDensity = 2.5f;
        int farFalloffType;
        boolean useSphericalFog = true;

        boolean heightFogEnabled;
        int heightMixMode;
        int heightFalloffType;
        float heightStart;
        float heightLength;
        boolean heightRangeIsEnd;
        float heightBase = 64.0f;
        float heightMin;
        float heightRange = 1.0f;
        float heightDensity = 2.5f;
        boolean heightBasedOnCamera;
        boolean heightAppliesUp = true;
        boolean heightAppliesDown = true;
        boolean hasCameraBlockYPos;
        float cameraBlockYPos;

        boolean isFresh(long nowMs) {
            return updatedAtMs > 0L && (nowMs - updatedAtMs) <= FOG_CACHE_TTL_MS;
        }

        boolean isHeightFogActive() {
            return heightFogEnabled
                    && heightMixMode > 1
                    && (heightAppliesUp || heightAppliesDown)
                    && (heightMin > 0.0001f || heightRange > 0.0001f);
        }

        void resetPerPass(long nowMs) {
            reset();
            updatedAtMs = nowMs;
        }

        void reset() {
            updatedAtMs = 0L;
            hasColor = false;
            r = g = b = 0.0f;
            a = 1.0f;
            hasFarRange = false;
            fogScale = 0.0f;
            verticalScale = 0.0f;
            farStart = 0.0f;
            farLength = 0.0f;
            farRangeIsEnd = false;
            farMin = 0.0f;
            farRange = 1.0f;
            farDensity = 2.5f;
            farFalloffType = 0;
            useSphericalFog = true;
            heightFogEnabled = false;
            heightMixMode = 0;
            heightFalloffType = 0;
            heightStart = 0.0f;
            heightLength = 0.0f;
            heightRangeIsEnd = false;
            heightBase = 64.0f;
            heightMin = 0.0f;
            heightRange = 1.0f;
            heightDensity = 2.5f;
            heightBasedOnCamera = false;
            heightAppliesUp = true;
            heightAppliesDown = true;
            hasCameraBlockYPos = false;
            cameraBlockYPos = 0.0f;
        }
    }

    enum DrawOutcome {
        SUBMITTED,
        COMPOSITED,
        CAPTURED_DH_FOG_PASS,
        SKIPPED_INTERNAL_POST_PASS,
        BRIDGE_DISABLED,
        UNSUPPORTED_MODE_OR_COUNT,
        NOT_RECORDING,
        MISSING_BUFFERS,
        EMPTY_VERTEX_BUFFER,
        UNSUPPORTED_INDEX_TYPE,
        EMPTY_INDEX_RANGE,
        MISALIGNED_INDEX_RANGE,
        OUT_OF_BOUNDS_INDICES,
        MISSING_PIPELINE,
        NO_ACTIVE_LOD_ADAPTER,
        UNSUPPORTED_UNIFORM_CONTRACT,
        UNSUPPORTED_DH_VERTEX_LAYOUT,
        UNSUPPORTED_DRAW_ARRAYS
    }

    static final class DrawDiagnostics {
        private final long[] counts = new long[DrawOutcome.values().length];
        private DrawOutcome lastOutcome;
        private String lastDetail = "";
        private long lastLogMs;

        void record(DrawOutcome outcome, String detail) {
            counts[outcome.ordinal()]++;
            lastOutcome = outcome;
            lastDetail = detail == null ? "" : detail;
        }

        long count(DrawOutcome outcome) {
            return counts[outcome.ordinal()];
        }

        String lastOutcomeName() {
            return lastOutcome == null ? "none" : lastOutcome.name();
        }

        boolean shouldLog(long nowMs, long intervalMs) {
            if (nowMs - lastLogMs < intervalMs) {
                return false;
            }

            lastLogMs = nowMs;
            return true;
        }

        String summary() {
            long submitted = count(DrawOutcome.SUBMITTED);
            long skipped = 0;
            for (DrawOutcome outcome : DrawOutcome.values()) {
                if (outcome != DrawOutcome.SUBMITTED && outcome != DrawOutcome.COMPOSITED) {
                    skipped += count(outcome);
                }
            }

            String last = lastOutcome == null ? "none" : lastOutcome.name();
            String detail = lastDetail.isBlank() ? "" : " " + lastDetail;
            return "submitted=%d composited=%d skipped=%d last=%s%s".formatted(
                    submitted, count(DrawOutcome.COMPOSITED), skipped, last, detail);
        }
    }

    private record VertexUpload(GlBuffer owner, VertexBuffer buffer, int version) {
    }

    record IndexUpload(IndexBuffer buffer, int version, IndexBuffer.IndexType type, int[] prefixMax) {
    }
}
