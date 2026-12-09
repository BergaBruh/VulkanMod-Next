package net.vulkanmod.compat.sable.flywheel;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.material.Material;
import dev.engine_room.flywheel.api.material.Transparency;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.backend.engine.CommonCrumbling;
import dev.engine_room.flywheel.backend.engine.MaterialEncoder;
import dev.engine_room.flywheel.backend.mixin.LevelRendererAccessor;
import dev.engine_room.flywheel.lib.material.SimpleMaterial;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceLocation;
import net.vulkanmod.Initializer;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

final class VulkanFlywheelDraws {
    // Texture slots shared by every Flywheel program.
    static final int TEXTURE_MATERIAL = 0;
    static final int TEXTURE_OVERLAY = 1;
    static final int TEXTURE_LIGHTMAP = 2;
    static final int TEXTURE_CRUMBLING = 3;
    static final int TEXTURE_DEPTH_RANGE = 4;
    static final int TEXTURE_COEFFICIENTS = 5;
    /** Resolve pass uses its own low slots; it runs once, after every geometry pass. */
    static final int TEXTURE_COMPOSITE_ACCUMULATE = 0;
    static final int TEXTURE_COMPOSITE_DEPTH_RANGE = 1;
    static final int TEXTURE_COMPOSITE_COEFFICIENTS = 2;
    /**
     * ponytail: synthetic verification hook, NOT a substitute for real translucent content. With
     * {@code -Dvulkanmod.compat.sable.flywheel.debug.oit=true} the first ordinary mesh of the frame is pushed
     * through the OIT passes, so the pass chain can be exercised in a world that has no fluid in it. Pair it
     * with {@code -Dvulkanmod.compat.sable.flywheel.debug.oit.alpha=true}, which gives that forced opaque
     * geometry a synthetic alpha — without it the OIT stack receives alpha 1.0 input it was never designed for.
     * Only one mesh is deferred on purpose: the wavelet stack is built for a sparse translucent stack, and
     * feeding it every opaque layer of a frame saturates it to black (a hook artifact, not a renderer defect).
     * Every log line this hook produces is marked as debug-forced.
     */
    private static final boolean DEBUG_OIT = Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.oit");
    /**
     * ponytail: separate synthetic hook for the crumbling variant ({@code debug.crumbling=true}). It uses the
     * CRUMBLING multiply blend (dst*src), so drawing it over ordinary scenery darkens whatever is behind it —
     * that darkening is the hook, not a renderer defect, which is why it is not part of the OIT debug flag.
     */
    private static final boolean DEBUG_CRUMBLING =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.crumbling");

    static final int DEFAULT_MESH_IDLE_FRAMES = 600;
    static final int DEFAULT_MESH_SWEEP_INTERVAL = 256;

    private static final Matrix4fc IDENTITY_POSE = new Matrix4f();
    private static final Matrix3fc IDENTITY_NORMAL = new Matrix3f();

    private final MeshCache<VulkanFlywheelMesh> meshes =
            new MeshCache<>(VulkanFlywheelMesh::upload, DEFAULT_MESH_IDLE_FRAMES, DEFAULT_MESH_SWEEP_INTERVAL);
    private final Map<PipelineLookupKey, VulkanFlywheelPipeline> pipelines = new HashMap<>();
    private final Map<OitPipelineLookupKey, VulkanFlywheelPipeline> oitPipelines = new HashMap<>();
    private final PipelineLookupKey pipelineProbe = new PipelineLookupKey();
    private final OitPipelineLookupKey oitPipelineProbe = new OitPipelineLookupKey();
    private final List<OitDraw> oitDraws = new ArrayList<>();
    private final FrameStorageRing<StorageBuffer> lightLutRing =
            FrameStorageRing.createVulkan("light LUT buffer", Integer.BYTES * 2);
    private final FrameStorageRing<StorageBuffer> lightSectionsRing =
            FrameStorageRing.createVulkan("light section buffer", Integer.BYTES);
    private final Vector3f scratchCamera = new Vector3f();
    private final Matrix4f scratchProjection = new Matrix4f();
    private final ByteBuffer scratchFrame =
            ByteBuffer.allocateDirect(VulkanFlywheelFrame.SIZE).order(ByteOrder.nativeOrder());
    private final long scratchFrameAddress = MemoryUtil.memAddress(scratchFrame);
    private final VulkanFlywheelPipeline.DepthBiasTracker depthBias = new VulkanFlywheelPipeline.DepthBiasTracker();
    private VulkanFlywheelShaderSources sources;
    private boolean recordedDraw;
    private boolean recordedOitDraw;
    private boolean loggedCrumbling;
    private boolean loggedAlphaFallback;
    private StorageBuffer lightLut;
    private StorageBuffer lightSections;
    private long uploadedLightVersion = Long.MIN_VALUE;
    private boolean uploadedSceneIndexed;
    private VulkanFlywheelLightLut.PreparedLut lastPreparedLut;
    private long lightLutGeneration;

