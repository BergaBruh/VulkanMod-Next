package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks the block entity registration contract that keeps Flywheel visuals from making blocks disappear.
 *
 * <p>The invariants under test are the ones the reviews asked for: vanilla rendering is skipped only after Flywheel has
 * really created a visual (an accepted registration is not enough), a confirmation is always reversible by a section
 * rebuild, refusals and missing visuals never hide a block and are reported once, entries of an unloaded world are
 * dropped, a replaced visual storage releases every confirmation, and the thread hand-off really moves every add onto
 * the draining thread.
 */
public final class VulkanFlywheelVisualRegistrationSmokeTest {
    public static void main(String[] args) {
        int checks = 0;
        checks += queuedAddsRunOnTheDrainingThreadOnly();
        checks += vanillaIsSkippedOnlyAfterTheVisualExists();
        checks += acceptedButMissingVisualNeverSkipsAndExpiresOnce();
        checks += visualAppearingLaterConfirmsOnce();
        checks += resetHandsVanillaBack();
        checks += refusedEntryKeepsVanillaAndExpiresOnce();
        checks += refusedEntryIsRetriedUntilAccepted();
        checks += staleWorldEntryIsDropped();
        checks += duplicateSubmitsCollapseIntoOneAdd();
        checks += virtualMachineErrorsPropagateAndReleaseTheGuard();
        checks += clearDropsQueuedEntries();
        checks += replacedStorageReleasesConfirmations();
        checks += reentrantTickIsIgnored();
        System.out.println("VISUAL_REGISTRATION_OK " + checks);
    }

    // ---------------------------------------------------------------- tests

