package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone smoke test for {@link FlywheelSectionRebuilds}, the queue that carries section rebuilds after a block
 * entity gained or lost its Flywheel visual.
 *
 * <p>The queue is what makes "the vanilla renderer comes back" true rather than aspirational: a confirmed block entity's
 * section no longer contains a vanilla renderer, so a rebuild that is dropped or given up on silently leaves an invisible
 * block. Therefore the contract under test is delivery, not best effort:
 *
 * <ol>
 *   <li>every queued section is delivered exactly once and leaves the queue afterwards;</li>
 *   <li>a refused delivery is kept and retried on the next flush, and a later success clears it;</li>
 *   <li>a delivery that never succeeds is dropped only after {@link FlywheelSectionRebuilds#MAX_ATTEMPTS} attempts, with
 *       exactly one report that says the blocks may stay invisible;</li>
 *   <li>requests that belong to a world that is gone are dropped without being applied to the current world;</li>
 *   <li>duplicate requests for one section collapse into a single delivery;</li>
 *   <li>a failure for one section does not block the delivery of the others.</li>
 * </ol>
 *
 * <p>No Minecraft, no Vulkan, no Flywheel: the queue takes a level handle and a delivery callback. Run with
 * {@code java -ea}.
 */
public final class VulkanFlywheelRebuildQueueSmokeTest {
    private static int checks;

    public static void main(String[] args) {
        deliversEachQueuedSectionOnce();
        refusedDeliveryIsRetriedUntilItSucceeds();
        persistentFailureIsAbandonedWithOneReport();
        requestsForAnotherWorldAreDropped();
        duplicateRequestsCollapse();
        oneFailingSectionDoesNotBlockTheOthers();
        clearDropsEverything();
        System.out.println("REBUILD_QUEUE_OK " + checks);
    }

    private static void deliversEachQueuedSectionOnce() {
        List<String> reports = new ArrayList<>();
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reports::add);
        Object level = new Object();
        queue.request(level, 1L);
        queue.request(level, 2L);
        check(queue.pendingCount() == 2, "both sections must be queued");

        List<Long> delivered = new ArrayList<>();
        int flushed = queue.flush(level, delivered::add);
        check(flushed == 2, "both sections must be delivered, got " + flushed);
        check(delivered.contains(1L) && delivered.contains(2L), "each section must be delivered, got " + delivered);
        check(queue.pendingCount() == 0, "a delivered section must leave the queue");
        check(reports.isEmpty(), "a successful delivery must not report anything, got " + reports);
    }

    private static void refusedDeliveryIsRetriedUntilItSucceeds() {
        List<String> reports = new ArrayList<>();
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reports::add);
        Object level = new Object();
        queue.request(level, 7L);

        AtomicInteger attempts = new AtomicInteger();
        java.util.function.Consumer<Long> flaky = packed -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("synthetic renderer rejection");
            }
        };
        check(queue.flush(level, flaky) == 0, "a refused delivery must not count as delivered");
        check(queue.pendingCount() == 1, "a refused delivery must keep the request for the next tick");
        check(queue.flush(level, flaky) == 0, "the second attempt may still fail");
        check(queue.pendingCount() == 1, "the request must survive a second failure");
        check(queue.flush(level, flaky) == 1, "the third attempt must deliver");
        check(queue.pendingCount() == 0, "the delivered request must leave the queue");
        check(reports.isEmpty(), "a recovered failure must not report, got " + reports);
    }

    private static void persistentFailureIsAbandonedWithOneReport() {
        List<String> reports = new ArrayList<>();
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reports::add);
        Object level = new Object();
        queue.request(level, 9L);

        java.util.function.Consumer<Long> refusing = packed -> {
            throw new IllegalStateException("synthetic renderer rejection");
        };
        for (int i = 0; i < FlywheelSectionRebuilds.MAX_ATTEMPTS; i++) {
            check(queue.flush(level, refusing) == 0, "a refused delivery must never count as delivered");
        }
        check(queue.pendingCount() == 0,
                "the request must be abandoned after " + FlywheelSectionRebuilds.MAX_ATTEMPTS + " attempts");
        check(reports.size() == 1, "the abandonment must be reported once, got " + reports);
        check(reports.get(0).contains("may stay invisible"),
                "the report must state the real consequence, got " + reports.get(0));
    }

    private static void requestsForAnotherWorldAreDropped() {
        List<String> reports = new ArrayList<>();
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reports::add);
        Object oldWorld = new Object();
        Object newWorld = new Object();
        queue.request(oldWorld, 11L);

        List<Long> delivered = new ArrayList<>();
        check(queue.flush(newWorld, delivered::add) == 0, "sections of a gone world must not be rebuilt here");
        check(delivered.isEmpty(), "no section of the old world may reach the new world, got " + delivered);
        check(queue.pendingCount() == 0, "the old world's requests must be dropped");
        check(reports.isEmpty(), "dropping a gone world's section is not a failure, got " + reports);

        // A request queued for the new world after the switch is delivered normally.
        queue.request(newWorld, 12L);
        check(queue.flush(newWorld, delivered::add) == 1, "a request of the current world must be delivered");
        check(delivered.equals(List.of(12L)), "only the current world's section may be delivered, got " + delivered);
    }

    private static void duplicateRequestsCollapse() {
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reason -> { });
        Object level = new Object();
        queue.request(level, 5L);
        queue.request(level, 5L);
        queue.request(level, 5L);
        check(queue.pendingCount() == 1, "duplicate requests must collapse, got " + queue.pendingCount());

        AtomicInteger deliveries = new AtomicInteger();
        check(queue.flush(level, packed -> deliveries.incrementAndGet()) == 1, "one delivery for the section");
        check(deliveries.get() == 1, "the section must be rebuilt once, got " + deliveries.get());
    }

    private static void oneFailingSectionDoesNotBlockTheOthers() {
        List<String> reports = new ArrayList<>();
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reports::add);
        Object level = new Object();
        queue.request(level, 100L);
        queue.request(level, 200L);
        queue.request(level, 300L);

        List<Long> delivered = new ArrayList<>();
        int flushed = queue.flush(level, packed -> {
            if (packed == 200L) {
                throw new IllegalStateException("synthetic rejection for one section");
            }
            delivered.add(packed);
        });
        check(flushed == 2, "the two healthy sections must be delivered, got " + flushed);
        check(!delivered.contains(200L), "the failing section must not be reported as delivered");
        check(queue.pendingCount() == 1, "only the failing section stays queued");
    }

    private static void clearDropsEverything() {
        FlywheelSectionRebuilds queue = new FlywheelSectionRebuilds(reason -> { });
        Object level = new Object();
        queue.request(level, 1L);
        queue.clear();
        check(queue.pendingCount() == 0, "clear must empty the queue");
        check(queue.flush(level, packed -> {
            throw new AssertionError("nothing may be delivered after clear");
        }) == 0, "an empty queue delivers nothing");
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
