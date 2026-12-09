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
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.client.Camera;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LightLayer;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

final class VulkanFlywheelEngine implements Engine, VisualizationContext, InstancerProvider {
    private static final Matrix4fc IDENTITY_POSE = new Matrix4f();
    private static final Matrix3fc IDENTITY_NORMAL = new Matrix3f();

    private final VulkanFlywheelDraws draws = new VulkanFlywheelDraws();
    private final VulkanFlywheelOit oit = new VulkanFlywheelOit();
    private final InstancerGroup instancers = new InstancerGroup();
    private final List<VulkanEmbedding> embeddings = new ArrayList<>();
    private final AtomicLong embeddingsVersion = new AtomicLong(1L);
    private final VulkanFlywheelLightCache lightCache;
    private final FlywheelFallbackController fallback = new FlywheelFallbackController();
    private final LongOpenHashSet cachedEmbeddingCenters = new LongOpenHashSet();
    private final LongOpenHashSet scratchEmbeddingCenters = new LongOpenHashSet();
    private final LongOpenHashSet scratchExtraLightSections = new LongOpenHashSet();
    private final Matrix4f scratchPose = new Matrix4f();
    private final Vector3f scratchTranslation = new Vector3f();
    private final ArrayList<EmbeddingDraw> scratchEmbeddingDraws = new ArrayList<>();
    private Vec3i renderOrigin = Vec3i.ZERO;
    private volatile boolean originSectionAligned = true;
    private long lastEmbeddingVersion = -1L;
    private Vec3i lastEmbeddingOrigin = Vec3i.ZERO;
    private boolean hasPublishedEmbeddingSections;
    private long embeddingSectionRebuilds;
    private long embeddingLightScanRuns;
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
        this(new VulkanFlywheelLightCache(new VulkanFlywheelLightData(level)));
    }

    /** Test seam: construct an engine backed by a custom light cache without a live Minecraft level. */
    VulkanFlywheelEngine(VulkanFlywheelLightCache lightCache) {
        this.lightCache = Objects.requireNonNull(lightCache);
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
        return setRenderOrigin(SectionPos.of(camera.getBlockPosition()).origin());
    }

    /** Package-private helper (and test seam) for updating the render origin directly. */
    boolean setRenderOrigin(Vec3i next) {
        if (next.equals(renderOrigin)) {
            return false;
        }
        renderOrigin = next;
        originSectionAligned = ((next.getX() | next.getY() | next.getZ()) & 15) == 0;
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
            updateEmbeddingLightSections();
            // Inside the guard on purpose: the light snapshot and its storage buffers can fail too, and an
            // exception here used to escape straight into Flywheel's render loop.
            draws.beginLight(lightCache.snapshot(), renderOrigin);
            // ponytail: synthetic failure hook, proves the demotion + automatic backend reselection path;
            // remove when a real failure is reproducible.
            if (DEBUG_FAIL_RENDER && !failedSyntheticPass && syntheticFrames++ >= DEBUG_FAIL_RENDER_AFTER) {
                failedSyntheticPass = true;
                throw new IllegalStateException("Flywheel synthetic render failure (-Dvulkanmod.compat.sable.flywheel.debug.fail.render)");
            }
            boolean geometryFailed = false;
            int embeddingDrawCount = 0;
            try {
                VulkanInstancer<?>[] mainActive = instancers.snapshotDrawable();
                embeddingDrawCount = snapshotDrawableEmbeddings();
                if (mainActive.length > 0 || embeddingDrawCount > 0) {
                    if (draws.beginGeometryPass(context, renderOrigin)) {
                        try {
                            if (mainActive.length > 0) {
                                draws.setGroupTransforms(IDENTITY_POSE, IDENTITY_NORMAL, IDENTITY_POSE, 0, 1.0f);
                                draws.drawGroup(mainActive, false);
                            }
                            for (int i = 0; i < embeddingDrawCount; i++) {
                                EmbeddingDraw ed = scratchEmbeddingDraws.get(i);
                                draws.setGroupTransforms(ed.pose, ed.normal, ed.lighting, ed.sceneId, ed.skyLightScale);
                                draws.drawGroup(ed.active, true);
                            }
                        } finally {
                            draws.endGeometryPass();
                        }
                    }
                }
            } catch (RuntimeException e) {
                demote("Flywheel Vulkan render pass failed", e);
                geometryFailed = true;
            } finally {
                for (int i = 0; i < embeddingDrawCount; i++) {
                    scratchEmbeddingDraws.get(i).active = null;
                }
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
            draws.beginLight(lightCache.snapshot(), renderOrigin);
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
        draws.releaseLight();
        // Sections where this backend had already dropped the vanilla block entity renderer must be rebuilt, or those
        // blocks stay hidden until the player reloads by hand. reset() queues the rebuilds for every confirmed block
        // entity; the client tick (FlywheelBlockEntityBridge.tick()) delivers them here even though this engine stops
        // drawing, and requests belonging to a world that is gone are dropped instead of replayed into the next one.
        FlywheelBlockEntityBridge.reset();
        // No draws.endFrame() here: the caller's finally block runs the teardown exactly once.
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
        cachedEmbeddingCenters.clear();
        scratchEmbeddingCenters.clear();
        scratchExtraLightSections.clear();
        scratchEmbeddingDraws.clear();
        hasPublishedEmbeddingSections = false;
        lightCache.sections(LongSets.EMPTY_SET);
        lightCache.extraSections(LongSets.EMPTY_SET);
    }

    /**
     * Recomputes the world-space light sections surrounding active embeddings only when embeddings
     * or their section centers actually change, using primitive FastUtil sets and bounding against
     * {@link VulkanFlywheelLightLut#MAX_SECTION_RADIUS} so outlier poses cannot pollute scene 0.
     */
    void updateEmbeddingLightSections() {
        long currentVersion = embeddingsVersion.get();
        if (currentVersion == lastEmbeddingVersion && renderOrigin.equals(lastEmbeddingOrigin)) {
            return;
        }
        synchronized (embeddings) {
            currentVersion = embeddingsVersion.get();
            if (embeddings.isEmpty()) {
                if (hasPublishedEmbeddingSections) {
                    hasPublishedEmbeddingSections = false;
                    cachedEmbeddingCenters.clear();
                    embeddingSectionRebuilds++;
                    lightCache.extraSections(LongSets.EMPTY_SET);
                }
                lastEmbeddingVersion = currentVersion;
                lastEmbeddingOrigin = renderOrigin;
                return;
            }
            if (currentVersion == lastEmbeddingVersion && renderOrigin.equals(lastEmbeddingOrigin)) {
                return;
            }
            embeddingLightScanRuns++;
            int originSx = SectionPos.blockToSectionCoord(renderOrigin.getX());
            int originSy = SectionPos.blockToSectionCoord(renderOrigin.getY());
            int originSz = SectionPos.blockToSectionCoord(renderOrigin.getZ());
            scratchEmbeddingCenters.clear();
            for (int i = 0, n = embeddings.size(); i < n; i++) {
                VulkanEmbedding embedding = embeddings.get(i);
                float tx;
                float ty;
                float tz;
                if (embedding.parent == null) {
                    if (!embedding.data.rootTranslationIfSceneZero(scratchTranslation)) {
                        continue;
                    }
                    tx = scratchTranslation.x;
                    ty = scratchTranslation.y;
                    tz = scratchTranslation.z;
                } else {
                    if (embedding.data.lightingSceneId() != 0) {
                        continue;
                    }
                    embedding.composedPoseInto(scratchPose);
                    tx = scratchPose.m30();
                    ty = scratchPose.m31();
                    tz = scratchPose.m32();
                }
                if (!Float.isFinite(tx) || !Float.isFinite(ty) || !Float.isFinite(tz)) {
                    continue;
                }
                int wx = renderOrigin.getX() + (int) Math.floor(tx);
                int wy = renderOrigin.getY() + (int) Math.floor(ty);
                int wz = renderOrigin.getZ() + (int) Math.floor(tz);
                int sx = SectionPos.blockToSectionCoord(wx);
                int sy = SectionPos.blockToSectionCoord(wy);
                int sz = SectionPos.blockToSectionCoord(wz);
                if (Math.abs((long) sx - originSx) > VulkanFlywheelLightLut.MAX_SECTION_RADIUS
                        || Math.abs((long) sy - originSy) > VulkanFlywheelLightLut.MAX_SECTION_RADIUS
                        || Math.abs((long) sz - originSz) > VulkanFlywheelLightLut.MAX_SECTION_RADIUS) {
                    continue;
                }
                scratchEmbeddingCenters.add(SectionPos.asLong(sx, sy, sz));
            }
        }
        lastEmbeddingVersion = currentVersion;
        lastEmbeddingOrigin = renderOrigin;

        if (hasPublishedEmbeddingSections && setsEqual(cachedEmbeddingCenters, scratchEmbeddingCenters)) {
            return;
        }
        cachedEmbeddingCenters.clear();
        cachedEmbeddingCenters.addAll(scratchEmbeddingCenters);

        if (scratchEmbeddingCenters.isEmpty()) {
            if (hasPublishedEmbeddingSections) {
                hasPublishedEmbeddingSections = false;
                embeddingSectionRebuilds++;
                lightCache.extraSections(LongSets.EMPTY_SET);
            }
            return;
        }

        scratchExtraLightSections.clear();
        scratchExtraLightSections.ensureCapacity(Math.min(scratchEmbeddingCenters.size() * 75, 16384));
        LongIterator it = scratchEmbeddingCenters.iterator();
        while (it.hasNext()) {
            long center = it.nextLong();
            int sx = SectionPos.x(center);
            int sy = SectionPos.y(center);
            int sz = SectionPos.z(center);
            for (int dx = -2; dx <= 2; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        scratchExtraLightSections.add(SectionPos.asLong(sx + dx, sy + dy, sz + dz));
                    }
                }
            }
        }
        hasPublishedEmbeddingSections = true;
        embeddingSectionRebuilds++;
        lightCache.extraSections(scratchExtraLightSections);
    }

    private int snapshotDrawableEmbeddings() {
        int count = 0;
        synchronized (embeddings) {
            int n = embeddings.size();
            if (n == 0) {
                return 0;
            }
            for (int i = 0; i < n; i++) {
                VulkanEmbedding embedding = embeddings.get(i);
                VulkanInstancer<?>[] active = embedding.instancers.snapshotDrawable();
                if (active.length == 0) {
                    continue;
                }
                EmbeddingDraw ed;
                if (count < scratchEmbeddingDraws.size()) {
                    ed = scratchEmbeddingDraws.get(count);
                } else {
                    ed = new EmbeddingDraw();
                    scratchEmbeddingDraws.add(ed);
                }
                embedding.composedPoseInto(ed.pose);
                embedding.composedNormalInto(ed.normal);
                synchronized (embedding.data) {
                    embedding.data.lightingTransformInto(ed.lighting);
                    ed.sceneId = embedding.data.lightingSceneId();
                    ed.skyLightScale = embedding.data.skyLightScale();
                }
                ed.active = active;
                count++;
            }
        }
        return count;
    }

    private static boolean setsEqual(LongOpenHashSet a, LongOpenHashSet b) {
        if (a.size() != b.size()) {
            return false;
        }
        LongIterator it = b.iterator();
        while (it.hasNext()) {
            if (!a.contains(it.nextLong())) {
                return false;
            }
        }
        return true;
    }

    /** Diagnostics / test seam: number of active (non-deleted) embeddings owned by this engine. */
    int activeEmbeddingCount() {
        synchronized (embeddings) {
            return embeddings.size();
        }
    }

    /** Diagnostics / test seam: number of times embedding extra light sections were actually rebuilt. */
    long embeddingSectionRebuilds() {
        return embeddingSectionRebuilds;
    }

    /** Diagnostics / test seam: number of times updateEmbeddingLightSections scanned embeddings. */
    long embeddingLightScanRuns() {
        return embeddingLightScanRuns;
    }

    /** Diagnostics / test seam: live instancers tracked by the main instancer group. */
    int mainTrackedInstancerCount() {
        return instancers.trackedCount();
    }

    /** Diagnostics / test seam: total lookup map entries in the main instancer group. */
    int mainLookupEntryCount() {
        return instancers.lookupEntryCount();
    }

    /** Diagnostics / test seam: total non-empty bias+type inner maps in the main instancer group. */
    int mainLookupBucketCount() {
        return instancers.lookupBucketCount();
    }

    /** Diagnostics / test seam: active drawable (visibleCount > 0) instancers in the main group. */
    int mainActiveDrawableCount() {
        return instancers.activeDrawableCount();
    }

    /** Test seam: snapshots the bias-ordered active drawable instancers of the main group. */
    VulkanInstancer<?>[] snapshotMainDrawable() {
        return instancers.snapshotDrawable();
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
        synchronized (embeddings) {
            if (parent != null && parent.deleted) {
                throw new IllegalStateException("Parent Flywheel embedding is deleted");
            }
            VulkanEmbedding embedding = new VulkanEmbedding(parent, renderOrigin);
            embeddings.add(embedding);
            if (parent != null) {
                parent.children.add(embedding);
                parent.hasChildren = true;
            }
            embeddingsVersion.incrementAndGet();
            return embedding;
        }
    }

    @Override
    public <I extends Instance> Instancer<I> instancer(InstanceType<I> type, Model model, int bias) {
        if (!loggedInstancer) {
            loggedInstancer = true;
            net.vulkanmod.Initializer.LOGGER.info("Flywheel diagnostic: first instancer, meshes={}", model.meshes().size());
        }
        return instancers.instancer(type, model, bias);
    }

    void prepareFrame() {
        instancers.pack();
        synchronized (embeddings) {
            for (int i = 0, n = embeddings.size(); i < n; i++) {
                embeddings.get(i).instancers.pack();
            }
        }
    }

    private static final class EmbeddingDraw {
        final Matrix4f pose = new Matrix4f();
        final Matrix3f normal = new Matrix3f();
        final Matrix4f lighting = new Matrix4f();
        int sceneId;
        float skyLightScale = 1.0f;
        VulkanInstancer<?>[] active;
    }

    private static final class InstancerGroup implements InstancerProvider, VulkanInstancer.LifecycleListener {
        private static final VulkanInstancer<?>[] EMPTY_DRAWABLE = new VulkanInstancer<?>[0];
        private static final Comparator<VulkanInstancer<?>> BIAS_COMPARATOR =
                Comparator.comparingInt(VulkanInstancer::bias);

        private final Int2ObjectOpenHashMap<IdentityHashMap<InstanceType<?>, IdentityHashMap<Model, VulkanInstancer<?>>>> lookup =
                new Int2ObjectOpenHashMap<>();
        private final ArrayList<VulkanInstancer<?>> liveInstancers = new ArrayList<>();
        private final ArrayList<VulkanInstancer<?>> activeInstancers = new ArrayList<>();
        private final ArrayList<VulkanInstancer<?>> dirtyInstancers = new ArrayList<>();
        private final ArrayList<VulkanInstancer<?>> emptyCandidates = new ArrayList<>();
        private VulkanInstancer<?>[] drawSnapshot = EMPTY_DRAWABLE;
        private boolean drawSnapshotDirty;
        private boolean closed;

        @Override
        @SuppressWarnings("unchecked")
        public <I extends Instance> Instancer<I> instancer(InstanceType<I> type, Model model, int bias) {
            synchronized (VulkanInstancer.LOCK) {
                if (closed) {
                    throw new IllegalStateException("Flywheel instancer group is closed");
                }
                IdentityHashMap<InstanceType<?>, IdentityHashMap<Model, VulkanInstancer<?>>> types = lookup.get(bias);
                if (types == null) {
                    types = new IdentityHashMap<>();
                    lookup.put(bias, types);
                }
                IdentityHashMap<Model, VulkanInstancer<?>> models = types.get(type);
                if (models == null) {
                    models = new IdentityHashMap<>();
                    types.put(type, models);
                }
                VulkanInstancer<?> existing = models.get(model);
                if (existing != null) {
                    return (Instancer<I>) existing;
                }
                VulkanInstancer<I> created = new VulkanInstancer<>(type, model, bias, this);
                models.put(model, created);
                created.registeredInLookup = true;
                addLiveLocked(created);
                queueEmptyCandidateLocked(created);
                return created;
            }
        }

        @Override
        public boolean isClosedLocked() {
            return closed;
        }

        @Override
        public void onReactivatedLocked(VulkanInstancer<?> instancer) {
            if (closed) {
                return;
            }
            addLiveLocked(instancer);
            if (!instancer.registeredInLookup) {
                IdentityHashMap<InstanceType<?>, IdentityHashMap<Model, VulkanInstancer<?>>> types =
                        lookup.get(instancer.bias());
                if (types == null) {
                    types = new IdentityHashMap<>();
                    lookup.put(instancer.bias(), types);
                }
                IdentityHashMap<Model, VulkanInstancer<?>> models = types.get(instancer.type());
                if (models == null) {
                    models = new IdentityHashMap<>();
                    types.put(instancer.type(), models);
                }
                if (models.putIfAbsent(instancer.model(), instancer) == null) {
                    instancer.registeredInLookup = true;
                }
            }
        }

        @Override
        public void onBecameVisibleLocked(VulkanInstancer<?> instancer) {
            if (closed || instancer.activeIndex >= 0) {
                return;
            }
            instancer.activeIndex = activeInstancers.size();
            activeInstancers.add(instancer);
            drawSnapshotDirty = true;
        }

        @Override
        public void onBecameInvisibleLocked(VulkanInstancer<?> instancer) {
            removeActiveLocked(instancer);
        }

        @Override
        public void onDirtyLocked(VulkanInstancer<?> instancer) {
            if (closed || instancer.inDirtyList) {
                return;
            }
            instancer.inDirtyList = true;
            dirtyInstancers.add(instancer);
        }

        @Override
        public void onBecameEmptyLocked(VulkanInstancer<?> instancer) {
            if (closed) {
                return;
            }
            removeActiveLocked(instancer);
            queueEmptyCandidateLocked(instancer);
        }

        void pack() {
            List<VulkanInstancer.DetachedRing> retired = null;
            synchronized (VulkanInstancer.LOCK) {
                if (closed) {
                    return;
                }
                if (!emptyCandidates.isEmpty()) {
                    retired = new ArrayList<>(4);
                    pruneEmptyLocked(retired);
                }
                if (!dirtyInstancers.isEmpty()) {
                    for (int i = 0, n = dirtyInstancers.size(); i < n; i++) {
                        VulkanInstancer<?> instancer = dirtyInstancers.get(i);
                        instancer.inDirtyList = false;
                        if (instancer.hasVisibleLocked()) {
                            instancer.writeDirtyInstancesIfOpenLocked();
                        }
                    }
                    dirtyInstancers.clear();
                }
            }
            retireDetached(retired);
        }

        VulkanInstancer<?>[] snapshotDrawable() {
            List<VulkanInstancer.DetachedRing> retired = null;
            VulkanInstancer<?>[] result;
            synchronized (VulkanInstancer.LOCK) {
                if (closed) {
                    return EMPTY_DRAWABLE;
                }
                if (!emptyCandidates.isEmpty()) {
                    retired = new ArrayList<>(4);
                    pruneEmptyLocked(retired);
                }
                if (drawSnapshotDirty) {
                    int count = activeInstancers.size();
                    if (count == 0) {
                        drawSnapshot = EMPTY_DRAWABLE;
                    } else {
                        VulkanInstancer<?>[] next = activeInstancers.toArray(new VulkanInstancer<?>[count]);
                        int firstBias = next[0].bias();
                        boolean needsSort = false;
                        for (int i = 1; i < count; i++) {
                            if (next[i].bias() != firstBias) {
                                needsSort = true;
                                break;
                            }
                        }
                        if (needsSort) {
                            Arrays.sort(next, BIAS_COMPARATOR);
                        }
                        drawSnapshot = next;
                    }
                    drawSnapshotDirty = false;
                }
                result = drawSnapshot;
            }
            retireDetached(retired);
            return result;
        }

        void close() {
            List<VulkanInstancer.DetachedRing> retired = new ArrayList<>(4);
            synchronized (VulkanInstancer.LOCK) {
                if (closed) {
                    return;
                }
                closed = true;
                for (int i = 0, n = liveInstancers.size(); i < n; i++) {
                    liveInstancers.get(i).closeLocked(retired);
                }
                for (int i = 0, n = emptyCandidates.size(); i < n; i++) {
                    emptyCandidates.get(i).closeLocked(retired);
                }
                liveInstancers.clear();
                activeInstancers.clear();
                dirtyInstancers.clear();
                emptyCandidates.clear();
                lookup.clear();
                drawSnapshot = EMPTY_DRAWABLE;
                drawSnapshotDirty = false;
            }
            retireDetached(retired);
        }

        int trackedCount() {
            synchronized (VulkanInstancer.LOCK) {
                return liveInstancers.size();
            }
        }

        int activeDrawableCount() {
            synchronized (VulkanInstancer.LOCK) {
                return activeInstancers.size();
            }
        }

        int lookupEntryCount() {
            synchronized (VulkanInstancer.LOCK) {
                int total = 0;
                for (var types : lookup.values()) {
                    for (var models : types.values()) {
                        total += models.size();
                    }
                }
                return total;
            }
        }

        int lookupBucketCount() {
            synchronized (VulkanInstancer.LOCK) {
                int buckets = lookup.size();
                for (var types : lookup.values()) {
                    buckets += types.size();
                }
                return buckets;
            }
        }

        private void addLiveLocked(VulkanInstancer<?> instancer) {
            if (instancer.liveIndex >= 0) {
                return;
            }
            instancer.liveIndex = liveInstancers.size();
            liveInstancers.add(instancer);
        }

        private void removeLiveLocked(VulkanInstancer<?> instancer) {
            int idx = instancer.liveIndex;
            if (idx < 0) {
                return;
            }
            int lastIdx = liveInstancers.size() - 1;
            VulkanInstancer<?> last = liveInstancers.remove(lastIdx);
            if (idx != lastIdx) {
                liveInstancers.set(idx, last);
                last.liveIndex = idx;
            }
            instancer.liveIndex = -1;
        }

        private void removeActiveLocked(VulkanInstancer<?> instancer) {
            int idx = instancer.activeIndex;
            if (idx < 0) {
                return;
            }
            int lastIdx = activeInstancers.size() - 1;
            VulkanInstancer<?> last = activeInstancers.remove(lastIdx);
            if (idx != lastIdx) {
                activeInstancers.set(idx, last);
                last.activeIndex = idx;
            }
            instancer.activeIndex = -1;
            drawSnapshotDirty = true;
        }

        private void queueEmptyCandidateLocked(VulkanInstancer<?> instancer) {
            if (instancer.inEmptyCandidates) {
                return;
            }
            instancer.inEmptyCandidates = true;
            emptyCandidates.add(instancer);
        }

        private void pruneEmptyLocked(List<VulkanInstancer.DetachedRing> retiredOut) {
            boolean anyPruned = false;
            boolean pruneDirty = false;
            for (int i = 0, n = emptyCandidates.size(); i < n; i++) {
                VulkanInstancer<?> candidate = emptyCandidates.get(i);
                candidate.inEmptyCandidates = false;
                if (!candidate.isEmptyLocked()) {
                    continue;
                }
                anyPruned = true;
                if (candidate.inDirtyList) {
                    pruneDirty = true;
                }
                if (candidate.registeredInLookup) {
                    removeFromLookupLocked(candidate);
                    candidate.registeredInLookup = false;
                }
                removeActiveLocked(candidate);
                removeLiveLocked(candidate);
                candidate.releaseResourcesIfEmptyLocked(retiredOut);
            }
            emptyCandidates.clear();
            if (pruneDirty && !dirtyInstancers.isEmpty()) {
                int write = 0;
                for (int i = 0, n = dirtyInstancers.size(); i < n; i++) {
                    VulkanInstancer<?> inst = dirtyInstancers.get(i);
                    if (inst.isEmptyLocked()) {
                        inst.inDirtyList = false;
                    } else {
                        dirtyInstancers.set(write++, inst);
                    }
                }
                if (write < dirtyInstancers.size()) {
                    dirtyInstancers.subList(write, dirtyInstancers.size()).clear();
                }
            }
            if (anyPruned && drawSnapshot.length > 0) {
                // Drop stale snapshot array immediately so pruned instancers become GC-eligible even before draw().
                drawSnapshot = EMPTY_DRAWABLE;
                drawSnapshotDirty = !activeInstancers.isEmpty();
            }
        }

        private void removeFromLookupLocked(VulkanInstancer<?> instancer) {
            int bias = instancer.bias();
            IdentityHashMap<InstanceType<?>, IdentityHashMap<Model, VulkanInstancer<?>>> types = lookup.get(bias);
            if (types == null) {
                return;
            }
            InstanceType<?> type = instancer.type();
            IdentityHashMap<Model, VulkanInstancer<?>> models = types.get(type);
            if (models == null) {
                return;
            }
            Model model = instancer.model();
            if (models.get(model) == instancer) {
                models.remove(model);
                if (models.isEmpty()) {
                    types.remove(type);
                    if (types.isEmpty()) {
                        lookup.remove(bias);
                    }
                }
            }
        }

        private static void retireDetached(List<VulkanInstancer.DetachedRing> retired) {
            if (retired == null || retired.isEmpty()) {
                return;
            }
            for (int i = 0, n = retired.size(); i < n; i++) {
                retired.get(i).retire();
            }
        }
    }

    private final class VulkanEmbedding implements VisualEmbedding {
        private final VulkanEmbedding parent;
        private final List<VulkanEmbedding> children = new ArrayList<>();
        private final VulkanEmbeddingData data = new VulkanEmbeddingData();
        private final Vec3i origin;
        private final InstancerGroup instancers = new InstancerGroup();
        private volatile boolean hasChildren;
        private boolean deleted;

        private VulkanEmbedding(VulkanEmbedding parent, Vec3i origin) {
            this.parent = parent;
            this.origin = origin;
        }

        private void composedPoseInto(Matrix4f dst) {
            if (parent == null) {
                data.poseInto(dst);
                return;
            }
            Matrix4f local = data.pose();
            parent.composedPoseInto(dst);
            dst.mul(local);
        }

        private void composedNormalInto(Matrix3f dst) {
            if (parent == null) {
                data.normalInto(dst);
                return;
            }
            Matrix3f local = data.normal();
            parent.composedNormalInto(dst);
            dst.mul(local);
        }

        @Override
        public void transforms(Matrix4fc pose, Matrix3fc normal) {
            boolean leafRootAligned = parent == null && !hasChildren && originSectionAligned;
            if (data.updateTransformsAndCheckLightSectionDirty(pose, normal, leafRootAligned)) {
                embeddingsVersion.incrementAndGet();
            }
        }

        @Override
        public void delete() {
            synchronized (embeddings) {
                deleteLocked();
            }
        }

        private void deleteLocked() {
            if (deleted) {
                return;
            }
            deleted = true;
            embeddings.remove(this);
            if (parent != null) {
                parent.children.remove(this);
                parent.hasChildren = !parent.children.isEmpty();
            }
            if (!children.isEmpty()) {
                List<VulkanEmbedding> toDelete = List.copyOf(children);
                children.clear();
                hasChildren = false;
                for (int i = 0, n = toDelete.size(); i < n; i++) {
                    toDelete.get(i).deleteLocked();
                }
            }
            instancers.close();
            embeddingsVersion.incrementAndGet();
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
