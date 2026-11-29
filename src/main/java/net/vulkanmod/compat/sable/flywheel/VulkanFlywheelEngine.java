package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.backend.Engine;
import dev.engine_room.flywheel.api.backend.RenderContext;
import dev.engine_room.flywheel.api.instance.Instance;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.instance.Instancer;
import dev.engine_room.flywheel.api.instance.InstancerProvider;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.task.Plan;
import dev.engine_room.flywheel.api.visualization.VisualEmbedding;
import dev.engine_room.flywheel.api.visualization.VisualizationContext;
import dev.engine_room.flywheel.lib.task.RunnablePlan;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.Camera;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LightLayer;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

final class VulkanFlywheelEngine implements Engine, VisualizationContext, InstancerProvider {
    private final VulkanFlywheelDraws draws = new VulkanFlywheelDraws();
    private final VulkanFlywheelOit oit = new VulkanFlywheelOit();
    private final InstancerGroup instancers = new InstancerGroup();
    private final List<VulkanEmbedding> embeddings = new ArrayList<>();
    private final VulkanFlywheelLightCache lightCache;
    private final FlywheelFallbackController fallback = new FlywheelFallbackController();
    private Vec3i renderOrigin = Vec3i.ZERO;
    private boolean loggedRender;
    private boolean loggedInstancer;
    private boolean loggedFailure;
    private static final boolean DEBUG_FAIL_RENDER =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.fail.render");
    private static final int DEBUG_FAIL_RENDER_AFTER =
            Integer.getInteger("vulkanmod.compat.sable.flywheel.debug.fail.render.after", 0);
    private int syntheticFrames;
    private boolean failedSyntheticPass;

    VulkanFlywheelEngine(LevelAccessor level) {
        this.lightCache = new VulkanFlywheelLightCache(new VulkanFlywheelLightData(level));
    }

    @Override
    public VisualizationContext createVisualizationContext() {
        return this;
    }

    @Override
    public Plan<RenderContext> createFramePlan() {
        return RunnablePlan.of(context -> prepareFrame());
    }

    @Override
    public Vec3i renderOrigin() {
        return renderOrigin;
    }

    @Override
    public boolean updateRenderOrigin(Camera camera) {
        Vec3i next = SectionPos.of(camera.getBlockPosition()).origin();
        if (next.equals(renderOrigin)) {
            return false;
        }
        renderOrigin = next;
        return true;
    }

    @Override
    public void lightSections(LongSet sections) {
        lightCache.sections(sections);
    }

    @Override
    public void onLightUpdate(SectionPos sectionPos, LightLayer lightLayer) {
        lightCache.onLightUpdate(sectionPos.asLong());
    }

    @Override
    public void render(RenderContext context) {
        if (!loggedRender) {
            loggedRender = true;
            net.vulkanmod.Initializer.LOGGER.info("Flywheel diagnostic: render callback, canDraw={}", draws.canDraw());
        }
        if (!FlywheelFallbackController.shouldRender(fallback)) {
            // Sticky: a demoted engine publishes nothing for the rest of its life. Our own draws stop, and the block
            // entity bridge (client tick) puts the vanilla renderers back for every section this backend had dropped
            // them from, so the world returns to vanilla rendering instead of losing those blocks.
            return;
        }
        if (!draws.canDraw()) return;
        try {
            // Ensure world-space sections around active embeddings (e.g. Sable/Aeronautics sublevels and moving
            // Create contraptions) are present in the light cache so smooth/embedded light lookups do not miss.
            lightCache.extraSections(collectEmbeddingLightSections());
            // Inside the guard on purpose: the light snapshot and its storage buffers can fail too, and an
            // exception here used to escape straight into Flywheel's render loop.
            draws.beginLight(lightCache.snapshot());
            // ponytail: synthetic failure hook, proves the demotion + automatic backend reselection path;
            // remove when a real failure is reproducible.
            if (DEBUG_FAIL_RENDER && !failedSyntheticPass && syntheticFrames++ >= DEBUG_FAIL_RENDER_AFTER) {
                failedSyntheticPass = true;
                throw new IllegalStateException("Flywheel synthetic render failure (-Dvulkanmod.compat.sable.flywheel.debug.fail.render)");
            }
            boolean geometryFailed = false;
            try {
                instancers.draw(draws, context, renderOrigin, new org.joml.Matrix4f(), new org.joml.Matrix3f(), false);
                synchronized (embeddings) {
                    for (var embedding : embeddings) {
                        var composedPose = embedding.composedPose();
                        var composedNormal = embedding.composedNormal();
                        synchronized (embedding.data) {
                            embedding.instancers.draw(draws, context, renderOrigin, composedPose,
                                    composedNormal, embedding.data.lightingTransform(),
                                    embedding.data.lightingSceneId(), embedding.data.skyLightScale(), true);
                        }
                    }
                }
            } catch (RuntimeException e) {
                demote("Flywheel Vulkan render pass failed", e);
                geometryFailed = true;
            }
            // The OIT resolve is our own machinery, not the backend: if it breaks, only the OIT passes are
            // disabled and the deferred translucent meshes are alpha-blended in this very frame, so nothing
            // disappears and the backend keeps running.
            if (!geometryFailed) {
                try {
                    if (!oit.render(draws, context)) {
                        // Real fallback instead of a silent drop: alpha-blend the deferred translucent meshes.
                        draws.drawDeferredAlpha();
                    }
                } catch (RuntimeException e) {
                    oit.disable(draws, "Flywheel OIT resolve pass failed", e);
                    draws.drawDeferredAlpha();
                }
            }
        } catch (RuntimeException e) {
            // Safety net: anything the inner handlers did not classify still must not escape into Flywheel's
            // render loop and crash the client. Demote, keep the frame teardown, and let the queued resource
            // reload switch Flywheel back to its own backend.
            demote("Flywheel Vulkan render pass failed", e);
        } finally {
            draws.endFrame();
            draws.endLight();
        }
    }

