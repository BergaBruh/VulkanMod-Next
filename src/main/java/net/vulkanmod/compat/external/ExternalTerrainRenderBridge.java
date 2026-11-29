package net.vulkanmod.compat.external;

import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;
import net.vulkanmod.gl.GlBuffer;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.memory.IndexBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.VertexBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

public final class ExternalTerrainRenderBridge {
    private static final String DEBUG_DRAW_PROPERTY = "vulkanmod.compat.externalLod.debugDraw";
    private static final boolean DEBUG_DRAW_ENABLED = Boolean.getBoolean(DEBUG_DRAW_PROPERTY);
    private static final long DIAGNOSTIC_INTERVAL_MS = 2_000L;

    private static final Int2ReferenceOpenHashMap<VertexUpload> VERTEX_UPLOADS = new Int2ReferenceOpenHashMap<>();
    private static final Int2ReferenceOpenHashMap<IndexUpload> INDEX_UPLOADS = new Int2ReferenceOpenHashMap<>();
    private static final DrawDiagnostics DIAGNOSTICS = new DrawDiagnostics();
    private static long dhSubmittedDraws;

    private static final MappedBuffer COMBINED_MATRIX = new MappedBuffer(16 * Float.BYTES);
    private static final MappedBuffer MODEL_OFFSET_AND_Y_OFFSET = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer RENDER_PARAMS = new MappedBuffer(4 * Float.BYTES);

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