    // Pass-scoped state hoisted across all instancers in a single Flywheel render pass.
    private boolean inGeometryPass;
    private Minecraft passClient;
    private Renderer passRenderer;
    private RenderPass passRenderPass;
    private RenderContext passContext;
    private Vec3i passOrigin;
    private VulkanImage passOverlay;
    private VulkanImage passLightmap;
    private VTextureSelector.BindingSnapshot passSavedBindings;
    private ResourceLocation passLastTextureLoc;
    private VulkanImage passLastTextureImg;

    void beginLight(VulkanFlywheelLightCache.Snapshot snapshot) {
        beginLight(snapshot, null);
    }

    /**
     * Ensures persistent GPU storage buffers for the light LUT and section payload match
     * {@code snapshot} and {@code renderOrigin}. Unchanged frames reuse the existing GPU buffers in
     * O(1) without allocating native staging memory or VMA buffers; updates write directly into
     * mapped VMA memory of an idle frame slot.
     */
    void beginLight(VulkanFlywheelLightCache.Snapshot snapshot, Vec3i renderOrigin) {
        if (sources == null) {
            var client = Minecraft.getInstance();
            if (client != null && client.getResourceManager() != null) {
                sources = new VulkanFlywheelShaderSources(client.getResourceManager());
            }
        }
        boolean sceneIndexed = sources != null && sources.usesSceneIndexedLightLut();
        long snapshotVersion = snapshot.version();
        byte[] packed = snapshot.packedBytes();

        boolean sectionsCurrent = lightSections != null
                && uploadedLightVersion == snapshotVersion
                && lightSectionsRing.activeVersion() == snapshotVersion;
        boolean lutCurrent = lightLut != null
                && sectionsCurrent
                && uploadedSceneIndexed == sceneIndexed
                && lastPreparedLut != null
                && lastPreparedLut.isValidForOrigin(renderOrigin);

        if (sectionsCurrent && lutCurrent) {
            // Fast path: reuse persistent GPU buffers while still marking them in-flight for the current frame.
            VulkanFlywheelLightLut.PreparedLut cachedLut = lastPreparedLut;
            lightSections = lightSectionsRing.acquire(snapshotVersion, packed.length,
                    (dstAddress, usedBytes, capacityBytes) -> writeLightSections(packed, dstAddress));
            lightLut = lightLutRing.acquire(lightLutGeneration, cachedLut.byteSize(),
                    (dstAddress, usedBytes, capacityBytes) -> cachedLut.writeToAddress(dstAddress));
            return;
        }

        StorageBuffer nextSections = lightSectionsRing.acquire(snapshotVersion, packed.length,
                (dstAddress, usedBytes, capacityBytes) -> writeLightSections(packed, dstAddress));

        VulkanFlywheelLightLut.PreparedLut prepared = VulkanFlywheelLightLut.prepare(
                snapshot.primitiveLut(), sceneIndexed, renderOrigin);
        long nextLutGeneration = ++lightLutGeneration;
        StorageBuffer nextLut = lightLutRing.acquire(nextLutGeneration, prepared.byteSize(),
                (dstAddress, usedBytes, capacityBytes) -> prepared.writeToAddress(dstAddress));

        lightSections = nextSections;
        lightLut = nextLut;
        uploadedLightVersion = snapshotVersion;
        uploadedSceneIndexed = sceneIndexed;
        lastPreparedLut = prepared;
    }

    private static void writeLightSections(byte[] packed, long dstAddress) {
        if (packed.length == 0) {
            MemoryUtil.memPutInt(dstAddress, 0);
            return;
        }
        MemoryUtil.memByteBuffer(dstAddress, packed.length).put(packed);
    }

    /**
     * End-of-frame hook called from {@code finally} blocks in Flywheel's render loop. Never throws.
     * Persistent light buffers stay alive across frames for reuse and are retired by
     * {@link #releaseLight()} / {@link #close()}.
     */
    void endLight() {
        // Persistent light buffers are retained across frames; released on demotion or engine close.
    }

    /**
     * Retires the persistent light GPU buffers via {@code MemoryManager}. Safe to call repeatedly
     * and never throws.
     */
    void releaseLight() {
        lightLut = null;
        lightSections = null;
        uploadedLightVersion = Long.MIN_VALUE;
        lastPreparedLut = null;
        lightLutRing.releaseAll();
        lightSectionsRing.releaseAll();
    }

    boolean canDraw() {
        var renderer = Renderer.getInstance();
        return renderer != null && Renderer.isRecording();
    }

    boolean hasOitDraws() {
        return !oitDraws.isEmpty();
    }

