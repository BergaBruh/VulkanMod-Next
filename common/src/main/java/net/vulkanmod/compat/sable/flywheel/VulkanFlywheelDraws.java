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
import net.vulkanmod.vulkan.memory.StorageBuffer;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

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

    private final Map<Mesh, VulkanFlywheelMesh> meshes = new IdentityHashMap<>();
    private final Map<ShaderKey, VulkanFlywheelPipeline> pipelines = new HashMap<>();
    private final Map<OitKey, VulkanFlywheelPipeline> oitPipelines = new HashMap<>();
    private final List<OitDraw> oitDraws = new ArrayList<>();
    private final List<StorageBuffer> pendingInstances = new ArrayList<>();
    private VulkanFlywheelShaderSources sources;
    private boolean recordedDraw;
    private boolean recordedOitDraw;
    private boolean loggedCrumbling;
    private boolean loggedAlphaFallback;
    private StorageBuffer lightLut;
    private StorageBuffer lightSections;

    // ponytail: re-upload the whole light snapshot each frame; page it if light uploads ever dominate.
    void beginLight(VulkanFlywheelLightCache.Snapshot snapshot) {
        // A frame can fail between beginLight and endLight; drop whatever is still referenced before new
        // buffers are published, otherwise the stale handles leak and endLight would free them twice.
        endLight();
        if (sources == null) {
            var client = Minecraft.getInstance();
            if (client != null && client.getResourceManager() != null) {
                sources = new VulkanFlywheelShaderSources(client.getResourceManager());
            }
        }
        int[] lut = VulkanFlywheelLightLut.build(snapshot.lut(), sources != null && sources.usesSceneIndexedLightLut());
        var data = snapshot.data();
        var lutBytes = MemoryUtil.memAlloc(Math.multiplyExact(lut.length, Integer.BYTES));
        ByteBuffer sectionBytes = null;
        try {
            sectionBytes = MemoryUtil.memCalloc(Math.max(data.remaining(), Integer.BYTES));
            lutBytes.asIntBuffer().put(lut);
            sectionBytes.put(data).clear();
            var sections = new StorageBuffer(sectionBytes);
            try {
                lightLut = new StorageBuffer(lutBytes);
            } catch (Throwable t) {
                sections.freeBuffer();
                throw t;
            }
            lightSections = sections;
        } finally {
            MemoryUtil.memFree(lutBytes);
            MemoryUtil.memFree(sectionBytes);
        }
    }

    /**
     * Releases the per-frame light buffers. Never throws: this runs from a {@code finally} block inside Flywheel's
     * render loop, where an exception would escape the engine's guard and kill the client.
     */
    void endLight() {
        var lut = lightLut;
        var sections = lightSections;
        lightLut = null;
        lightSections = null;
        freeQuietly(lut, "light LUT buffer");
        freeQuietly(sections, "light section buffer");
    }

    private static void freeQuietly(StorageBuffer buffer, String what) {
        if (buffer == null) return;
        try {
            buffer.freeBuffer();
        } catch (RuntimeException e) {
            Initializer.LOGGER.error("Failed to release the Flywheel {}; leaking it instead of crashing the render loop", what, e);
        }
    }

    boolean canDraw() {
        var renderer = Renderer.getInstance();
        return renderer != null && Renderer.isRecording();
    }

    boolean hasOitDraws() {
        return !oitDraws.isEmpty();
    }

    void draw(RenderContext context, Vec3i origin, Matrix4fc pose, Matrix3fc normal,
              InstanceType<?> type, Model model, VulkanInstancer<?> instancer, boolean embedded) {
        draw(context, origin, pose, normal, pose, 0, 1.0f, type, model, instancer, embedded);
    }

    void draw(RenderContext context, Vec3i origin, Matrix4fc pose, Matrix3fc normal,
              Matrix4fc lightingMatrix, int lightingSceneId, float skyLightScale,
              InstanceType<?> type, Model model, VulkanInstancer<?> instancer, boolean embedded) {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        var overlay = image(gameRenderer.overlayTexture().texture.getId());
        var lightmap = image(gameRenderer.lightTexture().lightTexture.getId());
        if (overlay == null || lightmap == null) return;
        if (sources == null) sources = new VulkanFlywheelShaderSources(client.getResourceManager());

        var position = context.camera().getPosition();
        var camera = new Vector3f((float) (position.x - origin.getX()), (float) (position.y - origin.getY()),
                (float) (position.z - origin.getZ()));
        var projection = new Matrix4f(context.viewProjection()).translate(-camera.x, -camera.y, -camera.z);
        // ponytail: one upload per batch; pool per-frame buffers if allocation pressure shows up.
        var upload = instancer.withPackedSnapshot(batch -> batch.count() == 0 ? null
                : new UploadedInstances(new StorageBuffer(batch.bytes()), batch.count()));
        if (upload == null) return;
        var instances = upload.buffer();
        boolean deferred = false;
        Matrix4fc effectiveLightingMatrix = lightingSceneId == 0 ? pose : lightingMatrix;
        try {
            if (ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer()
                    && RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
                if (GlFramebuffer.getBoundId() != 0) {
                    GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                }
                if (VRenderSystem.clearDepthValue != 1.0f) {
                    VRenderSystem.clearDepth(1.0);
                }
            }
            GlFramebuffer.ensureDrawFramebufferRendering();
            if (Renderer.getInstance().getBoundRenderPass() == null) return;
            for (var configured : model.meshes()) {
                var material = configured.material();
                var texture = image(client.getTextureManager().getTexture(material.texture()).getId());
                if (texture == null || configured.mesh().indexCount() == 0) continue;
                var mesh = meshes.computeIfAbsent(configured.mesh(), VulkanFlywheelMesh::upload);
                boolean orderIndependent = isOrderIndependent(material);
                // The debug hook defers exactly ONE ordinary mesh, never the whole scene: the wavelet stack
                // stores 16 coefficients over the transparent depth range, so a stack dozens of layers deep
                // (what forcing every opaque mesh produces) saturates to black and tests nothing real. One
                // mesh with a synthetic alpha is the closest stand-in for actual translucent content.
                boolean debugDeferral = DEBUG_OIT && oitDraws.isEmpty();
                if (orderIndependent || debugDeferral) {
                    // Colour and transmittance cannot be resolved before every translucent mesh is known.
                    if (!deferred) {
                        deferred = true;
                        pendingInstances.add(instances);
                    }
                    var frameCopy = MemoryUtil.memAlloc(VulkanFlywheelFrame.SIZE);
                    writeFrame(frameCopy, context, projection, camera, material, pose, normal, origin,
                            effectiveLightingMatrix, lightingSceneId, skyLightScale);
                    oitDraws.add(new OitDraw(type, material, embedded, mesh, instances, upload.count(), texture,
                            overlay, lightmap, frameCopy));
                    if (orderIndependent || debugDeferral) {
                        // The debug-forced mesh is left out of the opaque pass on purpose: it must come back
                        // through the OIT resolve, otherwise the check could not tell a working composite from
                        // one that discards everything.
                        continue;
                    }
                }
                try (var stack = MemoryStack.stackPush()) {
                    var frame = stack.malloc(VulkanFlywheelFrame.SIZE);
                    writeFrame(frame, context, projection, camera, material, pose, normal, origin,
                            effectiveLightingMatrix, lightingSceneId, skyLightScale);
                    var pipeline = pipelines.computeIfAbsent(ShaderKey.of(type, material, embedded),
                            key -> VulkanFlywheelPipeline.create(sources, key.type(), material, key.embedded(),
                                    false, VulkanFlywheelPipeline.OitMode.NONE, -1));
                    pipeline.draw(mesh, instances, lightLut, lightSections, upload.count(), frame, material, texture,
                            overlay, lightmap);
                }
                if (DEBUG_CRUMBLING) {
                    drawDebugCrumbling(context, projection, camera, origin, type, material, mesh, instances,
                            upload.count(), texture, overlay, lightmap);
                }
                if (!recordedDraw) {
                    recordedDraw = true;
                    Initializer.LOGGER.info("Recorded first native Flywheel draw: {} instances, {} indices",
                            upload.count(), mesh.indexCount());
                }
            }
        } finally {
            if (!deferred) instances.freeBuffer();
        }
    }

    /**
     * Draws the deferred translucent meshes with ordinary alpha blending, for the frames where the
     * order-independent passes are unavailable. Without this the geometry would vanish silently.
     */
    void drawDeferredAlpha() {
        if (oitDraws.isEmpty()) return;
        for (var entry : oitDraws) {
            var pipeline = pipelines.computeIfAbsent(ShaderKey.of(entry.type(), entry.material(), entry.embedded()),
                    key -> VulkanFlywheelPipeline.create(sources, key.type(), entry.material(), key.embedded(),
                            false, VulkanFlywheelPipeline.OitMode.NONE, -1));
            pipeline.draw(entry.mesh(), entry.instances(), lightLut, lightSections, entry.count(), entry.frame(),
                    entry.material(), entry.texture(), entry.overlay(), entry.lightmap());
        }
        if (!loggedAlphaFallback) {
            loggedAlphaFallback = true;
            Initializer.LOGGER.warn("Flywheel OIT unavailable: drew {} deferred translucent mesh(es) with alpha"
                    + " blending", oitDraws.size());
        }
    }

    /** Draws every deferred translucent mesh into the currently bound OIT pass. */
    void drawOitPass(VulkanFlywheelPipeline.OitMode mode, int group, VulkanImage depthRange,
                     VulkanImage[] coefficients) {        if (oitDraws.isEmpty()) return;
        for (var entry : oitDraws) {
            var key = new OitKey(ShaderKey.of(entry.type(), entry.material(), entry.embedded()), mode, group);
            var pipeline = oitPipelines.computeIfAbsent(key, ignored -> VulkanFlywheelPipeline.create(sources,
                    entry.type(), entry.material(), entry.embedded(), false, mode, group));
            pipeline.draw(entry.mesh(), entry.instances(), lightLut, lightSections, entry.count(), entry.frame(),
                    entry.material(), entry.texture(), entry.overlay(), entry.lightmap(), null,
                    mode.readsDepthRange() ? depthRange : null,
                    mode.readsCoefficients() ? coefficients : null);
            if (!recordedOitDraw) {
                recordedOitDraw = true;
                Initializer.LOGGER.info("Recorded first native Flywheel OIT draw: {} instances, {} indices{}",
                        entry.count(), entry.mesh().indexCount(),
                        DEBUG_OIT ? " (debug-forced draws may be included)" : "");
            }
        }
    }

    /**
     * Frees everything that had to outlive the deferred translucent passes. Like {@link #endLight()} this runs
     * from a {@code finally} block, so it drops the references first and swallows release failures.
     */
    void endFrame() {
        var instances = List.copyOf(pendingInstances);
        var deferred = List.copyOf(oitDraws);
        pendingInstances.clear();
        oitDraws.clear();
        for (var buffer : instances) freeQuietly(buffer, "deferred instance buffer");
        for (var entry : deferred) MemoryUtil.memFree(entry.frame());
    }

    /**
     * Drops the OIT pipelines, which are compiled against specific {@code RenderPass} objects. Recreating the
     * OIT targets (window resize, new depth attachment) destroys those passes, so the cached pipelines become
     * unusable and would otherwise leak one variant set per resize.
     */
    void invalidateOitPipelines() {
        oitPipelines.values().forEach(pipeline -> pipeline.graphics().scheduleCleanUp());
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
            writeFrame(frame, context, projection, camera, crumbling, new Matrix4f(), new Matrix3f(), origin);
            var pipeline = pipelines.computeIfAbsent(ShaderKey.ofCrumbling(type, crumbling),
                    key -> VulkanFlywheelPipeline.create(sources, key.type(), crumbling, false, true,
                            VulkanFlywheelPipeline.OitMode.NONE, -1));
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
        var camera = new Vector3f((float) (position.x - origin.getX()), (float) (position.y - origin.getY()),
                (float) (position.z - origin.getZ()));
        var projection = new Matrix4f(context.viewProjection()).translate(-camera.x, -camera.y, -camera.z);
        var identityPose = new Matrix4f();
        var identityNormal = new Matrix3f();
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
                        var mesh = meshes.computeIfAbsent(configured.mesh(), VulkanFlywheelMesh::upload);
                        try (var stack = MemoryStack.stackPush()) {
                            var frame = stack.malloc(VulkanFlywheelFrame.SIZE);
                            writeFrame(frame, context, projection, camera, material, identityPose, identityNormal, origin);
                            var pipeline = pipelines.computeIfAbsent(ShaderKey.ofCrumbling(type, material),
                                    key -> VulkanFlywheelPipeline.create(sources, key.type(), material, false, true,
                                            VulkanFlywheelPipeline.OitMode.NONE, -1));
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

    void close() {
        endFrame();
        meshes.values().forEach(VulkanFlywheelMesh::close);
        meshes.clear();
        pipelines.values().forEach(pipeline -> pipeline.graphics().scheduleCleanUp());
        pipelines.clear();
        oitPipelines.values().forEach(pipeline -> pipeline.graphics().scheduleCleanUp());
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

    private record UploadedInstances(StorageBuffer buffer, int count) {}

    private record OitDraw(InstanceType<?> type, Material material, boolean embedded, VulkanFlywheelMesh mesh,
                           StorageBuffer instances, int count, VulkanImage texture, VulkanImage overlay,
                           VulkanImage lightmap, ByteBuffer frame) {}

    private record OitKey(ShaderKey shaderKey, VulkanFlywheelPipeline.OitMode mode, int group) {}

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
