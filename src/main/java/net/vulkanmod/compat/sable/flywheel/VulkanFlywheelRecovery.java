package net.vulkanmod.compat.sable.flywheel;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Deferred, bounded recovery reload for a demoted backend.
 *
 * <p>{@code Minecraft#execute} runs its task inline whenever the client thread is not already inside a queued
 * task, and Flywheel's render hook is not one: the recovery reload therefore used to start in the middle of a
 * frame, while the level renderer was still alive. This class schedules through {@code Minecraft#tell}, which only
 * enqueues the task; the client drains that queue in {@code Minecraft#runTick} before it ticks and renders, so the
 * reload starts between frames and never inside a render pass.
 *
 * <p>Failures are handled on both paths — the reload call may throw synchronously (pack repository, overlay,
 * shader reload preparation) and the returned future may complete exceptionally (most of the work happens on the
 * resource-reload worker). Both are retried a bounded number of times and then reported, so a demotion can not
 * leave the player in a silently invisible world.
 */
final class VulkanFlywheelRecovery {
    /** Bounded so a permanently broken reload can not spin the client. */
    static final int MAX_ATTEMPTS = 3;
    /** Safety net when the client never reports itself idle; 40 ticks is two seconds in the worst case. */
    private static final int MAX_DEFERRALS = 40;

    private final Consumer<Runnable> scheduler;
    private final Supplier<CompletableFuture<Void>> reload;
    private final BooleanSupplier idle;
    private final Consumer<String> reporter;

    private boolean started;
    private boolean finished;
    private boolean gaveUp;
    private int attempts;
    private int deferrals;
    private String lastFailure;

    /**
     * @param scheduler defers a task to the client thread without running it ({@code Minecraft#tell})
     * @param reload    starts one reload; may throw synchronously and may complete exceptionally
     * @param idle      whether a reload is safe right now (no render pass or resource load in progress)
     * @param reporter  receives the failure message exactly once, after the last attempt
     */
    VulkanFlywheelRecovery(Consumer<Runnable> scheduler,
                           Supplier<CompletableFuture<Void>> reload,
                           BooleanSupplier idle,
                           Consumer<String> reporter) {
        this.scheduler = scheduler;
        this.reload = reload;
        this.idle = idle;
        this.reporter = reporter;
    }

    void start() {
        synchronized (this) {
            if (started || finished) {
                return;
            }
            started = true;
        }
        schedule();
    }

    private void schedule() {
        scheduler.accept(this::attempt);
    }

    void attempt() {
        synchronized (this) {
            if (finished) {
                return;
            }
        }
        if (!idle.getAsBoolean()) {
            boolean giveUp;
            synchronized (this) {
                giveUp = ++deferrals > MAX_DEFERRALS;
            }
            if (giveUp) {
                // Distinct from a failed reload: nothing was ever attempted, so reporting "after N attempts"
                // would misstate the cause.
                giveUp("the client never became idle, so no reload was attempted");
            } else {
                schedule();
            }
            return;
        }
        int attempt;
        synchronized (this) {
            attempt = ++attempts;
        }
        CompletableFuture<Void> future;
        try {
            future = reload.get();
        } catch (RuntimeException e) {
            failed(e, attempt);
            return;
        }
        if (future == null) {
            finish(null);
            return;
        }
        // The reload completes on the resource-reload worker, so this callback must not assume the client thread.
        future.whenComplete((ignored, error) -> {
            if (error != null) {
                failed(error, attempt);
            } else {
                finish(null);
            }
        });
    }

    private void failed(Throwable error, int attempt) {
        var message = describe(error);
        boolean report;
        synchronized (this) {
            if (finished) {
                return;
            }
            lastFailure = message;
            report = attempt >= MAX_ATTEMPTS;
        }
        if (report) {
            giveUp("the reload failed on every attempt");
        } else {
            schedule();
        }
    }

    private void finish(String failure) {
        synchronized (this) {
            if (finished) {
                return;
            }
            finished = true;
            if (failure != null) {
                lastFailure = failure;
                gaveUp = true;
            }
        }
        if (failure != null) {
            reporter.accept(failure);
        }
    }

    /**
     * Reports the state that actually caused the give-up — attempts made, ticks deferred and the last error —
     * so the log can distinguish an exhausted retry budget from a client that was never idle.
     */
    private void giveUp(String cause) {
        int attempts;
        int deferrals;
        String failure;
        synchronized (this) {
            if (finished) {
                return;
            }
            finished = true;
            gaveUp = true;
            attempts = this.attempts;
            deferrals = this.deferrals;
            failure = lastFailure;
        }
        var state = new StringBuilder(cause);
        state.append(": reload attempts ").append(attempts)
                .append(", deferred ticks ").append(deferrals);
        if (failure != null) {
            state.append(", last failure ").append(failure);
        }
        reporter.accept(state.toString());
    }

    private static String describe(Throwable error) {
        var message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    synchronized boolean finished() {
        return finished;
    }

    /** {@code true} when the recovery gave up after reporting; the backend stays demoted. */
    synchronized boolean exhausted() {
        return gaveUp;
    }

    synchronized int attempts() {
        return attempts;
    }

    synchronized String lastFailure() {
        return lastFailure;
    }
}