    /**
     * Hoists frame- and pass-invariant setup (textures, shader sources, external LOD FBO bridge,
     * active render pass check, camera/viewProjection, frame UBO globals, texture binding snapshot,
     * and depth bias state) once per Flywheel render pass instead of repeating per instancer.
     */
    boolean beginGeometryPass(RenderContext context, Vec3i origin) {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        var overlay = image(gameRenderer.overlayTexture().texture.getId());
        var lightmap = image(gameRenderer.lightTexture().lightTexture.getId());
        if (overlay == null || lightmap == null) {
            return false;
        }
        if (sources == null) {
            sources = new VulkanFlywheelShaderSources(client.getResourceManager());
        }

        if (ExternalRenderPathSupport.shouldDrawExternalLodBridge()
                && RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)
                && GlFramebuffer.getBoundId() != 0) {
            GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            if (VRenderSystem.clearDepthValue != 1.0f) {
                VRenderSystem.clearDepth(1.0);
            }
        }
        GlFramebuffer.ensureDrawFramebufferRendering();
        var renderer = Renderer.getInstance();
        var renderPass = renderer.getBoundRenderPass();
        if (!Renderer.isRecording() || renderPass == null) {
            return false;
        }

        var position = context.camera().getPosition();
        var camera = scratchCamera.set((float) (position.x - origin.getX()),
                (float) (position.y - origin.getY()),
                (float) (position.z - origin.getZ()));
        var projection = scratchProjection.set(context.viewProjection())
                .translate(-camera.x, -camera.y, -camera.z);
        var lights = RenderSystem.shaderLightDirections;
        VulkanFlywheelFrame.writePassGlobals(scratchFrame, projection, camera,
                ((LevelRendererAccessor) context.renderer()).flywheel$getTicks() + context.partialTick(),
                RenderSystem.getShaderFogShape().ordinal(), RenderSystem.getShaderFogColor(),
                RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                context.level().effects().constantAmbientLight(), lights[0], lights[1], origin,
                context.projection());

        passSavedBindings = VTextureSelector.captureBindings(0b111_1111);
        depthBias.begin(renderer);
        VTextureSelector.bindTexture(TEXTURE_OVERLAY, overlay);
        VTextureSelector.bindTexture(TEXTURE_LIGHTMAP, lightmap);