    @Override
    public void renderCrumbling(RenderContext context, List<CrumblingBlock> crumblingBlocks) {
        if (crumblingBlocks.isEmpty() || !FlywheelFallbackController.shouldRender(fallback)
                || !draws.canDraw()) {
            return;
        }
        try {
            draws.beginLight(lightCache.snapshot());
            draws.drawCrumbling(context, crumblingBlocks, renderOrigin);
        } catch (RuntimeException e) {
            demote("Flywheel Vulkan crumbling pass failed", e);
        } finally {
            draws.endFrame();
            draws.endLight();
        }
    }

    /**
     * Stops this engine from issuing more Vulkan work and keeps our backend out of the next backend
     * selection, so a broken render pass degrades into Flywheel's own backend instead of a crash loop.
     *
     * <p>Honest about what happens next: this engine stays silent until Flywheel picks a backend again, which
     * only happens on a resource reload, a world change or a relaunch — hence the queued client resource reload,
     * because that is the only point where Flywheel re-runs backend selection. Without it the pseudo blocks this
     * engine was drawing would stay invisible until the player reloaded by hand. Nothing here fabricates GL
     * capabilities or hides the failure.
     */
    private void demote(String message, RuntimeException e) {
        if (loggedFailure) return;
        loggedFailure = true;
        net.vulkanmod.Initializer.LOGGER.error(message + "; demoting the Vulkan Flywheel backend and reloading"
                + " client resources so Flywheel reselects its own backend. If anything still looks wrong, use"
                + " /flywheel backend off (or /flywheel backend DEFAULT for Flywheel's default backend) to switch"
                + " backends in place", e);
        fallback.requestDemotion(message);
        FlywheelFallbackController.demoteGlobally(message);
        fallback.applyAtFrameBoundary();
        // Sections where this backend had already dropped the vanilla block entity renderer must be rebuilt, or those
        // blocks stay hidden until the player reloads by hand. reset() queues the rebuilds for every confirmed block
        // entity; the client tick (FlywheelBlockEntityBridge.tick()) delivers them here even though this engine stops
        // drawing, and requests belonging to a world that is gone are dropped instead of replayed into the next one.
        FlywheelBlockEntityBridge.reset();
        // No draws.endFrame() here: the caller's finally block runs the teardown exactly once, and doing it twice
        // would double-free the deferred instance buffers.
    }

    @Override
    public void delete() {
        // This engine's visuals disappear with it: hand the confirmed block entities back to the vanilla renderer.
        FlywheelBlockEntityBridge.reset();
        oit.close();
        instancers.close();
        draws.close();
        synchronized (embeddings) {
            List.copyOf(embeddings).forEach(VulkanEmbedding::delete);
        }
        lightCache.sections(java.util.Set.of());
        lightCache.extraSections(java.util.Set.of());
    }

