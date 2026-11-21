package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Thread hand-off for block entity visual registration.
 *
 * <p>{@code BuildTask} compiles sections on worker threads, but Flywheel's visualization managers are created,
 * used and destroyed on the client thread ({@code VisualizationManagerImpl.reset/resetAll} on a resource reload or a
 * world change). Calling {@code VisualizationHelper.tryAddBlockEntity} from a worker races that teardown: the
 * transaction can be queued into a manager that is being discarded, and then it is silently lost while the vanilla
 * renderer has already been skipped for that section — the block just does not show up.
 *
 * <p>So worker threads only submit the block entity here (a {@link ConcurrentLinkedQueue}, safe by construction) and
 * the add itself happens in {@link #drain()} on the client thread. Both the add and Flywheel's teardown are then
 * serialized by thread affinity, which is the actual synchronization; nothing is masked by catching exceptions.
 *
 * <p>This class only moves work across threads and reports outcomes. Whether the vanilla renderer may be skipped is
 * decided by {@link FlywheelVisualLifecycle}, which is the one place that knows which visuals Flywheel confirmed.
 *
 * <p>Virtual machine errors are deliberately not caught here: an {@link OutOfMemoryError} or
 * {@link StackOverflowError} must reach the client's crash handler instead of being logged and ignored. They are also
 * allowed to escape {@link #drain()}, which is why the drain guard is released in a {@code finally} block.
 */
final class FlywheelVisualRegistration<K> {
    /**
     * How many client ticks a refused entry is retried for. {@link #drain()} is pumped once per client tick
     * ({@code ClientTickEvent.Post}, 20 Hz), so 400 ticks is roughly 20 seconds of wall-clock time. It counts
     * <em>ticks</em>, not frames: the window advances at a fixed rate whether the client renders 140 or 5 frames per
     * second, and it keeps advancing while nothing is drawn (paused game, loading screen, demoted backend), so the entry
     * is retried rather than lost.
     */
    static final int RETRY_DRAINS = 400;

    private final Predicate<K> add;
    private final Predicate<K> stillValid;
    private final Consumer<String> reporter;
    private final Queue<K> submitted = new ConcurrentLinkedQueue<>();
    /** De-duplicates submits: a section rebuild re-submits the same block entity several times per second. */
    private final Set<K> queued = ConcurrentHashMap.newKeySet();
    /** Client-thread bookkeeping: entries whose add failed plus the number of drains (client ticks) they waited. */
    private final Map<K, Integer> awaiting = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean failureReported = new AtomicBoolean();

    FlywheelVisualRegistration(Predicate<K> add, Predicate<K> stillValid, Consumer<String> reporter) {
        this.add = add;
        this.stillValid = stillValid;
        this.reporter = reporter;
    }

    /** Result of one {@link #drain()}: what Flywheel accepted, and what it never accepted. */
    record Outcome<T>(List<T> accepted, List<T> expired) {
        static final Outcome<?> EMPTY = new Outcome<>(List.of(), List.of());
    }

    /** Any thread. */
    void submit(K key) {
        if (key != null && queued.add(key)) {
            submitted.add(key);
        }
    }

    /**
     * Client thread. Performs every queued add plus one retry pass over the entries that could not be added yet.
     *
     * @return the entries Flywheel accepted during this call and the entries it never accepted
     */
    Outcome<K> drain() {
        if (!draining.compareAndSet(false, true)) {
            // A second caller would race the retry bookkeeping; only the client thread may drain anyway.
            return empty();
        }
        List<K> accepted = null;
        List<K> expired = null;
        try {
            K key;
            while ((key = submitted.poll()) != null) {
                queued.remove(key);
                if (!stillValid.test(key)) {
                    // The world unloaded (or the block entity was removed) while the entry sat in the queue: there is
                    // nothing left to visualize, so drop it instead of holding the reference.
                    awaiting.remove(key);
                    continue;
                }
                if (tryAccept(key)) {
                    awaiting.remove(key);
                    if (accepted == null) accepted = new ArrayList<>(4);
                    accepted.add(key);
                } else {
                    awaiting.put(key, 0);
                }
            }
            if (!awaiting.isEmpty()) {
                for (K pending : awaiting.keySet()) {
                    Integer drains = awaiting.get(pending);
                    if (drains == null) {
                        continue;
                    }
                    if (drains == 0) {
                        // Refused earlier in THIS drain: Flywheel's state cannot have changed since, so spend the
                        // counter instead of calling add twice in one tick.
                        awaiting.replace(pending, 1);
                        continue;
                    }
                    if (!stillValid.test(pending)) {
                        awaiting.remove(pending);
                        continue;
                    }
                    if (tryAccept(pending)) {
                        awaiting.remove(pending);
                        if (accepted == null) accepted = new ArrayList<>(4);
                        accepted.add(pending);
                        continue;
                    }
                    int next = drains + 1;
                    if (next > RETRY_DRAINS) {
                        awaiting.remove(pending);
                        if (expired == null) expired = new ArrayList<>(4);
                        expired.add(pending);
                    } else {
                        awaiting.replace(pending, next);
                    }
                }
            }
        } finally {
            draining.set(false);
        }
        if (expired != null) {
            for (K key1 : expired) {
                reporter.accept("Flywheel never accepted a block entity visual for " + key1 + " after "
                        + RETRY_DRAINS + " client ticks (about 20 seconds); the vanilla renderer keeps drawing it");
            }
        }
        return new Outcome<>(accepted == null ? List.of() : accepted, expired == null ? List.of() : expired);
    }

    @SuppressWarnings("unchecked")
    private static <T> Outcome<T> empty() {
        return (Outcome<T>) Outcome.EMPTY;
    }

    /** Client thread. Drops everything: after a teardown nothing may be added to the dead manager. */
    void clear() {
        // Order matters: a worker may submit between the two calls. Clearing the queue first means its `queued` flag
        // is dropped too, so the worst case is a duplicate submit later, never a permanently stuck key.
        submitted.clear();
        queued.clear();
        awaiting.clear();
    }

    /** Diagnostics only, and only meaningful on the client thread. */
    int awaitingCount() {
        return awaiting.size();
    }

    /**
     * One add attempt. A Flywheel-side failure is treated as "not accepted yet" so the retry pass can pick it up,
     * but a {@link VirtualMachineError} is not caught at all — the client must see it, not a warning line.
     */
    private boolean tryAccept(K key) {
        try {
            return add.test(key);
        } catch (RuntimeException | LinkageError e) {
            if (failureReported.compareAndSet(false, true)) {
                reporter.accept("Flywheel rejected a block entity visual with " + describe(e)
                        + "; retrying on later ticks");
            }
            return false;
        }
    }

    /** {@code RuntimeException: message} — the shape used in every report of this package. */
    static String describe(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank()
                ? failure.getClass().getSimpleName()
                : failure.getClass().getSimpleName() + ": " + message;
    }
}
