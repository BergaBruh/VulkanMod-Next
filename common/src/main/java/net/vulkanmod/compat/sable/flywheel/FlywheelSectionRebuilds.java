package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Queue of sections that must be recompiled because a block entity lost or gained a Flywheel visual.
 *
 * <p>A rebuild is what actually drops the vanilla renderer from a section (after a confirmation) or brings it back
 * (after a release). It is therefore not a hint that may be dropped: for a confirmed block entity the section no longer
 * contains a vanilla renderer, so a rebuild that never happens leaves an invisible block. This class keeps the requests
 * until they are delivered, retries a failing delivery on later ticks, and only then gives up — with a report that says
 * what actually happens to the blocks instead of promising a recovery that did not occur.
 *
 * <p>Client thread only. Section coordinates are only meaningful inside a level, so every request carries the level it
 * belongs to: a request for a world that is gone is dropped (that world's sections will be rebuilt by its own teardown)
 * and never replayed into the next world.
 */
final class FlywheelSectionRebuilds {
    /**
     * Ticks a single section request is retried before it is given up on. A rebuild request is bookkeeping and normally
     * cannot fail; a persistent failure means the renderer is in a state we cannot fix from here, and retrying forever
     * would cost a wasted call every tick for the rest of the session.
     */
    static final int MAX_ATTEMPTS = 60;

    /** Client thread: packed {@code SectionPos} → number of failed deliveries so far. */
    private final Map<Long, Integer> pending = new LinkedHashMap<>();
    private final Consumer<String> reporter;
    /** The level the queued sections belong to; {@code null} when the queue is empty. */
    private Object level;
    private final AtomicBoolean failureReported = new AtomicBoolean();

    FlywheelSectionRebuilds(Consumer<String> reporter) {
        this.reporter = reporter;
    }

    /** Queues one section. Safe to call repeatedly; a section is only queued once. */
    void request(Object requestLevel, long packedSection) {
        if (requestLevel == null) return;
        if (level != null && level != requestLevel) {
            // Coordinates of another world: meaningless here, and its own teardown rebuilds its sections.
            pending.clear();
        }
        level = requestLevel;
        pending.putIfAbsent(packedSection, 0);
    }

    /**
     * Delivers the queued sections through {@code apply}. Requests the renderer refuses are kept and retried on the next
     * tick, up to {@link #MAX_ATTEMPTS}; a section that exhausts them is dropped and reported once, because from then on
     * the only honest statement is that those blocks may stay invisible until the next reload.
     *
     * @param currentLevel the level being rendered, used to drop requests that belong to a world that is gone
     * @return the number of sections that were delivered
     */
    int flush(Object currentLevel, Consumer<Long> apply) {
        if (pending.isEmpty()) {
            level = null;
            return 0;
        }
        if (currentLevel == null || currentLevel != level) {
            // The world these sections belong to is gone: its sections are rebuilt by the world teardown, and replaying
            // the coordinates into the new world would dirty unrelated sections.
            pending.clear();
            level = null;
            return 0;
        }
        int delivered = 0;
        List<Long> abandoned = null;
        for (Iterator<Map.Entry<Long, Integer>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Integer> entry = it.next();
            try {
                apply.accept(entry.getKey());
                it.remove();
                delivered++;
            } catch (RuntimeException | LinkageError e) {
                int attempts = entry.getValue() + 1;
                if (attempts >= MAX_ATTEMPTS) {
                    if (abandoned == null) abandoned = new ArrayList<>(2);
                    abandoned.add(entry.getKey());
                    it.remove();
                } else {
                    entry.setValue(attempts);
                }
            }
        }
        if (pending.isEmpty()) level = null;
        if (abandoned != null && failureReported.compareAndSet(false, true)) {
            reporter.accept("VulkanMod could not rebuild " + abandoned.size() + " section(s) for Flywheel block entity"
                    + " visuals after " + MAX_ATTEMPTS + " attempts; block entities in them may stay invisible until the"
                    + " next resource reload or world change");
        }
        return delivered;
    }

    /** Diagnostics and tests. */
    int pendingCount() {
        return pending.size();
    }

    /** Drops everything: used when the visuals are handed back and the queue must not outlive the engine. */
    void clear() {
        pending.clear();
        level = null;
    }
}
