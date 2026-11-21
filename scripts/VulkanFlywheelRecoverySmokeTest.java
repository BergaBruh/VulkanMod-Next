package net.vulkanmod.compat.sable.flywheel;

import java.util.ArrayDeque;
import java.util.ArrayList;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Runnable check for the deferred recovery contract of {@link VulkanFlywheelRecovery}.
 *
 * <p>It drives the state machine with a fake scheduler (a queue that the test drains by hand) so the assertions are
 * about ordering and bounds, not about wall-clock timing: nothing may run before the scheduler runs it, failures are
 * retried at most {@link VulkanFlywheelRecovery#MAX_ATTEMPTS} times, the failure is reported exactly once, and a
 * success stops the chain immediately.
 */
public final class VulkanFlywheelRecoverySmokeTest {
    private static int checks;

    public static void main(String[] args) {
        synchronousFailureIsRetriedAndReported();
        asynchronousFailureIsRetriedAndReported();
        successStopsImmediately();
        secondAttemptSucceeds();
        busyClientDefersInsteadOfReloadingInline();
        busyClientGivesUpEventually();
        System.out.println("RECOVERY_OK " + checks);
    }

    /** The reload call throws on the client thread — the pack repository/overlay path. */
    private static void synchronousFailureIsRetriedAndReported() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("synthetic reload failure");
        }, () -> true, reported::add);

        recovery.start();
        check(scheduler.size() == 1, "start() must schedule exactly one deferred attempt");
        check(calls.get() == 0, "nothing may run until the scheduler runs it (deferral, not inline)");
        scheduler.drain();

        check(calls.get() == VulkanFlywheelRecovery.MAX_ATTEMPTS,
                "sync failure must be attempted exactly MAX_ATTEMPTS times, was " + calls.get());
        check(recovery.attempts() == VulkanFlywheelRecovery.MAX_ATTEMPTS, "attempt counter must match");
        check(recovery.exhausted(), "giving up must be visible as exhausted()");
        check(reported.size() == 1, "failure must be reported exactly once, was " + reported.size());
        check(reported.get(0).contains("synthetic reload failure"), "report must carry the cause: " + reported);
        check(reported.get(0).contains("reload attempts 3"),
                "report must state the real attempt count, not a hardcoded one: " + reported);
        check(reported.get(0).contains("deferred ticks 0"),
                "report must state how many ticks were deferred: " + reported);
        check(scheduler.size() == 0, "no retry may stay queued after giving up");
    }

    /** The future completes exceptionally — the resource-reload worker path. */
    private static void asynchronousFailureIsRetriedAndReported() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("async reload failure"));
        }, () -> true, reported::add);

        recovery.start();
        scheduler.drain();

        check(calls.get() == VulkanFlywheelRecovery.MAX_ATTEMPTS, "async failure must also be bounded");
        check(recovery.exhausted(), "async failure must end exhausted");
        check(reported.size() == 1 && reported.get(0).contains("async reload failure"),
                "async failure must be reported once with its cause: " + reported);
    }

    private static void successStopsImmediately() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, () -> true, reported::add);

        recovery.start();
        scheduler.drain();

        check(calls.get() == 1, "a successful reload must run exactly once, was " + calls.get());
        check(recovery.finished() && !recovery.exhausted(), "success must finish without reporting");
        check(reported.isEmpty(), "success must not report anything");
        check(scheduler.size() == 0, "success must not schedule a retry");
    }

    private static void secondAttemptSucceeds() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("first attempt fails");
            }
            return CompletableFuture.completedFuture(null);
        }, () -> true, reported::add);

        recovery.start();
        scheduler.drain();

        check(calls.get() == 2, "retry must run a second time");
        check(recovery.finished() && !recovery.exhausted(), "second attempt success must finish cleanly");
        check(reported.isEmpty(), "a recovered reload must not be reported as a failure");
    }

    /** The client must never be reloaded while a render pass is open; the attempt is re-queued instead. */
    private static void busyClientDefersInsteadOfReloadingInline() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var idle = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, () -> idle.get() > 0, reported::add);

        recovery.start();
        scheduler.runOne();
        check(calls.get() == 0, "a busy client must not be reloaded");
        check(recovery.attempts() == 0, "a deferral is not an attempt");

        idle.set(1);
        scheduler.runOne();
        check(calls.get() == 1, "once idle the reload runs");
        check(recovery.finished() && !recovery.exhausted(), "deferred reload still finishes cleanly");
    }

    /** A client that is busy forever must be given up on, not reloaded anyway and not spin forever. */
    private static void busyClientGivesUpEventually() {
        var scheduler = new QueueScheduler();
        var reported = new ArrayList<String>();
        var calls = new AtomicInteger();
        var recovery = recovery(scheduler, () -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }, () -> false, reported::add);

        recovery.start();
        for (int tick = 0; tick < 200 && scheduler.size() > 0; tick++) {
            scheduler.runOne();
        }

        check(calls.get() == 0, "a never-idle client must never be reloaded");
        check(recovery.exhausted(), "a never-idle client must end exhausted");
        check(reported.size() == 1 && reported.get(0).contains("never became idle"),
                "the give-up must be reported with its reason: " + reported);
        check(reported.get(0).contains("no reload was attempted"),
                "a never-idle give-up must not claim a reload was attempted: " + reported);
        check(reported.get(0).contains("reload attempts 0"),
                "a never-idle give-up must report zero attempts: " + reported);
    }

    private static VulkanFlywheelRecovery recovery(QueueScheduler scheduler,
                                                   Supplier<CompletableFuture<Void>> reload,
                                                   java.util.function.BooleanSupplier idle,
                                                   java.util.function.Consumer<String> reporter) {
        return new VulkanFlywheelRecovery(scheduler, reload, idle, reporter);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        checks++;
    }

    private static final class QueueScheduler implements java.util.function.Consumer<Runnable> {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void accept(Runnable task) {
            tasks.add(task);
        }

        int size() {
            return tasks.size();
        }

        /** Runs exactly one queued task, i.e. one client tick's worth of deferred work. */
        void runOne() {
            var task = tasks.poll();
            if (task != null) {
                task.run();
            }
        }

        void drain() {
            Runnable task;
            int guard = 0;
            while ((task = tasks.poll()) != null) {
                task.run();
                if (++guard > 1000) {
                    throw new AssertionError("scheduler did not settle");
                }
            }
        }
    }

    private VulkanFlywheelRecoverySmokeTest() {
    }
}