    public static void drawElements(int mode, int count, int type, long indicesOffset) {
        if (!ExternalRenderPathSupport.shouldDrawExternalLodBridge()) {
            record(DrawOutcome.BRIDGE_DISABLED);
            return;
        }

        if (!RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
            record(DrawOutcome.NO_ACTIVE_LOD_ADAPTER,
                    "owner=" + RenderPathOwnership.getPathOwner(RenderPath.LOD_TERRAIN));
            return;
        }

        if (!LodRenderContract.supportedMode(mode) || count <= 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.UNSUPPORTED_MODE_OR_COUNT, "mode=%d count=%d".formatted(mode, count));
            }
            return;
        }

        boolean dhProgram = isDhProgram();

        try {
            if (Renderer.getInstance() == null || !Renderer.isRecording()) {
                record(DrawOutcome.NOT_RECORDING);
                return;
            }
        } catch (NullPointerException ignored) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.NOT_RECORDING, "renderer missing");
            }
            return;
        }

        GlBuffer vertexGlBuffer = GlBuffer.getArrayBufferBound();
        GlBuffer indexGlBuffer = GlBuffer.getElementArrayBufferBound();
        if (vertexGlBuffer == null || indexGlBuffer == null || vertexGlBuffer.getSize() == 0 || indexGlBuffer.getSize() == 0) {
            if (DEBUG_DRAW_ENABLED) {
                record(DrawOutcome.MISSING_BUFFERS, "vertex=%s index=%s".formatted(bufferInfo(vertexGlBuffer), bufferInfo(indexGlBuffer)));
            }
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

        int indexBytes = Math.min(count * indexType.size, Math.max(0, indexGlBuffer.getSize() - (int) indicesOffset));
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

        PipelineManager.ensureExternalLodPipeline();
        GraphicsPipeline pipeline = PipelineManager.getExternalLodPipeline();
        if (pipeline == null) {
            record(DrawOutcome.MISSING_PIPELINE);
            return;
        }

        int indexCount = indexBytes / indexType.size;
        IndexBuffer indexBuffer;
        if (indicesOffset == 0L) {
            IndexUpload upload = getOrUploadFullIndexBuffer(indexGlBuffer, indexType, indexCount);
            if (upload == null || upload.prefixMax == null || indexCount > upload.prefixMax.length) {
                if (DEBUG_DRAW_ENABLED) {
                    record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
                }
                return;
            }
            int maxIdx = upload.prefixMax[indexCount - 1];
            if (maxIdx < 0 || maxIdx >= vertexCount) {
                if (DEBUG_DRAW_ENABLED) {
                    record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
                }
                return;
            }
            indexBuffer = upload.buffer;
        } else {
            IndexUpload reusableIndexUpload = getReusableIndexUpload(indexGlBuffer, indexType, (int) indicesOffset, indexBytes, vertexCount);
            if (reusableIndexUpload != null) {
                indexBuffer = reusableIndexUpload.buffer;
            } else {
                ByteBuffer indexData = indexGlBuffer.copyData();
                indexData.position((int) indicesOffset);
                indexData.limit((int) indicesOffset + indexBytes);
                ByteBuffer indexSlice = indexData.slice();
                indexSlice.order(indexData.order());
                int maxIndex = maxIndexWithinVertexBounds(indexSlice, indexType, vertexCount);
                if (maxIndex < 0) {
                    if (DEBUG_DRAW_ENABLED) {
                        record(DrawOutcome.OUT_OF_BOUNDS_INDICES, "vertices=%d indexBytes=%d".formatted(vertexCount, indexBytes));
                    }
                    return;
                }
                indexBuffer = uploadIndexBuffer(indexGlBuffer, indexType, (int) indicesOffset, indexBytes, indexSlice, maxIndex);
            }
        }

        VertexBuffer vertexBuffer = getOrUploadVertexBuffer(vertexGlBuffer, vertexCount);

        if (!hasRequiredUniforms(dhProgram)) {
            record(DrawOutcome.UNSUPPORTED_UNIFORM_CONTRACT, "missing required LOD uniforms");
            return;
        }
        syncUniforms();

        boolean directToMain = ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer();
        var framebufferBindings = directToMain ? null : GlFramebuffer.captureBindings();
        int previousDepthFun = VRenderSystem.depthFun;
        try {
            if (directToMain) {
                if (GlFramebuffer.getBoundId() != 0) {
                    GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                }
                GlFramebuffer.ensureDrawFramebufferRendering();
            }

            VRenderSystem.depthFunc(GL11.GL_LEQUAL);
            VRenderSystem.setPrimitiveTopologyGL(mode);
            Renderer renderer = Renderer.getInstance();
            renderer.bindGraphicsPipeline(pipeline);
            renderer.uploadAndBindUBOs(pipeline);
            Renderer.getDrawer().drawIndexed(vertexBuffer, indexBuffer, indexCount);
            if (dhProgram) dhSubmittedDraws++;
            record(DrawOutcome.SUBMITTED, DEBUG_DRAW_ENABLED
                    ? "vertices=%d indices=%d type=%s offset=%d matrix=%s model=%s clip=%.2f dither=%s".formatted(
                            vertexCount,
                            indexCount,
                            indexType,
                            indicesOffset,
                            GlProgram.getFloatUniform("uCombinedMatrix") != null,
                            GlProgram.getFloatUniform("uModelOffset") != null,
                            RENDER_PARAMS.buffer.getFloat(4),
                            getBooleanUniform("uDitherExternalLodRendering", "uDitherDhRendering"))
                    : "");
        } finally {
            VRenderSystem.depthFunc(previousDepthFun);
            if (framebufferBindings != null) {
                framebufferBindings.restore();
            }
        }
    }

    public static void drawArrays(int mode, int first, int count) {
        record(DrawOutcome.UNSUPPORTED_DRAW_ARRAYS,
                "mode=%d first=%d count=%d".formatted(mode, first, count));
    }

    public static void onBufferDeleted(int id) {
        VertexUpload vertexUpload = VERTEX_UPLOADS.remove(id);
        if (vertexUpload != null) {
            vertexUpload.buffer.freeBuffer();
        }

        IndexUpload indexUpload = INDEX_UPLOADS.remove(id);
        if (indexUpload != null) {
            indexUpload.buffer.freeBuffer();
        }
    }

    public static void clearBuffers() {
        for (VertexUpload upload : VERTEX_UPLOADS.values()) {
            if (upload != null) {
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
    }

    private static VertexBuffer getOrUploadVertexBuffer(GlBuffer glBuffer, int vertexCount) {
        VertexUpload upload = VERTEX_UPLOADS.get(glBuffer.getId());
        if (upload != null && upload.version == glBuffer.getVersion()) {
            return upload.buffer;
        }

        if (upload != null) {
            upload.buffer.freeBuffer();
        }

        VertexBuffer vertexBuffer = new VertexBuffer(glBuffer.getSize(), MemoryTypes.HOST_MEM);
        vertexBuffer.copyToVertexBuffer(CustomVertexFormat.EXTERNAL_LOD.getVertexSize(), vertexCount, glBuffer.copyData());
        VERTEX_UPLOADS.put(glBuffer.getId(), new VertexUpload(vertexBuffer, glBuffer.getVersion()));
        return vertexBuffer;
    }

    private static IndexUpload getOrUploadFullIndexBuffer(GlBuffer glBuffer, IndexBuffer.IndexType indexType, int minIndexCount) {
        IndexUpload upload = INDEX_UPLOADS.get(glBuffer.getId());
        if (upload != null
                && upload.version == glBuffer.getVersion()
                && upload.offset == 0
                && upload.type == indexType
                && upload.prefixMax != null
                && minIndexCount <= upload.prefixMax.length) {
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

        IndexBuffer indexBuffer = new IndexBuffer(totalBytes, MemoryTypes.HOST_MEM, indexType);
        ByteBuffer fullSlice = fullData.duplicate();
        fullSlice.limit(fullSlice.position() + totalBytes);
        indexBuffer.copyBuffer(fullSlice);

        int maxIndex = prefixMax[totalIndices - 1];
        IndexUpload created = new IndexUpload(indexBuffer, glBuffer.getVersion(), 0, totalBytes, indexType, maxIndex, prefixMax);
        INDEX_UPLOADS.put(glBuffer.getId(), created);
        return created;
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

    private static IndexUpload getReusableIndexUpload(GlBuffer glBuffer, IndexBuffer.IndexType indexType, int offset, int size, int vertexCount) {
        IndexUpload upload = INDEX_UPLOADS.get(glBuffer.getId());
        return isReusableIndexUpload(upload, glBuffer.getVersion(), offset, size, indexType, vertexCount) ? upload : null;
    }

    static boolean isReusableIndexUpload(IndexUpload upload, int version, int offset, int size, IndexBuffer.IndexType indexType, int vertexCount) {
        return upload != null
                && upload.version == version
                && upload.offset == offset
                && upload.size == size
                && upload.type == indexType
                && upload.maxIndex >= 0
                && upload.maxIndex < vertexCount;
    }

    private static IndexBuffer uploadIndexBuffer(GlBuffer glBuffer, IndexBuffer.IndexType indexType, int offset, int size, ByteBuffer indexData, int maxIndex) {
        IndexUpload upload = INDEX_UPLOADS.get(glBuffer.getId());
        if (upload != null) {
            upload.buffer.freeBuffer();
        }

        IndexBuffer indexBuffer = new IndexBuffer(size, MemoryTypes.HOST_MEM, indexType);
        ByteBuffer indexCopy = indexData.duplicate();
        indexCopy.position(0);
        indexBuffer.copyBuffer(indexCopy);
        INDEX_UPLOADS.put(glBuffer.getId(), new IndexUpload(indexBuffer, glBuffer.getVersion(), offset, size, indexType, maxIndex, null));
        return indexBuffer;
    }

    private static void syncUniforms() {
        float[] matrix = GlProgram.getFloatUniform("uCombinedMatrix");
        if (matrix != null && matrix.length >= 16) {
            FloatBuffer dst = COMBINED_MATRIX.buffer.asFloatBuffer();
            dst.position(0);
            dst.put(matrix, 0, 16);
        } else {
            ByteBuffer src = VRenderSystem.getMVP().buffer.duplicate();
            src.position(0);
            src.limit(16 * Float.BYTES);
            COMBINED_MATRIX.buffer.position(0);
            COMBINED_MATRIX.buffer.put(src);
            COMBINED_MATRIX.buffer.position(0);
        }

        writeModelOffsetAndYOffset(
                MODEL_OFFSET_AND_Y_OFFSET,
                GlProgram.getFloatUniform("uModelOffset"),
                GlProgram.getFloatUniform("uCameraPos"),
                GlProgram.getFloatUniform("uWorldYOffset"));

        boolean isWhiteWorld = getBooleanUniform("uIsWhiteWorld", "uWhiteWorld");
        boolean reverseZ = VRenderSystem.depthFun == GL11.GL_GREATER || VRenderSystem.depthFun == GL11.GL_GEQUAL;
        RENDER_PARAMS.putFloat(0, firstFloatUniform(0.01f, "uMircoOffset", "uMicroOffset"));
        RENDER_PARAMS.putFloat(4, getFloat(GlProgram.getFloatUniform("uClipDistance"), 0, 0.0f));
        RENDER_PARAMS.putFloat(8, (float) ((isWhiteWorld ? 1 : 0) | (reverseZ ? 2 : 0)));
        RENDER_PARAMS.putFloat(12, getBooleanUniform("uDitherExternalLodRendering", "uDitherDhRendering") ? 1.0f : 0.0f);
    }

    static void writeModelOffsetAndYOffset(MappedBuffer dst, float[] modelOffset, float[] cameraPos, float[] worldYOffset) {
        dst.putFloat(0, getFloat(modelOffset, 0, 0.0f) - getFloat(cameraPos, 0, 0.0f));
        dst.putFloat(4, getFloat(modelOffset, 1, 0.0f) - getFloat(cameraPos, 1, 0.0f));
        dst.putFloat(8, getFloat(modelOffset, 2, 0.0f) - getFloat(cameraPos, 2, 0.0f));
        dst.putFloat(12, getFloat(worldYOffset, 0, 0.0f));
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

    private static boolean hasRequiredUniforms(boolean dhProgram) {
        return DistantHorizonsUniformContract.hasRequiredUniformValues(dhProgram,
                GlProgram.getFloatUniform("uCombinedMatrix"),
                GlProgram.getFloatUniform("uModelOffset"),
                GlProgram.getFloatUniform("uCameraPos"),
                GlProgram.getFloatUniform("uWorldYOffset"));
    }

    private static boolean isDhProgram() {
        return hasUniform("uWhiteWorld") || hasUniform("uIsWhiteWorld") || hasUniform("uDitherDhRendering");
    }

    private static boolean hasUniform(String name) {
        return GlProgram.getFloatUniform(name) != null || GlProgram.getIntUniform(name) != null;
    }

    private static float firstFloatUniform(float fallback, String... names) {
        for (String name : names) {
            float[] values = GlProgram.getFloatUniform(name);
            if (values != null && values.length > 0) {
                return getFloat(values, 0, fallback);
            }
        }
        return fallback;
    }

    private static float getFloat(float[] values, int index, float fallback) {
        return values != null && values.length > index ? values[index] : fallback;
    }

    private static boolean getBooleanUniform(String... names) {
        for (String name : names) {
            int[] ints = GlProgram.getIntUniform(name);
            if (ints != null && ints.length > 0 && ints[0] != 0) return true;
            float[] floats = GlProgram.getFloatUniform(name);
            if (floats != null && floats.length > 0 && floats[0] != 0.0f) return true;
        }
        return false;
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
        long now = System.currentTimeMillis();
        DIAGNOSTICS.record(outcome, detail == null ? "" : detail);
        if (DEBUG_DRAW_ENABLED && DIAGNOSTICS.shouldLog(now, DIAGNOSTIC_INTERVAL_MS)) {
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

    enum DrawOutcome {
        SUBMITTED,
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
                if (outcome != DrawOutcome.SUBMITTED) {
                    skipped += count(outcome);
                }
            }

            String last = lastOutcome == null ? "none" : lastOutcome.name();
            String detail = lastDetail.isBlank() ? "" : " " + lastDetail;
            return "submitted=%d skipped=%d last=%s%s".formatted(submitted, skipped, last, detail);
        }
    }

    private record VertexUpload(VertexBuffer buffer, int version) {
    }

    record IndexUpload(IndexBuffer buffer, int version, int offset, int size, IndexBuffer.IndexType type, int maxIndex, int[] prefixMax) {
    }
}