    private static int queuedAddsRunOnTheDrainingThreadOnly() {
        Harness harness = new Harness();
        int workers = 8;
        int perWorker = 250;
        Set<Object> keys = Collections.newSetFromMap(new ConcurrentHashMap<>());
        for (int i = 0; i < workers * perWorker; i++) {
            keys.add(new Key("worker-" + i));
        }
        List<Object> list = new ArrayList<>(keys);
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            int from = w * perWorker;
            int to = from + perWorker;
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                for (int i = from; i < to; i++) {
                    harness.lifecycle.submit(list.get(i));
                }
            }, "worker-" + w);
            threads.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : threads) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        int expected = workers * perWorker;
        int ticks = 0;
        while (harness.confirmedCount() < expected && ticks < 20) {
            harness.lifecycle.tick();
            ticks++;
        }
        assertTrue(harness.accepted.size() == expected,
                "every submitted key must be added exactly once, got " + harness.accepted.size());
        assertTrue(harness.offThreadAdds.get() == 0, "add must only run on the draining thread");
        assertTrue(harness.confirmedCount() == expected,
                "every visual must be confirmed once it exists, got " + harness.confirmedCount());
        assertTrue(harness.rebuilds().size() == expected,
                "each confirmation must queue exactly one rebuild, got " + harness.rebuilds().size());
        assertTrue(ticks > 0, "draining must make progress");
        return 1;
    }

    private static int vanillaIsSkippedOnlyAfterTheVisualExists() {
        Harness harness = new Harness();
        Object key = new Key("shaft");
        harness.lifecycle.submit(key);
        harness.lifecycle.tick();
        assertTrue(harness.accepted.size() == 1, "the add must have happened");
        assertTrue(!harness.lifecycle.shouldSkipVanilla(key),
                "an accepted registration alone must not skip the vanilla renderer");
        assertTrue(harness.rebuilds().isEmpty(), "no rebuild before the visual exists");
        harness.lifecycle.tick();
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "a created visual must allow skipping vanilla");
        return 1;
    }

    private static int acceptedButMissingVisualNeverSkipsAndExpiresOnce() {
        Harness harness = new Harness().withoutVisuals();
        Object key = new Key("ghost");
        harness.lifecycle.submit(key);
        for (int i = 0; i <= FlywheelVisualLifecycle.CONFIRM_TICKS + 1; i++) {
            harness.lifecycle.tick();
            assertTrue(!harness.lifecycle.shouldSkipVanilla(key),
                    "a visual that was never created must never hide the vanilla renderer (tick " + i + ")");
        }
        assertTrue(harness.accepted.size() == 1, "the add itself was accepted");
        assertTrue(harness.confirmedCount() == 0, "nothing may be confirmed without a visual");
        assertTrue(harness.lifecycle.pendingConfirmCount() == 0, "the pending entry must be dropped");
        assertTrue(harness.rebuilds().isEmpty(), "nothing was skipped, so nothing has to be rebuilt");
        assertTrue(harness.countReports("created none") == 1,
                "the missing visual must be reported exactly once, got " + harness.reports());
        return 1;
    }

    private static int visualAppearingLaterConfirmsOnce() {
        Harness harness = new Harness().visualsAfter(3);
        Object key = new Key("late");
        harness.lifecycle.submit(key);
        int ticks = 0;
        while (!harness.lifecycle.shouldSkipVanilla(key) && ticks < 10) {
            harness.lifecycle.tick();
            ticks++;
        }
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "the visual must be confirmed once it appears");
        assertTrue(ticks >= 3, "confirmation must not happen before the visual exists, took " + ticks + " ticks");
        assertTrue(harness.rebuilds().size() == 1, "exactly one rebuild per confirmation, got " + harness.rebuilds());
        for (int i = 0; i < 3; i++) {
            harness.lifecycle.tick();
        }
        assertTrue(harness.rebuilds().size() == 1, "later ticks must not rebuild again");
        assertTrue(harness.confirmedCount() == 1, "the confirmation must be stable");
        return 1;
    }

    private static int resetHandsVanillaBack() {
        Harness harness = new Harness();
        Object key = new Key("wheel");
        harness.lifecycle.submit(key);
        harness.lifecycle.tick();
        harness.lifecycle.tick();
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "confirmed before the reset");
        int rebuildsBefore = harness.rebuilds().size();
        harness.lifecycle.reset();
        assertTrue(!harness.lifecycle.shouldSkipVanilla(key), "after reset the vanilla renderer must draw it");
        assertTrue(harness.confirmedCount() == 0, "reset must drop every confirmation");
        assertTrue(harness.rebuilds().size() == rebuildsBefore + 1, "reset must queue a rebuild for a confirmed key");
        return 1;
    }

    private static int refusedEntryKeepsVanillaAndExpiresOnce() {
        Harness harness = new Harness().refusing();
        Object key = new Key("refused");
        harness.lifecycle.submit(key);
        for (int i = 0; i <= FlywheelVisualRegistration.RETRY_DRAINS + 2; i++) {
            harness.lifecycle.tick();
        }
        assertTrue(!harness.lifecycle.shouldSkipVanilla(key), "a refused entry must never skip vanilla");
        assertTrue(harness.countReports("never accepted") == 1,
                "the expiry must be reported exactly once, got " + harness.reports());
        assertTrue(harness.rebuilds().isEmpty(), "nothing was skipped, so nothing has to be rebuilt");
        return 1;
    }

    private static int refusedEntryIsRetriedUntilAccepted() {
        Harness harness = new Harness().refusingFirst(5);
        Object key = new Key("retry");
        harness.lifecycle.submit(key);
        harness.lifecycle.tick();
        assertTrue(harness.accepted.isEmpty(), "the first attempt is refused");
        for (int i = 0; i < 10; i++) {
            harness.lifecycle.tick();
        }
        assertTrue(harness.accepted.size() == 1, "the entry must be retried until accepted");
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "once accepted and observed, vanilla may be skipped");
        return 1;
    }

    private static int staleWorldEntryIsDropped() {
        Harness harness = new Harness();
        Object key = new Key("old-world");
        harness.lifecycle.submit(key);
        harness.current = false;
        harness.lifecycle.tick();
        harness.lifecycle.tick();
        assertTrue(harness.accepted.isEmpty(), "a block entity of an unloaded world must not be added");
        assertTrue(harness.rebuilds().isEmpty(), "and it must not cause a rebuild");
        assertTrue(harness.lifecycle.awaitingCount() == 0, "the entry must be dropped, not retained");
        return 1;
    }

    private static int duplicateSubmitsCollapseIntoOneAdd() {
        Harness harness = new Harness();
        Object key = new Key("dup");
        for (int i = 0; i < 10; i++) {
            harness.lifecycle.submit(key);
        }
        harness.lifecycle.tick();
        harness.lifecycle.tick();
        assertTrue(harness.accepted.size() == 1, "duplicates must collapse into one add, got " + harness.accepted.size());
        return 1;
    }

    private static int virtualMachineErrorsPropagateAndReleaseTheGuard() {
        Harness harness = new Harness().throwingOnce();
        Object key = new Key("oom");
        harness.lifecycle.submit(key);
        boolean thrown = false;
        try {
            harness.lifecycle.tick();
        } catch (OutOfMemoryError e) {
            thrown = true;
        }
        assertTrue(thrown, "a VirtualMachineError must reach the caller, not be logged and ignored");
        // The process would be dying, but the guard must not stay latched: a fresh submit has to drain again.
        Object later = new Key("later");
        harness.lifecycle.submit(later);
        int ticks = 0;
        while (harness.confirmedCount() == 0 && ticks < 10) {
            harness.lifecycle.tick();
            ticks++;
        }
        assertTrue(harness.confirmedCount() == 1, "the drain guard must be released after the error");
        return 1;
    }

    private static int clearDropsQueuedEntries() {
        Harness harness = new Harness();
        Object queued = new Key("queued");
        harness.lifecycle.submit(queued);
        harness.lifecycle.reset();
        harness.lifecycle.tick();
        assertTrue(harness.accepted.isEmpty(), "reset must drop the queue: nothing may be added to a dead manager");
        assertTrue(harness.lifecycle.awaitingCount() == 0, "and nothing may stay pending");
        return 1;
    }

    private static int replacedStorageReleasesConfirmations() {
        Harness harness = new Harness();
        Object key = new Key("tank");
        harness.lifecycle.submit(key);
        harness.lifecycle.tick();
        harness.lifecycle.tick();
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "confirmed against the current storage");
        int rebuildsBefore = harness.rebuilds().size();
        harness.replaceStorage();
        harness.lifecycle.tick();
        assertTrue(!harness.lifecycle.shouldSkipVanilla(key),
                "a replaced visual storage must release the confirmation, or the block could stay hidden");
        assertTrue(harness.confirmedCount() == 0, "no confirmation may outlive its storage");
        assertTrue(harness.rebuilds().size() == rebuildsBefore + 1, "the released block entity must be rebuilt");
        assertTrue(harness.countReports("replaced its visual storage") == 1,
                "the release must be explained once, got " + harness.reports());
        return 1;
    }

    private static int reentrantTickIsIgnored() {
        Harness harness = new Harness();
        harness.reentrant = true;
        Object key = new Key("reentrant");
        harness.lifecycle.submit(key);
        harness.lifecycle.tick();
        harness.lifecycle.tick();
        assertTrue(harness.reentrantTicks == 1, "the re-entrant call must be refused, got " + harness.reentrantTicks);
        assertTrue(harness.lifecycle.shouldSkipVanilla(key), "the outer tick still has to finish its work");
        return 1;
    }

    // ---------------------------------------------------------------- harness

    private static final class Harness {
        final FlywheelVisualLifecycle<Object> lifecycle;
        final List<Object> accepted = Collections.synchronizedList(new ArrayList<>());
        final List<Object> rebuilds = Collections.synchronizedList(new ArrayList<>());
        final List<String> reports = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger offThreadAdds = new AtomicInteger();
        volatile boolean current = true;
        /** Extra observation ticks that must pass before the visual shows up. */
        int visualDelay;
        int reentrantTicks;
        boolean reentrant;
        private Object storage = new Object();
        private int refusalsLeft;
        private boolean refuseForever;
        private boolean throwOnce;

        Harness() {
            lifecycle = new FlywheelVisualLifecycle<>(this::add, key -> current, (ignoredStorage, key) -> visualExists(key),
                    () -> storage,
                    rebuilds::add, reason -> reports.add(reason));
        }

        Harness refusing() {
            refuseForever = true;
            return this;
        }

        Harness refusingFirst(int count) {
            refusalsLeft = count;
            return this;
        }

        Harness throwingOnce() {
            throwOnce = true;
            return this;
        }

        Harness withoutVisuals() {
            withoutVisuals = true;
            return this;
        }

        Harness visualsAfter(int ticks) {
            visualDelay = ticks;
            return this;
        }

        void replaceStorage() {
            storage = new Object();
            // A replaced storage starts empty: the visuals behind the confirmed keys are gone.
            ages.clear();
        }

        List<Object> rebuilds() {
            return List.copyOf(rebuilds);
        }

        List<String> reports() {
            return List.copyOf(reports);
        }

        int confirmedCount() {
            return lifecycle.confirmedCount();
        }

        int countReports(String needle) {
            int count = 0;
            for (String report : List.copyOf(reports)) {
                if (report.contains(needle)) count++;
            }
            return count;
        }

        private boolean add(Object key) {
            String thread = Thread.currentThread().getName();
            if (!"main".equals(thread)) {
                offThreadAdds.incrementAndGet();
            }
            if (throwOnce) {
                throwOnce = false;
                throw new OutOfMemoryError("synthetic");
            }
            if (refuseForever) {
                return false;
            }
            if (refusalsLeft > 0) {
                refusalsLeft--;
                return false;
            }
            accepted.add(key);
            // Flywheel creates the visual on a later tick; `withoutVisuals` models a factory that creates nothing.
            if (!withoutVisuals) {
                ages.put(key, 0);
            }
            return true;
        }

        /** Age of a visual in observation ticks; absent means "no visual was ever created for this key". */
        private final java.util.Map<Object, Integer> ages = new ConcurrentHashMap<>();
        private boolean withoutVisuals;

        private boolean visualExists(Object key) {
            if (reentrant) {
                reentrant = false;
                reentrantTicks++;
                lifecycle.tick();
            }
            Integer age = ages.get(key);
            if (age == null) return false;
            ages.put(key, age + 1);
            return age > visualDelay;
        }
    }

    private record Key(String name) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
