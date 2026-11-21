package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Decides whether the vanilla block entity renderer may be skipped for a block entity.
 *
 * <p>The rule is the whole point of this class: vanilla is skipped <em>only</em> for a block entity whose visual Flywheel
 * has actually created on the client thread. An accepted registration is not enough — Flywheel's
 * {@code VisualManagerImpl.processQueue} runs later, and {@code Storage.add} can still end up with no visual
 * ({@code BlockEntityVisualizer.createVisual} may return null, and a factory may simply fail). So a key goes through
 * three stages:
 *
 * <ol>
 *   <li>queued — the worker submitted it, nothing is known yet;</li>
 *   <li>pending confirmation — Flywheel accepted the add, and {@link #tick()} now asks {@link #visualExists} whether the
 *       visual of <em>this</em> block entity is really in Flywheel's storage; after {@link #CONFIRM_TICKS} ticks without
 *       a visual the key is dropped and reported, and the vanilla renderer keeps drawing the block;</li>
 *   <li>confirmed — the visual exists; only now is the vanilla renderer skipped, and the containing section is rebuilt
 *       once so that the compiled vanilla renderer goes away.</li>
 * </ol>
 *
 * <p>Confirmation is checked against the block entity <em>instance</em>, not its position: a block entity replaced at
 * the same position (a same-block swap, a chunk re-created around a stale visual) must not be confirmed by a visual that
 * belongs to its predecessor.
 *
 * <p>After confirmation the visual can still disappear without the storage being replaced: Flywheel's
 * {@code Storage.recreateAll} runs on every render origin change and can leave a key without a visual when a factory
 * fails, and a manager teardown can drop single entries. So a rotating window of confirmed keys is re-validated on every
 * client tick ({@link #REVALIDATE_BATCH} keys per tick); a key whose visual is gone is released again, which puts the
 * vanilla renderer back through a section rebuild.
 *
 * <p>Confirmed keys are released when the visual storage they were confirmed against is replaced wholesale (Flywheel
 * drops its managers on a resource reload or a world change), when the block entity stops being current (unloaded world,
 * removed block entity — dropped silently, the section is rebuilt anyway) and on {@link #reset()}. Releasing always
 * requests a rebuild, so the vanilla renderer comes back instead of the block disappearing.
 *
 * <p>Every submit is repeated on every compile of its section, including for confirmed entries: that is how a visual
 * lost to a teardown comes back — the rebuild re-submits, the drain re-adds, and the pending stage re-confirms.
 *
 * <p>{@link #tick()} never throws: it is pumped from the client tick ({@code ClientTickEvent.Post}), outside our engine's
 * guarded render callback, so an exception here would escape into the client tick path instead of being contained.
 *
 * @param <K> the key type; identity semantics are assumed, which holds for {@code BlockEntity}
 */
final class FlywheelVisualLifecycle<K> {
    /**
     * Ticks a key may stay in the pending stage before it is given up on. Flywheel creates the visual on the tick after
     * the queue add, so a handful of ticks is plenty; the window is generous only to ride out a stutter. It counts
     * <em>client ticks</em>: {@link #tick()} is pumped once per client tick (20 Hz) by {@code ClientTickEvent.Post}, so
     * the window is about a second of wall-clock time at any frame rate and keeps advancing while no frame is drawn.
     */
    static final int CONFIRM_TICKS = 20;
    /**
     * Confirmed keys re-validated per tick. Confirming is cheap (two hash lookups once the storage is resolved), so the
     * whole set could be walked, but a bounded window keeps the cost flat for a base with hundreds of machines while
     * still noticing a visual lost to {@code recreateAll} within a couple of seconds.
     */
    static final int REVALIDATE_BATCH = 8;

    private final FlywheelVisualRegistration<K> registration;
    private final Predicate<K> isCurrent;
    private final BiPredicate<Object, K> visualExists;
    private final Supplier<Object> storageIdentity;
    private final Consumer<K> requestRebuild;
    private final Consumer<String> reporter;
    /** Client-thread set of visuals Flywheel created; read by workers in {@link #shouldSkipVanilla}. */
    private final Set<K> confirmed = ConcurrentHashMap.newKeySet();
    /** Client-thread: accepted keys waiting for the visual to show up, with the number of ticks spent waiting. */
    private final Map<K, Integer> pendingConfirm = new ConcurrentHashMap<>();
    /** Client-thread: rotating window of confirmed keys still to re-validate. */
    private final Deque<K> revalidate = new ArrayDeque<>();
    /** Guards {@link #tick()} against a re-entrant call from one of its own callbacks. */
    private final AtomicBoolean ticking = new AtomicBoolean();
    /** One report per distinct failure, so a broken callback cannot flood the log every tick. */
    private final AtomicBoolean tickFailureReported = new AtomicBoolean();
    private final AtomicBoolean rebuildFailureReported = new AtomicBoolean();
    /** The visual storage the confirmed keys were confirmed against; replaced on a reload or a world change. */
    private Object confirmedStorage;

    FlywheelVisualLifecycle(Predicate<K> add, Predicate<K> isCurrent, BiPredicate<Object, K> visualExists,
                            Supplier<Object> storageIdentity, Consumer<K> requestRebuild, Consumer<String> reporter) {
        this.isCurrent = isCurrent;
        this.visualExists = visualExists;
        this.storageIdentity = storageIdentity;
        this.requestRebuild = requestRebuild;
        this.reporter = reporter;
        // Captures the parameter, not the field: the registration is created before the field is visible.
        this.registration = new FlywheelVisualRegistration<>(add, key -> isCurrent.test(key), reporter);
    }

    /**
     * Worker-thread safe. {@code true} only when Flywheel created a visual for this key in the current level, i.e. when
     * skipping the vanilla renderer cannot make the block disappear.
     */
    boolean shouldSkipVanilla(K key) {
        return confirmed.contains(key) && isCurrent.test(key);
    }

    /** Any thread. */
    void submit(K key) {
        registration.submit(key);
    }

    /** Client thread, once per client tick (20 Hz, {@code ClientTickEvent.Post}). Never throws. */
    void tick() {
        if (!ticking.compareAndSet(false, true)) {
            // A callback below re-entered us (a rebuild request that immediately recompiles a section, for instance).
            // The work is already in flight for this tick; a second pass would only double-count wait ticks.
            return;
        }
        try {
            // Resolved once per tick: the storage identity and the visual lookups share it (F5).
            Object storage = currentStorage();
            sweepStale();
            releaseIfStorageChanged(storage);
            var outcome = registration.drain();
            for (K key : outcome.accepted()) {
                // Accepted is not confirmed: Flywheel creates the visual on a later tick.
                pendingConfirm.putIfAbsent(key, 0);
            }
            for (K key : outcome.expired()) {
                // Never accepted, so no visual was created and the section still contains the vanilla renderer. A stale
                // confirmation from an earlier cycle must not outlive it, or the block would be hidden once that section
                // is rebuilt for another reason.
                pendingConfirm.remove(key);
                if (confirmed.remove(key)) {
                    revalidate.remove(key);
                    rebuild(key, true);
                }
            }
            confirmPending(storage);
            revalidateConfirmed(storage);
        } catch (RuntimeException | LinkageError e) {
            // Runs on the client tick, outside the engine's guarded render block, so an escape here would reach the
            // client tick path. Keep the state as it is, report once, and try again next tick: an unreported retry
            // loop would be worse.
            if (tickFailureReported.compareAndSet(false, true)) {
                reporter.accept("Flywheel block entity visual tracking failed (" + FlywheelVisualRegistration
                        .describe(e) + "); some blocks may keep their vanilla renderer until the next reload");
            }
        } finally {
            ticking.set(false);
        }
    }

    /**
     * Client thread. Called when the visuals may have disappeared without a rebuild (engine teardown, demotion):
     * everything confirmed is handed back to the vanilla renderer.
     */
    void reset() {
        for (K key : confirmed) {
            if (isCurrent.test(key)) {
                rebuild(key, true);
            }
        }
        confirmed.clear();
        pendingConfirm.clear();
        revalidate.clear();
        confirmedStorage = null;
        registration.clear();
    }

    /** Diagnostics only, and only meaningful on the client thread. */
    int awaitingCount() {
        return registration.awaitingCount() + pendingConfirm.size();
    }

    /** Diagnostics only. */
    int confirmedCount() {
        return confirmed.size();
    }

    /** Diagnostics only, and only meaningful on the client thread. */
    int pendingConfirmCount() {
        return pendingConfirm.size();
    }

    /**
     * Drops keys that no longer belong to the current level (removed block entity, unloaded world). No rebuild is
     * requested: the block is gone, and its section is rebuilt by whatever removed it. Without this sweep a long session
     * would accumulate block entity and level references, and {@link #reset()} would report them as handed back.
     */
    private void sweepStale() {
        confirmed.removeIf(key -> !isCurrent.test(key));
        pendingConfirm.keySet().removeIf(key -> !isCurrent.test(key));
        revalidate.removeIf(key -> !isCurrent.test(key));
    }

    private void confirmPending(Object storage) {
        if (pendingConfirm.isEmpty()) return;
        List<K> dropped = null;
        for (Map.Entry<K, Integer> entry : pendingConfirm.entrySet()) {
            K key = entry.getKey();
            if (!isCurrent.test(key)) {
                pendingConfirm.remove(key);
                continue;
            }
            if (visualExists.test(storage, key)) {
                pendingConfirm.remove(key);
                if (confirmed.add(key)) {
                    confirmedStorage = storage;
                    // Rebuild once: this is what drops the vanilla renderer that the section compiled without knowing
                    // whether Flywheel would really draw the block.
                    rebuild(key, false);
                }
                continue;
            }
            int waited = entry.getValue() + 1;
            if (waited > CONFIRM_TICKS) {
                pendingConfirm.remove(key);
                if (dropped == null) dropped = new ArrayList<>(2);
                dropped.add(key);
            } else {
                entry.setValue(waited);
            }
        }
        if (dropped != null) {
            for (K key : dropped) {
                reporter.accept("Flywheel accepted a block entity visual for " + key + " but created none within "
                        + CONFIRM_TICKS + " ticks; the vanilla renderer keeps drawing it");
            }
        }
    }

    /**
     * Re-checks a rotating window of confirmed keys. Needed because a visual can vanish while the storage object stays
     * the same ({@code Storage.recreateAll} on an origin change, a single manager removal): without this a key would stay
     * confirmed and the block would be invisible until the next reload.
     */
    private void revalidateConfirmed(Object storage) {
        if (confirmed.isEmpty()) {
            revalidate.clear();
            return;
        }
        if (revalidate.isEmpty()) {
            revalidate.addAll(confirmed);
        }
        int budget = Math.min(REVALIDATE_BATCH, revalidate.size());
        List<K> lost = null;
        List<K> alive = null;
        for (int i = 0; i < budget; i++) {
            K key = revalidate.poll();
            if (key == null) break;
            if (!confirmed.contains(key) || !isCurrent.test(key)) continue;
            if (visualExists.test(storage, key)) {
                if (alive == null) alive = new ArrayList<>(budget);
                alive.add(key);
                continue;
            }
            confirmed.remove(key);
            if (lost == null) lost = new ArrayList<>(2);
            lost.add(key);
            rebuild(key, true);
        }
        if (alive != null) revalidate.addAll(alive);
        if (lost != null) {
            reporter.accept("Flywheel lost " + lost.size() + " block entity visual(s); the vanilla renderer is back for "
                    + "them until they are re-registered");
        }
    }

    private void releaseIfStorageChanged(Object current) {
        if (confirmed.isEmpty()) {
            confirmedStorage = null;
            return;
        }
        if (confirmedStorage == null) {
            // Confirmed before the identity was recorded, or the lookup was unavailable: trust the keys but adopt the
            // current identity so a later replacement is still noticed.
            confirmedStorage = current;
            return;
        }
        if (current == null || current == confirmedStorage) {
            return;
        }
        // Flywheel replaced (or destroyed) its visualization manager: every visual behind these keys is gone.
        int released = confirmed.size();
        for (K key : confirmed) {
            if (isCurrent.test(key)) {
                rebuild(key, true);
            }
        }
        confirmed.clear();
        revalidate.clear();
        confirmedStorage = current;
        reporter.accept("Flywheel replaced its visual storage; " + released
                + " block entity visual(s) are back on the vanilla renderer until they are re-registered");
    }

    /**
     * Requests a rebuild, containing a failure. The two situations are not the same, so they are reported differently:
     * after a <em>confirmation</em> the section still contains the vanilla renderer next to the Flywheel visual, so a
     * refused rebuild costs a doubly drawn block entity; after a <em>release</em> the vanilla renderer is gone from the
     * section, so a refused rebuild means the block stays invisible until that section is rebuilt by something else.
     *
     * @param released {@code true} when the key was just removed from the confirmed set
     */
    private void rebuild(K key, boolean released) {
        try {
            requestRebuild.accept(key);
        } catch (RuntimeException | LinkageError e) {
            if (rebuildFailureReported.compareAndSet(false, true)) {
                reporter.accept("Flywheel could not request a section rebuild for a block entity visual ("
                        + FlywheelVisualRegistration.describe(e) + "); "
                        + (released
                        ? "the block has no vanilla renderer left in its section, so it stays invisible until that"
                        + " section is rebuilt for another reason"
                        : "the block keeps its vanilla renderer next to the Flywheel visual until its section is"
                        + " rebuilt for another reason"));
            }
        }
    }
    private Object currentStorage() {
        try {
            return storageIdentity.get();
        } catch (RuntimeException | LinkageError e) {
            // Never let a lookup failure hide or lose a block: keep whatever state we have and try again next tick.
            return confirmedStorage;
        }
    }
}
