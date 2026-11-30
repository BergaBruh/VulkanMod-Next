package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.vulkanmod.compat.CompatDetector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets chunk builders hand block entities to Flywheel instead of compiling a vanilla renderer for them.
 *
 * <p>A worker thread only does the registry lookup ({@code VisualizationHelper.skipVanillaRender}) and queues a
 * registration; the Flywheel manager call happens on the client thread in {@link #tick()}, so adds can never interleave
 * with a manager teardown on another thread. See {@link FlywheelVisualRegistration} for that hand-off and
 * {@link FlywheelVisualLifecycle} for the rule that decides when vanilla rendering may be skipped.
 *
 * <p>Skipping vanilla is only allowed after the visual has been observed to exist: {@link #visualExists} looks the block
 * entity up by identity ({@code Storage.visuals.get(blockEntity)}) on the client thread, not by position, because a
 * replaced block entity can inherit an older visual's position. If that lookup is unavailable (a Flywheel version whose
 * internals moved), nothing is ever confirmed, which keeps the vanilla renderer for every block — visibly worse
 * rendering, never a missing block.
 *
 * <p>Accepted cost, stated plainly: a confirmed block entity is drawn twice — once by the vanilla renderer still
 * compiled in its section, once by Flywheel — for the one to three frames between the confirmation and the section
 * rebuild that removes the vanilla renderer. On a client that cannot rebuild (a lost rebuild request) that overlap
 * persists; the alternative, skipping vanilla before the visual exists, hides the block instead, which is the defect
 * this design exists to prevent.
 *
 * <p>Cancelled compilations are covered by the same rule: a section compile that is thrown away never decided anything
 * on its own, because the vanilla renderer is only dropped after a separate, confirmed registration — the visual itself
 * does not live in the section, so a discarded section costs at most one extra compile.
 *
 * <p>A {@link BlockEntity} reference is handed from a worker to the client thread without synchronizing the block
 * entity. Only {@code isRemoved()}, {@code getLevel()} and {@code getBlockPos()} are read, and only on the client thread
 * or for a registry lookup — the same access pattern Flywheel's own section-compiler mixin uses from worker threads.
 */
public final class FlywheelBlockEntityBridge {
    private static final boolean LOADED = CompatDetector.isModLoaded("flywheel");
    private static final AtomicBoolean REPORTED = new AtomicBoolean();
    /** One report for a storage/identity lookup failure; rebuild delivery failures report through {@link #REBUILDS}. */
    private static final AtomicBoolean LOOKUP_REPORTED = new AtomicBoolean();
    /** One report for the first delivered rebuild, so a log proves the hand-back actually reached the section grid. */
    private static final AtomicBoolean DELIVERY_REPORTED = new AtomicBoolean();
    /** Armed by {@link #reset()} when hand-back rebuilds are queued, so their delivery is reported separately. */
    private static final AtomicBoolean HANDBACK_PENDING = new AtomicBoolean();
    /** Client thread: sections that must be recompiled to add or drop vanilla renderers, retried until delivered. */
    private static final FlywheelSectionRebuilds REBUILDS =
            new FlywheelSectionRebuilds(reason -> net.vulkanmod.Initializer.LOGGER.warn(reason));
    private static final FlywheelVisualLifecycle<BlockEntity> LIFECYCLE = new FlywheelVisualLifecycle<>(
            Flywheel::tryAdd,
            FlywheelBlockEntityBridge::isCurrent,
            FlywheelBlockEntityBridge::visualExists,
            FlywheelBlockEntityBridge::currentStorage,
            FlywheelBlockEntityBridge::requestRebuild,
            reason -> net.vulkanmod.Initializer.LOGGER.warn(reason));
    /**
     * Client-thread queue for block entities that have a Flywheel visual but still keep their vanilla renderer
     * ({@code canVisualize == true && skipVanillaRender == false}, e.g. Create belt controllers, mixers, saws,
     * depots). Vanilla Flywheel's {@code SectionCompilerMixin} always queues these via {@code queueAdd} even when
     * returning {@code false}; skipping them here leaves their Flywheel geometry missing because their vanilla
     * renderers omit it whenever Flywheel is active.
     */
    private static final FlywheelVisualRegistration<BlockEntity> VISUAL_WITH_VANILLA =
            new FlywheelVisualRegistration<>(
                    Flywheel::queueAdd,
                    FlywheelBlockEntityBridge::isCurrent,
                    reason -> net.vulkanmod.Initializer.LOGGER.warn(reason));

    private FlywheelBlockEntityBridge() {}

    /**
     * Worker-thread safe: registry lookup, a queue submit, and a set lookup. No Flywheel manager access.
     *
     * @return {@code true} when this block entity must not be drawn by the vanilla renderer, which is only the case
     *         once Flywheel has created a visual for it and its visualizer requests skipping vanilla rendering
     */
    public static boolean tryAdd(BlockEntity blockEntity) {
        if (!LOADED) return false;
        // A demoted backend is being torn down; the vanilla renderer has to take the block back.
        if (FlywheelFallbackController.globallyDemoted()) return false;
        boolean canVisualize;
        boolean skipVanillaRender;
        try {
            canVisualize = Flywheel.canVisualize(blockEntity);
            if (!canVisualize) return false;
            skipVanillaRender = Flywheel.skipVanillaRender(blockEntity);
        } catch (RuntimeException | LinkageError e) {
            // LinkageError covers a half-loaded Flywheel; VirtualMachineError is intentionally left alone.
            if (REPORTED.compareAndSet(false, true)) {
                net.vulkanmod.Initializer.LOGGER.warn(
                        "Flywheel could not classify block entity {}; it renders vanilla", blockEntity.getType(), e);
            }
            return false;
        }
        if (!skipVanillaRender) {
            VISUAL_WITH_VANILLA.submit(blockEntity);
            return false;
        }
        // Always submit, even for an already confirmed block entity: this is also how a visual lost to a manager
        // teardown is restored, because the next client tick drains this submit against the current manager.
        LIFECYCLE.submit(blockEntity);
        return LIFECYCLE.shouldSkipVanilla(blockEntity);
    }

    /**
     * Client thread, once per client tick (20 Hz), registered on {@code ClientTickEvent.Post}. This is the single pump of
     * the block entity bridge: the render callback no longer calls it, so the confirmation window
     * ({@link FlywheelVisualLifecycle#CONFIRM_TICKS} ticks), the revalidation batch and the retry counters advance at a
     * fixed rate instead of scaling with the frame rate, and they keep advancing when no frames are rendered at all.
     *
     * <p>It also has to run while our backend is demoted: Flywheel then selects {@code flywheel:off}, this engine is never
     * created, and only the client tick can still drain the queue and deliver the rebuilds that hand skipped vanilla
     * renderers back.
     */
    public static void tick() {
        if (!LOADED) return;
        if (FlywheelFallbackController.globallyDemoted()) {
            // Nothing may be added to a manager that is going away; hand the confirmed visuals back to vanilla. The
            // rebuilds requested by that hand-back must still be delivered here — the engine no longer draws, so there is
            // no later flush, and a section without its vanilla renderer would leave the block invisible until a reload.
            reset();
            flushRebuilds();
            return;
        }
        int confirmedBefore = LIFECYCLE.confirmedCount();
        LIFECYCLE.tick();
        try {
            VISUAL_WITH_VANILLA.drain();
        } catch (RuntimeException | LinkageError e) {
            if (REPORTED.compareAndSet(false, true)) {
                net.vulkanmod.Initializer.LOGGER.warn(
                        "Flywheel failed to drain visual-with-vanilla block entities", e);
            }
        }
        int confirmedAfter = LIFECYCLE.confirmedCount();
        if (confirmedBefore == 0 && confirmedAfter > 0) {
            // Evidence for the client log: from here on these block entities are drawn by Flywheel and their sections
            // are rebuilt without the vanilla renderer.
            net.vulkanmod.Initializer.LOGGER.info(
                    "Flywheel confirmed {} block entity visual(s); rebuilding their sections to drop the vanilla renderers",
                    confirmedAfter);
        }
        flushRebuilds();
    }

    /**
     * Client thread. Called when the visuals may be gone without a rebuild: engine teardown (world change, backend
     * switch) and demotion. Every section that had a skipped vanilla renderer is queued for a rebuild.
     *
     * <p>Deliberately does not flush the rebuild requests: on demotion this runs inside the frame that just failed, so
     * the next {@link #tick()} — that is, the next client tick — delivers them once the frame is over.
     */
    public static void reset() {
        if (!LOADED) return;
        int confirmed = LIFECYCLE.confirmedCount();
        LIFECYCLE.reset();
        VISUAL_WITH_VANILLA.clear();
        if (REBUILDS.pendingCount() > 0) HANDBACK_PENDING.set(true);
        if (confirmed > 0) {
            // Evidence for the client log: these block entities go back to their vanilla renderers, which needs the
            // containing sections recompiled. The requests stay queued here; tick() flushes them, including in its demoted
            // branch, and flushRebuilds() drops requests that belong to a world that is gone.
            net.vulkanmod.Initializer.LOGGER.info(
                    "Flywheel handed {} block entity visual(s) back to the vanilla renderer; their sections are queued for"
                            + " a rebuild", confirmed);
        }
    }

    /** Diagnostics: how many block entity visuals are still waiting for an accepting manager. */
    public static int awaitingCount() {
        return LOADED ? LIFECYCLE.awaitingCount() + VISUAL_WITH_VANILLA.awaitingCount() : 0;
    }

    /** Diagnostics: how many accepted visuals are still waiting to be observed in Flywheel's storage. */
    public static int pendingConfirmCount() {
        return LOADED ? LIFECYCLE.pendingConfirmCount() : 0;
    }

    /** Diagnostics: how many block entities currently rely on Flywheel instead of their vanilla renderer. */
    public static int confirmedCount() {
        return LOADED ? LIFECYCLE.confirmedCount() : 0;
    }

    /**
     * Reads {@code Minecraft.getInstance()} from worker threads on purpose: it is a plain static field read, and a
     * stale answer only costs one section compile with a vanilla renderer (never an invisible block, because the answer
     * only ever allows skipping vanilla for a visual Flywheel already created).
     */
    private static boolean isCurrent(BlockEntity blockEntity) {
        Minecraft client = Minecraft.getInstance();
        return !blockEntity.isRemoved() && client != null && client.level != null
                && blockEntity.getLevel() == client.level;
    }

    /**
     * Client thread. Asks Flywheel whether a visual for <em>this</em> block entity instance exists: an accepted
     * registration only means the transaction was queued, and {@code Storage.add} can still end up creating nothing.
     *
     * <p>The lookup is by identity ({@code Storage.visuals.get(blockEntity)}), not by position. Flywheel keys its storage
     * by block entity and clears the per-position index by position on removal, so a positional probe can be answered by
     * a visual of a replaced predecessor — or be wiped by that predecessor's removal — and either way the block would be
     * treated as unconfirmed forever, rebuilding its section every {@link FlywheelVisualLifecycle#CONFIRM_TICKS} ticks.
     *
     * @param storage the storage resolved once for this tick, see {@link #currentStorage()}
     */
    private static boolean visualExists(Object storage, BlockEntity blockEntity) {
        if (storage == null) return false;
        Map<?, ?> visuals;
        try {
            visuals = StorageLookup.visuals(storage);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            reportLookupFailure(e);
            return false;
        }
        if (visuals == null) {
            // No identity view of Flywheel's storage: nothing can be confirmed. Keeping the vanilla renderer for every
            // block entity is the safe outcome, and it is the documented behaviour of this class.
            return false;
        }
        return visuals.get(blockEntity) != null;
    }

    /** Client thread. Identity of the storage the confirmed keys belong to; a reload replaces it wholesale. */
    private static Object currentStorage() {
        Minecraft client = Minecraft.getInstance();
        if (client == null) return null;
        LevelAccessor level = client.level;
        if (level == null) return null;
        if (!StorageLookup.available()) return null;
        try {
            Object manager = dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl.get(level);
            if (manager == null) return null;
            Object visualManager = StorageLookup.BLOCK_ENTITIES.invoke(manager);
            if (visualManager == null) return null;
            return StorageLookup.GET_STORAGE.invoke(visualManager);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            reportLookupFailure(e);
            return null;
        }
    }

    private static void reportLookupFailure(Throwable failure) {
        if (LOOKUP_REPORTED.compareAndSet(false, true)) {
            net.vulkanmod.Initializer.LOGGER.warn(
                    "Flywheel does not expose its block entity visual storage; vanilla renderers are kept for every block"
                            + " entity instead of risking an invisible block", failure);
        }
    }

    private static void requestRebuild(BlockEntity blockEntity) {
        if (!isCurrent(blockEntity)) return;
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.level == null) return;
        BlockPos pos = blockEntity.getBlockPos();
        REBUILDS.request(client.level, SectionPos.asLong(
                SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getY()),
                SectionPos.blockToSectionCoord(pos.getZ())));
    }

    private static void flushRebuilds() {
        if (REBUILDS.pendingCount() == 0) return;
        Minecraft client = Minecraft.getInstance();
        if (client == null) return;
        LevelRenderer levelRenderer = client.levelRenderer;
        if (levelRenderer == null) {
            // Keep the requests: the renderer is between worlds and will exist again for the next tick of this level.
            return;
        }
        int delivered = REBUILDS.flush(client.level, packed ->
                levelRenderer.setSectionDirty(SectionPos.x(packed), SectionPos.y(packed), SectionPos.z(packed)));
        if (delivered > 0 && HANDBACK_PENDING.compareAndSet(true, false)) {
            net.vulkanmod.Initializer.LOGGER.info(
                    "VulkanMod rebuilt {} section(s) so Flywheel block entity visuals hand back to the vanilla renderer",
                    delivered);
        }
        if (delivered > 0 && DELIVERY_REPORTED.compareAndSet(false, true)) {
            net.vulkanmod.Initializer.LOGGER.info(
                    "VulkanMod queued and delivered section rebuilds for Flywheel block entity visuals ({} section(s)"
                            + " this tick); Flywheel visuals and vanilla renderers now agree on those sections",
                    delivered);
        }
    }

    private static final class Flywheel {
        private static boolean canVisualize(BlockEntity blockEntity) {
            return dev.engine_room.flywheel.lib.visualization.VisualizationHelper.canVisualize(blockEntity);
        }

        private static boolean queueAdd(BlockEntity blockEntity) {
            Level level = blockEntity.getLevel();
            if (level == null) return false;
            var manager = dev.engine_room.flywheel.api.visualization.VisualizationManager.get(level);
            if (manager == null) return false;
            if (!dev.engine_room.flywheel.lib.visualization.VisualizationHelper.canVisualize(blockEntity)) return false;
            manager.blockEntities().queueAdd(blockEntity);
            return true;
        }

        private static boolean tryAdd(BlockEntity blockEntity) {
            return dev.engine_room.flywheel.lib.visualization.VisualizationHelper.tryAddBlockEntity(blockEntity);
        }

        private static boolean skipVanillaRender(BlockEntity blockEntity) {
            return dev.engine_room.flywheel.lib.visualization.VisualizationHelper.skipVanillaRender(blockEntity);
        }
    }

    /**
     * Lazy reflective access to the implementation details that are not part of Flywheel's API surface:
     * {@code VisualizationManagerImpl.blockEntities()}, {@code VisualManagerImpl.getStorage()}, the identity map
     * {@code Storage.visuals} and, as a fallback, {@code BlockEntityStorage.visualAtPos(long)}. Resolved once; when a
     * future Flywheel moves them, {@link #available()} stays false and no block entity is ever confirmed (vanilla
     * renderers for everything, never an invisible block).
     */
    private static final class StorageLookup {
        static final Method BLOCK_ENTITIES;
        static final Method GET_STORAGE;
        /** {@code Storage.visuals} — keyed by block entity instance, which is what confirmation must check. */
        static final Field VISUALS;

        static {
            Method blockEntities = null;
            Method getStorage = null;
            Field visuals = null;
            try {
                blockEntities = dev.engine_room.flywheel.impl.visualization.VisualizationManagerImpl.class
                        .getMethod("blockEntities");
                getStorage = dev.engine_room.flywheel.impl.visualization.VisualManagerImpl.class
                        .getMethod("getStorage");
                visuals = dev.engine_room.flywheel.impl.visualization.storage.Storage.class.getDeclaredField("visuals");
                visuals.setAccessible(true);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                LOOKUP_REPORTED.set(true);
                net.vulkanmod.Initializer.LOGGER.warn(
                        "Flywheel does not expose its block entity visual storage by identity; vanilla renderers are kept"
                                + " for every block entity instead of risking an invisible block", e);
            }
            BLOCK_ENTITIES = blockEntities;
            GET_STORAGE = getStorage;
            VISUALS = visuals;
        }

        static boolean available() {
            return BLOCK_ENTITIES != null && GET_STORAGE != null && VISUALS != null;
        }

        /** The identity map of Flywheel's storage, or {@code null} when it cannot be read. */
        static Map<?, ?> visuals(Object storage) throws ReflectiveOperationException {
            if (VISUALS == null) return null;
            return (Map<?, ?>) VISUALS.get(storage);
        }
    }
}