        passClient = client;
        passRenderer = renderer;
        passRenderPass = renderPass;
        passContext = context;
        passOrigin = origin;
        passOverlay = overlay;
        passLightmap = lightmap;
        passLastTextureLoc = null;
        passLastTextureImg = null;
        inGeometryPass = true;
        return true;
    }

    /** Writes group-invariant pose, normal, and lighting scene fields once per group/embedding. */
    void setGroupTransforms(Matrix4fc pose, Matrix3fc normal, Matrix4fc lightingMatrix,
                            int lightingSceneId, float skyLightScale) {
        Matrix4fc effectiveLightingMatrix = lightingSceneId == 0 ? pose : lightingMatrix;
        VulkanFlywheelFrame.writeGroupTransforms(scratchFrame, pose, normal,
                effectiveLightingMatrix, lightingSceneId, skyLightScale);
    }

    /** Draws every active instancer in a pre-filtered, bias-ordered snapshot within an active geometry pass. */
    void drawGroup(VulkanInstancer<?>[] activeInstancers, boolean embedded) {
        for (int i = 0, n = activeInstancers.length; i < n; i++) {
            drawInstancerInPass(activeInstancers[i], embedded);
        }
    }

    /** Restores pass-scoped texture bindings and depth bias state and drops frame-local references. */
    void endGeometryPass() {
        if (!inGeometryPass) {
            return;
        }
        inGeometryPass = false;
        var saved = passSavedBindings;
        passSavedBindings = null;
        passClient = null;
        passRenderer = null;
        passRenderPass = null;
        passContext = null;
        passOrigin = null;
        passOverlay = null;
        passLightmap = null;
        passLastTextureLoc = null;
        passLastTextureImg = null;
        try {
            if (saved != null) {
                saved.restore();
            }
        } finally {
            depthBias.end();
        }
    }

    private void drawInstancerInPass(VulkanInstancer<?> instancer, boolean embedded) {
        var upload = instancer.acquireGpuBuffer();
        if (upload == null) {
            return;
        }
        var model = instancer.model();
        if (model == null) {
            return;
        }
        var configuredMeshes = model.meshes();
        int meshCount = configuredMeshes.size();
        if (meshCount == 0) {
            return;
        }
        var type = instancer.type();
        var instances = upload.buffer();
        int count = upload.count();
        for (int i = 0; i < meshCount; i++) {
            var configured = configuredMeshes.get(i);
            var rawMesh = configured.mesh();
            if (rawMesh.indexCount() == 0) {
                continue;
            }
            var material = configured.material();
            var texture = resolvePassTexture(material.texture());
            if (texture == null) {
                continue;
            }
            var mesh = meshes.getOrUpload(rawMesh);
            boolean orderIndependent = isOrderIndependent(material);
            // The debug hook defers exactly ONE ordinary mesh, never the whole scene: the wavelet stack
            // stores 16 coefficients over the transparent depth range, so a stack dozens of layers deep
            // (what forcing every opaque mesh produces) saturates to black and tests nothing real. One
            // mesh with a synthetic alpha is the closest stand-in for actual translucent content.
            boolean debugDeferral = DEBUG_OIT && oitDraws.isEmpty();
            VulkanFlywheelFrame.writeMaterial(scratchFrame, MaterialEncoder.packProperties(material));
            if (orderIndependent || debugDeferral) {
                // Colour and transmittance cannot be resolved before every translucent mesh is known.
                var frameCopy = MemoryUtil.memAlloc(VulkanFlywheelFrame.SIZE);
                MemoryUtil.memCopy(scratchFrameAddress, MemoryUtil.memAddress(frameCopy), VulkanFlywheelFrame.SIZE);
                oitDraws.add(new OitDraw(type, material, embedded, mesh, instances, count, texture,
                        passOverlay, passLightmap, frameCopy));
                // The debug-forced mesh is left out of the opaque pass on purpose: it must come back
                // through the OIT resolve, otherwise the check could not tell a working composite from
                // one that discards everything.
                continue;
            }
            var pipeline = getOrCreatePipeline(type, material, embedded, false);
            pipeline.drawInPass(passRenderer, passRenderPass, mesh, instances, lightLut, lightSections, count,
                    scratchFrameAddress, material, texture, passOverlay, passLightmap, null, null, null, depthBias);
            if (DEBUG_CRUMBLING) {
                drawDebugCrumbling(passContext, scratchProjection, scratchCamera, passOrigin, type, material, mesh,
                        instances, count, texture, passOverlay, passLightmap);
            }
            if (!recordedDraw) {
                recordedDraw = true;
                Initializer.LOGGER.info("Recorded first native Flywheel draw: {} instances, {} indices",
                        count, mesh.indexCount());
            }
        }
    }

    private VulkanImage resolvePassTexture(ResourceLocation loc) {
        if ((loc == passLastTextureLoc || (passLastTextureLoc != null && loc.equals(passLastTextureLoc)))
                && passLastTextureImg != null) {
            return passLastTextureImg;
        }
        VulkanImage img = image(passClient.getTextureManager().getTexture(loc).getId());
        if (img != null) {
            passLastTextureLoc = loc;
            passLastTextureImg = img;
        }
        return img;
    }

    /**
     * Draws the deferred translucent meshes with ordinary alpha blending, for the frames where the
     * order-independent passes are unavailable. Without this the geometry would vanish silently.
     */
    void drawDeferredAlpha() {
        if (oitDraws.isEmpty()) return;
        var renderer = Renderer.getInstance();
        var pass = renderer.getBoundRenderPass();
        if (!Renderer.isRecording() || pass == null) {
            throw new IllegalStateException("Flywheel draw requires an active Vulkan render pass");
        }
        var saved = VTextureSelector.captureBindings(0b111_1111);
        depthBias.begin(renderer);
        try {
            var first = oitDraws.get(0);
            VTextureSelector.bindTexture(TEXTURE_OVERLAY, first.overlay());
            VTextureSelector.bindTexture(TEXTURE_LIGHTMAP, first.lightmap());
            for (int i = 0, n = oitDraws.size(); i < n; i++) {
                var entry = oitDraws.get(i);
                var pipeline = getOrCreatePipeline(entry.type(), entry.material(), entry.embedded(), false);
                pipeline.drawInPass(renderer, pass, entry.mesh(), entry.instances(), lightLut, lightSections,
                        entry.count(), MemoryUtil.memAddress(entry.frame()), entry.material(), entry.texture(),
                        entry.overlay(), entry.lightmap(), null, null, null, depthBias);
            }
        } finally {
            try {
                saved.restore();
            } finally {
                depthBias.end();
            }
        }
        if (!loggedAlphaFallback) {
            loggedAlphaFallback = true;
            Initializer.LOGGER.warn("Flywheel OIT unavailable: drew {} deferred translucent mesh(es) with alpha"
                    + " blending", oitDraws.size());
        }
    }

    /** Draws every deferred translucent mesh into the currently bound OIT pass. */
    void drawOitPass(VulkanFlywheelPipeline.OitMode mode, int group, VulkanImage depthRange,
                     VulkanImage[] coefficients) {
        if (oitDraws.isEmpty()) return;
        var renderer = Renderer.getInstance();
        var pass = renderer.getBoundRenderPass();
        if (!Renderer.isRecording() || pass == null) {
            throw new IllegalStateException("Flywheel draw requires an active Vulkan render pass");
        }
        VulkanImage boundDepthRange = mode.readsDepthRange() ? depthRange : null;
        VulkanImage[] boundCoefficients = mode.readsCoefficients() ? coefficients : null;
        var saved = VTextureSelector.captureBindings(0b111_1111);
        depthBias.begin(renderer);
        try {
            var first = oitDraws.get(0);
            VTextureSelector.bindTexture(TEXTURE_OVERLAY, first.overlay());
            VTextureSelector.bindTexture(TEXTURE_LIGHTMAP, first.lightmap());
            if (boundDepthRange != null) {
                VTextureSelector.bindTexture(TEXTURE_DEPTH_RANGE, boundDepthRange);
            }
            if (boundCoefficients != null) {
                for (int i = 0; i < boundCoefficients.length; i++) {
                    VTextureSelector.bindTexture(TEXTURE_COEFFICIENTS + i, boundCoefficients[i]);
                }
            }
            for (int i = 0, n = oitDraws.size(); i < n; i++) {
                var entry = oitDraws.get(i);
                var pipeline = getOrCreateOitPipeline(entry.type(), entry.material(), entry.embedded(), mode, group);
                pipeline.drawInPass(renderer, pass, entry.mesh(), entry.instances(), lightLut, lightSections,
                        entry.count(), MemoryUtil.memAddress(entry.frame()), entry.material(), entry.texture(),
                        entry.overlay(), entry.lightmap(), null, boundDepthRange, boundCoefficients, depthBias);
                if (!recordedOitDraw) {
                    recordedOitDraw = true;
                    Initializer.LOGGER.info("Recorded first native Flywheel OIT draw: {} instances, {} indices{}",
                            entry.count(), entry.mesh().indexCount(),
                            DEBUG_OIT ? " (debug-forced draws may be included)" : "");
                }
            }
        } finally {
            try {
                saved.restore();
            } finally {
                depthBias.end();
            }
        }
    }

    /**
     * Frees everything that had to outlive the deferred translucent passes and periodically evicts
     * long-idle meshes from the GPU mesh cache. Runs from a {@code finally} block, so it drops
     * references first and never throws.
     */
    void endFrame() {
        for (int i = oitDraws.size() - 1; i >= 0; i--) {
            ByteBuffer frame = oitDraws.remove(i).frame();
            if (frame != null) {
                MemoryUtil.memFree(frame);
            }
        }
        meshes.advanceFrameAndSweep();
    }

    /**
     * Drops the OIT pipelines, which are compiled against specific {@code RenderPass} objects. Recreating the
     * OIT targets (window resize, new depth attachment) destroys those passes, so the cached pipelines become
     * unusable and would otherwise leak one variant set per resize.
     */
    void invalidateOitPipelines() {
        oitPipelines.values().forEach(pipeline -> {
            pipeline.clearCachedState();
            pipeline.graphics().scheduleCleanUp();
        });
        oitPipelines.clear();
    }

    /** Verification hook: draws one ordinary mesh again through the crumbling variant. */
    private void drawDebugCrumbling(RenderContext context, Matrix4fc projection, Vector3f camera, Vec3i origin,
                                    InstanceType<?> type, Material material, VulkanFlywheelMesh mesh,
                                    StorageBuffer instances, int count, VulkanImage texture, VulkanImage overlay,
                                    VulkanImage lightmap) {
        var breaking = image(Minecraft.getInstance().getTextureManager()
                .getTexture(ModelBakery.BREAKING_LOCATIONS.get(3)).getId());
        if (breaking == null) return;
        var builder = SimpleMaterial.builder();
        CommonCrumbling.applyCrumblingProperties(builder, material);
        var crumbling = builder.build();
        try (var stack = MemoryStack.stackPush()) {
            var frame = stack.malloc(VulkanFlywheelFrame.SIZE);
            writeFrame(frame, context, projection, camera, crumbling, IDENTITY_POSE, IDENTITY_NORMAL, origin);
            var pipeline = getOrCreatePipeline(type, crumbling, false, true);
            pipeline.draw(mesh, instances, lightLut, lightSections, count, frame, crumbling, texture, overlay,
                    lightmap, breaking, null, null);
        }
        if (!loggedCrumbling) {
            loggedCrumbling = true;
            Initializer.LOGGER.info("Recorded first Flywheel crumbling debug draw (synthetic, not real crumbling"
                    + " content): {} instances, {} indices", count, mesh.indexCount());
        }
    }

    /** Draws the destroy-stage overlay for the given blocks, one instance per draw. */
    void drawCrumbling(RenderContext context, List<Engine.CrumblingBlock> blocks, Vec3i origin) {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        var overlay = image(gameRenderer.overlayTexture().texture.getId());
        var lightmap = image(gameRenderer.lightTexture().lightTexture.getId());
        if (overlay == null || lightmap == null || !canDraw()) return;
        if (sources == null) sources = new VulkanFlywheelShaderSources(client.getResourceManager());

        var position = context.camera().getPosition();
        var camera = scratchCamera.set((float) (position.x - origin.getX()),
                (float) (position.y - origin.getY()),
                (float) (position.z - origin.getZ()));
        var projection = scratchProjection.set(context.viewProjection())
                .translate(-camera.x, -camera.y, -camera.z);
        for (var block : blocks) {
            int progress = Math.max(0, Math.min(ModelBakery.BREAKING_LOCATIONS.size() - 1, block.progress()));
            var breaking = image(client.getTextureManager()
                    .getTexture(ModelBakery.BREAKING_LOCATIONS.get(progress)).getId());
            if (breaking == null) {
                if (!loggedCrumbling) {
                    loggedCrumbling = true;
                    Initializer.LOGGER.warn("Flywheel crumbling skipped: destroy-stage texture is not available");
                }
                continue;
            }
            for (Instance instance : block.instances()) {
                if (!(instance.handle() instanceof VulkanInstancer.Handle handle)) continue;
                var instancer = handle.instancer();
                if (instancer == null) continue;
                var type = instancer.type();
                var model = instancer.model();
                var instanceBytes = MemoryUtil.memAlloc(instancer.stride());
                StorageBuffer single = null;
                try {
                    writeInstance(type, MemoryUtil.memAddress(instanceBytes), instance);
                    if (instancer.stride() > instancer.recordBytes()) {
                        MemoryUtil.memSet(MemoryUtil.memAddress(instanceBytes) + instancer.recordBytes(), 0,
                                instancer.stride() - instancer.recordBytes());
                    }
                    single = new StorageBuffer(instanceBytes);
                    for (var configured : model.meshes()) {
                        if (configured.mesh().indexCount() == 0) continue;
                        var builder = SimpleMaterial.builder();
                        CommonCrumbling.applyCrumblingProperties(builder, configured.material());
                        var material = builder.build();
                        var texture = image(client.getTextureManager().getTexture(material.texture()).getId());
                        if (texture == null) continue;
                        var mesh = meshes.getOrUpload(configured.mesh());
                        try (var stack = MemoryStack.stackPush()) {
                            var frame = stack.malloc(VulkanFlywheelFrame.SIZE);
                            writeFrame(frame, context, projection, camera, material, IDENTITY_POSE, IDENTITY_NORMAL, origin);
                            var pipeline = getOrCreatePipeline(type, material, false, true);
                            pipeline.draw(mesh, single, lightLut, lightSections, 1, frame, material, texture,
                                    overlay, lightmap, breaking, null, null);
                        }
                        if (!loggedCrumbling) {
                            loggedCrumbling = true;
                            Initializer.LOGGER.info("Recorded first Flywheel crumbling draw: progress {}, {} instances",
                                    progress, block.instances().size());
                        }
                    }
                } finally {
                    if (single != null) single.freeBuffer();
                    MemoryUtil.memFree(instanceBytes);
                }
            }
        }
    }

    private VulkanFlywheelPipeline getOrCreatePipeline(InstanceType<?> type, Material material,
                                                       boolean embedded, boolean crumbling) {
        PipelineLookupKey probe = pipelineProbe.set(type, material, embedded, crumbling);
        VulkanFlywheelPipeline pipeline = pipelines.get(probe);
        if (pipeline == null) {
            PipelineLookupKey stored = probe.copy();
            pipeline = VulkanFlywheelPipeline.create(sources, type, material, embedded, crumbling,
                    VulkanFlywheelPipeline.OitMode.NONE, -1);
            pipelines.put(stored, pipeline);
        }
        return pipeline;
    }

    private VulkanFlywheelPipeline getOrCreateOitPipeline(InstanceType<?> type, Material material,
                                                          boolean embedded, VulkanFlywheelPipeline.OitMode mode,
                                                          int group) {
        OitPipelineLookupKey probe = oitPipelineProbe.set(type, material, embedded, mode, group);
        VulkanFlywheelPipeline pipeline = oitPipelines.get(probe);
        if (pipeline == null) {
            OitPipelineLookupKey stored = probe.copy();
            pipeline = VulkanFlywheelPipeline.create(sources, type, material, embedded, false, mode, group);
            oitPipelines.put(stored, pipeline);
        }
        return pipeline;
    }

    void close() {
        endGeometryPass();
        endFrame();
        releaseLight();
        meshes.clear();
        pipelines.values().forEach(pipeline -> {
            pipeline.clearCachedState();
            pipeline.graphics().scheduleCleanUp();
        });
        pipelines.clear();
        oitPipelines.values().forEach(pipeline -> {
            pipeline.clearCachedState();
            pipeline.graphics().scheduleCleanUp();
        });
        oitPipelines.clear();
        sources = null;
    }

    private static void writeFrame(ByteBuffer dst, RenderContext context, Matrix4fc projection, Vector3f camera,
                                   Material material, Matrix4fc pose, Matrix3fc normal, Vec3i origin) {
        writeFrame(dst, context, projection, camera, material, pose, normal, origin, pose, 0, 1.0f);
    }

    private static void writeFrame(ByteBuffer dst, RenderContext context, Matrix4fc projection, Vector3f camera,
                                   Material material, Matrix4fc pose, Matrix3fc normal, Vec3i origin,
                                   Matrix4fc lightingMatrix, int lightingSceneId, float skyLightScale) {
        var lights = RenderSystem.shaderLightDirections;
        VulkanFlywheelFrame.write(dst, projection, camera,
                ((LevelRendererAccessor) context.renderer()).flywheel$getTicks() + context.partialTick(),
                RenderSystem.getShaderFogShape().ordinal(), MaterialEncoder.packProperties(material),
                RenderSystem.getShaderFogColor(), RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                context.level().effects().constantAmbientLight(), lights[0], lights[1], pose, normal, origin);
        VulkanFlywheelFrame.writeDepthZW(dst, context.projection());
        VulkanFlywheelFrame.writeLighting(dst, lightingMatrix, lightingSceneId, skyLightScale);
    }

    @SuppressWarnings("unchecked")
    private static void writeInstance(InstanceType<?> type, long address, Instance instance) {
        ((InstanceType<Instance>) type).writer().write(address, instance);
    }

    private static boolean isOrderIndependent(Material material) {
        var transparency = material.transparency();
        return transparency == Transparency.TRANSLUCENT || transparency == Transparency.ORDER_INDEPENDENT;
    }

    private static VulkanImage image(int id) {
        var texture = GlTexture.getTexture(id);
        return texture == null ? null : texture.getVulkanImage();
    }

    private record OitDraw(InstanceType<?> type, Material material, boolean embedded, VulkanFlywheelMesh mesh,
                           StorageBuffer instances, int count, VulkanImage texture, VulkanImage overlay,
                           VulkanImage lightmap, ByteBuffer frame) {}

    /**
     * Identity-keyed GPU mesh cache with periodic idle-frame eviction so transient mod meshes
     * neither leak VRAM nor keep CPU {@link Mesh} objects strongly pinned over long sessions.
     */
    static final class MeshCache<M extends AutoCloseable> {
        private final IdentityHashMap<Mesh, Entry<M>> entries = new IdentityHashMap<>();
        private final Function<Mesh, M> uploader;
        private final long idleFrames;
        private final long sweepInterval;
        private long frameCounter;
        private long nextSweepFrame;

        MeshCache(Function<Mesh, M> uploader, long idleFrames, long sweepInterval) {
            this.uploader = Objects.requireNonNull(uploader);
            this.idleFrames = Math.max(1L, idleFrames);
            this.sweepInterval = Math.max(1L, sweepInterval);
            this.nextSweepFrame = this.sweepInterval;
        }

        M getOrUpload(Mesh mesh) {
            Entry<M> entry = entries.get(mesh);
            if (entry != null) {
                entry.lastUsedFrame = frameCounter;
                return entry.value;
            }
            M uploaded = uploader.apply(mesh);
            entries.put(mesh, new Entry<>(uploaded, frameCounter));
            return uploaded;
        }

        void advanceFrameAndSweep() {
            frameCounter++;
            if (entries.isEmpty() || frameCounter < nextSweepFrame) {
                return;
            }
            nextSweepFrame = frameCounter + sweepInterval;
            sweepIdle(frameCounter - idleFrames);
        }

        int sweepIdle(long cutoffFrameInclusive) {
            if (entries.isEmpty()) {
                return 0;
            }
            int evicted = 0;
            Iterator<Map.Entry<Mesh, Entry<M>>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Entry<M> entry = it.next().getValue();
                if (entry.lastUsedFrame <= cutoffFrameInclusive) {
                    it.remove();
                    evicted++;
                    closeQuietly(entry.value);
                }
            }
            return evicted;
        }

        int size() {
            return entries.size();
        }

        void clear() {
            if (entries.isEmpty()) {
                return;
            }
            for (Entry<M> entry : entries.values()) {
                closeQuietly(entry.value);
            }
            entries.clear();
        }

        private static void closeQuietly(AutoCloseable resource) {
            try {
                resource.close();
            } catch (Exception e) {
                Initializer.LOGGER.error("Failed to close Flywheel GPU mesh; leaking it instead of crashing", e);
            }
        }

        private static final class Entry<M> {
            final M value;
            long lastUsedFrame;

            Entry(M value, long lastUsedFrame) {
                this.value = value;
                this.lastUsedFrame = lastUsedFrame;
            }
        }
    }

    /** Reusable lookup key for {@link #pipelines} so cache hits incur zero heap allocations. */
    static final class PipelineLookupKey {
        private InstanceType<?> type;
        private ResourceLocation vertex;
        private ResourceLocation fragment;
        private ResourceLocation fog;
        private ResourceLocation cutout;
        private ResourceLocation light;
        private boolean embedded;
        private boolean crumbling;
        private int hash;

        PipelineLookupKey set(InstanceType<?> type, Material material, boolean embedded, boolean crumbling) {
            return set(type, material.shaders().vertexSource(), material.shaders().fragmentSource(),
                    material.fog().source(), material.cutout().source(), material.light().source(),
                    embedded, crumbling);
        }

        PipelineLookupKey set(InstanceType<?> type, ResourceLocation vertex, ResourceLocation fragment,
                              ResourceLocation fog, ResourceLocation cutout, ResourceLocation light,
                              boolean embedded, boolean crumbling) {
            this.type = type;
            this.vertex = vertex;
            this.fragment = fragment;
            this.fog = fog;
            this.cutout = cutout;
            this.light = light;
            this.embedded = embedded;
            this.crumbling = crumbling;
            int h = Objects.hashCode(type);
            h = 31 * h + Objects.hashCode(vertex);
            h = 31 * h + Objects.hashCode(fragment);
            h = 31 * h + Objects.hashCode(fog);
            h = 31 * h + Objects.hashCode(cutout);
            h = 31 * h + Objects.hashCode(light);
            h = 31 * h + (embedded ? 1231 : 1237);
            h = 31 * h + (crumbling ? 1231 : 1237);
            this.hash = h;
            return this;
        }

        PipelineLookupKey copy() {
            return new PipelineLookupKey().set(type, vertex, fragment, fog, cutout, light, embedded, crumbling);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof PipelineLookupKey that)) return false;
            return hash == that.hash
                    && embedded == that.embedded
                    && crumbling == that.crumbling
                    && Objects.equals(type, that.type)
                    && Objects.equals(vertex, that.vertex)
                    && Objects.equals(fragment, that.fragment)
                    && Objects.equals(fog, that.fog)
                    && Objects.equals(cutout, that.cutout)
                    && Objects.equals(light, that.light);
        }
    }

    /** Reusable lookup key for {@link #oitPipelines} so cache hits incur zero heap allocations. */
    static final class OitPipelineLookupKey {
        private InstanceType<?> type;
        private ResourceLocation vertex;
        private ResourceLocation fragment;
        private ResourceLocation fog;
        private ResourceLocation cutout;
        private ResourceLocation light;
        private boolean embedded;
        private VulkanFlywheelPipeline.OitMode mode;
        private int group;
        private int hash;

        OitPipelineLookupKey set(InstanceType<?> type, Material material, boolean embedded,
                                 VulkanFlywheelPipeline.OitMode mode, int group) {
            this.type = type;
            this.vertex = material.shaders().vertexSource();
            this.fragment = material.shaders().fragmentSource();
            this.fog = material.fog().source();
            this.cutout = material.cutout().source();
            this.light = material.light().source();
            this.embedded = embedded;
            this.mode = mode;
            this.group = group;
            int h = Objects.hashCode(type);
            h = 31 * h + Objects.hashCode(vertex);
            h = 31 * h + Objects.hashCode(fragment);
            h = 31 * h + Objects.hashCode(fog);
            h = 31 * h + Objects.hashCode(cutout);
            h = 31 * h + Objects.hashCode(light);
            h = 31 * h + (embedded ? 1231 : 1237);
            h = 31 * h + Objects.hashCode(mode);
            h = 31 * h + group;
            this.hash = h;
            return this;
        }

        OitPipelineLookupKey copy() {
            OitPipelineLookupKey copy = new OitPipelineLookupKey();
            copy.type = type;
            copy.vertex = vertex;
            copy.fragment = fragment;
            copy.fog = fog;
            copy.cutout = cutout;
            copy.light = light;
            copy.embedded = embedded;
            copy.mode = mode;
            copy.group = group;
            copy.hash = hash;
            return copy;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof OitPipelineLookupKey that)) return false;
            return hash == that.hash
                    && embedded == that.embedded
                    && group == that.group
                    && mode == that.mode
                    && Objects.equals(type, that.type)
                    && Objects.equals(vertex, that.vertex)
                    && Objects.equals(fragment, that.fragment)
                    && Objects.equals(fog, that.fog)
                    && Objects.equals(cutout, that.cutout)
                    && Objects.equals(light, that.light);
        }
    }

    record ShaderKey(InstanceType<?> type, ResourceLocation vertex, ResourceLocation fragment,
                     ResourceLocation fog, ResourceLocation cutout, ResourceLocation light, boolean embedded,
                     boolean crumbling) {
        static ShaderKey of(InstanceType<?> type, Material material, boolean embedded) {
            return new ShaderKey(type, material.shaders().vertexSource(), material.shaders().fragmentSource(),
                    material.fog().source(), material.cutout().source(), material.light().source(), embedded, false);
        }

        static ShaderKey ofCrumbling(InstanceType<?> type, Material material) {
            return new ShaderKey(type, material.shaders().vertexSource(), material.shaders().fragmentSource(),
                    material.fog().source(), material.cutout().source(), material.light().source(), false, true);
        }
    }
}