    private java.util.Set<Long> collectEmbeddingLightSections() {
        List<VulkanEmbedding> snapshot;
        synchronized (embeddings) {
            if (embeddings.isEmpty()) {
                return java.util.Set.of();
            }
            snapshot = List.copyOf(embeddings);
        }
        var extra = new java.util.HashSet<Long>();
        for (var embedding : snapshot) {
            var pose = embedding.composedPose();
            int wx = renderOrigin.getX() + (int) Math.floor(pose.m30());
            int wy = renderOrigin.getY() + (int) Math.floor(pose.m31());
            int wz = renderOrigin.getZ() + (int) Math.floor(pose.m32());
            int sx = SectionPos.blockToSectionCoord(wx);
            int sy = SectionPos.blockToSectionCoord(wy);
            int sz = SectionPos.blockToSectionCoord(wz);
            for (int dx = -2; dx <= 2; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        extra.add(SectionPos.asLong(sx + dx, sy + dy, sz + dz));
                    }
                }
            }
        }
        return extra;
    }

    @Override
    public InstancerProvider instancerProvider() {
        return this;
    }

    @Override
    public VisualEmbedding createEmbedding(Vec3i renderOrigin) {
        return createChildEmbedding(null, renderOrigin);
    }

    private VisualEmbedding createChildEmbedding(VulkanEmbedding parent, Vec3i renderOrigin) {
        VulkanEmbedding embedding = new VulkanEmbedding(parent, renderOrigin);
        synchronized (embeddings) {
            embeddings.add(embedding);
        }
        return embedding;
    }

    @Override
    public <I extends Instance> Instancer<I> instancer(InstanceType<I> type, Model model, int bias) {
        if (!loggedInstancer) {
            loggedInstancer = true;
            net.vulkanmod.Initializer.LOGGER.info("Flywheel diagnostic: first instancer, meshes={}", model.meshes().size());
        }
        return instancers.instancer(type, model, bias);
    }

    private void prepareFrame() {
        instancers.pack();
        synchronized (embeddings) {
            embeddings.forEach(embedding -> embedding.instancers.pack());
        }
    }

    private static final class InstancerGroup implements InstancerProvider {
        private final Map<Integer, Map<InstanceType<?>, Map<Model, VulkanInstancer<?>>>> batches = new java.util.TreeMap<>();
        private boolean closed;

        @Override
        @SuppressWarnings("unchecked")
        public synchronized <I extends Instance> Instancer<I> instancer(InstanceType<I> type, Model model, int bias) {
            if (closed) throw new IllegalStateException("Flywheel instancer group is closed");
            return (Instancer<I>) batches.computeIfAbsent(bias, ignored -> new IdentityHashMap<>())
                    .computeIfAbsent(type, ignored -> new IdentityHashMap<>())
                    .computeIfAbsent(model, ignored -> new VulkanInstancer<>(type, model));
        }

        synchronized void pack() {
            batches.values().forEach(types -> types.values().forEach(models ->
                    models.values().forEach(VulkanInstancer::writeDirtyInstances)));
        }

        synchronized void draw(VulkanFlywheelDraws draws, RenderContext context, Vec3i origin, Matrix4fc pose, Matrix3fc normal, boolean embedded) {
            draw(draws, context, origin, pose, normal, pose, 0, 1.0f, embedded);
        }

        synchronized void draw(VulkanFlywheelDraws draws, RenderContext context, Vec3i origin, Matrix4fc pose,
                               Matrix3fc normal, Matrix4fc lightingMatrix, int lightingSceneId, float skyLightScale,
                               boolean embedded) {
            batches.values().forEach(types -> types.forEach((type, models) -> models.forEach((model, instancer) ->
                    draws.draw(context, origin, pose, normal, lightingMatrix, lightingSceneId, skyLightScale,
                            type, model, instancer, embedded))));
        }

        synchronized void close() {
            closed = true;
            batches.values().forEach(types -> types.values().forEach(models ->
                    models.values().forEach(VulkanInstancer::close)));
            batches.clear();
        }
    }

    private final class VulkanEmbedding implements VisualEmbedding {
        private final VulkanEmbedding parent;
        private final VulkanEmbeddingData data = new VulkanEmbeddingData();
        private final Vec3i origin;
        private final InstancerGroup instancers = new InstancerGroup();

        private VulkanEmbedding(VulkanEmbedding parent, Vec3i origin) {
            this.parent = parent;
            this.origin = origin;
        }

        private org.joml.Matrix4f composedPose() {
            org.joml.Matrix4f local = data.pose();
            return parent == null ? local : parent.composedPose().mul(local);
        }

        private org.joml.Matrix3f composedNormal() {
            org.joml.Matrix3f local = data.normal();
            return parent == null ? local : parent.composedNormal().mul(local);
        }

        @Override
        public void transforms(Matrix4fc pose, Matrix3fc normal) {
            data.updateTransforms(pose, normal);
        }

        @Override
        public void delete() {
            synchronized (embeddings) {
                embeddings.remove(this);
                instancers.close();
            }
        }

        @Override
        public InstancerProvider instancerProvider() {
            return instancers;
        }

        @Override
        public Vec3i renderOrigin() {
            return origin;
        }

        @Override
        public VisualEmbedding createEmbedding(Vec3i renderOrigin) {
            return createChildEmbedding(this, renderOrigin);
        }
    }
}
