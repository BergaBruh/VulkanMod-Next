package net.vulkanmod.compat;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

public final class EarlyWindowCompatSmokeTest {
    public interface FakeEarlyWindowProvider {
        String name();
        String getGLVersion();
        void periodicTick();
        boolean positionWindow(Optional<Object> monitor, IntConsumer w, IntConsumer h, IntConsumer x, IntConsumer y);
        <T> Supplier<T> loadingOverlay(Supplier<?> mc, Supplier<?> ri, Consumer<Optional<Throwable>> ex, boolean fade);
        void crash(String msg);
        void close();
    }

    private static int checks;

    public static void main(String[] args) throws Exception {
        AtomicInteger pollCount = new AtomicInteger();
        AtomicInteger earlyTickCount = new AtomicInteger();
        AtomicInteger showCount = new AtomicInteger();
        AtomicLong shownHandle = new AtomicLong();

        Runnable previousPoller = EarlyWindowCompat.eventPoller;
        Runnable previousEarlyTicker = EarlyWindowCompat.deferredEarlyWindowTicker;
        var previousShower = EarlyWindowCompat.windowShower;
        try {
            EarlyWindowCompat.clearWindow();
            EarlyWindowCompat.eventPoller = pollCount::incrementAndGet;
            EarlyWindowCompat.deferredEarlyWindowTicker = earlyTickCount::incrementAndGet;
            EarlyWindowCompat.windowShower = handle -> {
                showCount.incrementAndGet();
                shownHandle.set(handle);
            };

            // No window registered: polling and showing are no-ops.
            EarlyWindowCompat.pollEventsOnWindowThread();
            EarlyWindowCompat.showDeferredWindow();
            check(pollCount.get() == 0, "poll ignored before window registration");
            check(earlyTickCount.get() == 0, "early tick ignored before registration");
            check(showCount.get() == 0, "show ignored before window registration");
            check(!EarlyWindowCompat.isOnWindowThread(), "not on window thread before registration");

            // Register deferred window on main/window thread (e.g. Fabric / earlyWindowControl=false).
            EarlyWindowCompat.registerWindow(42L, true);
            check(EarlyWindowCompat.isOnWindowThread(), "on window thread after registration");
            check(EarlyWindowCompat.hasDeferredShowWindow(42L), "deferred window tracked");
            check(!EarlyWindowCompat.hasDeferredShowWindow(99L), "unrelated handle not deferred");

            // registerWindowIfAbsent preserves existing handle and deferred flag.
            EarlyWindowCompat.registerWindowIfAbsent(99L, false);
            check(EarlyWindowCompat.hasDeferredShowWindow(42L), "registerWindowIfAbsent keeps existing handle");

            // Handoff bounds round-trip once and clear.
            EarlyWindowCompat.recordHandoffBounds(120, 80, 1280, 720, false);
            int[] captured = new int[4];
            boolean applied = EarlyWindowCompat.applyHandoffBounds(
                    w -> captured[0] = w,
                    h -> captured[1] = h,
                    x -> captured[2] = x,
                    y -> captured[3] = y
            );
            check(applied, "handoff bounds applied");
            check(captured[0] == 1280 && captured[1] == 720 && captured[2] == 120 && captured[3] == 80,
                    "handoff bounds values match");
            check(!EarlyWindowCompat.applyHandoffBounds(null, null, null, null),
                    "handoff bounds consumed after first apply");

            // Polling on window thread succeeds.
            EarlyWindowCompat.pollEventsOnWindowThread();
            check(pollCount.get() == 1, "poll runs on window thread");

            // Polling via no-op FML provider periodicTick delegates to window-thread poller.
            FakeEarlyWindowProvider provider = (FakeEarlyWindowProvider) EarlyWindowCompat.createNoOpProvider(FakeEarlyWindowProvider.class);
            check("vulkanmod_noop_earlywindow".equals(provider.name()), "no-op provider name preserved");
            provider.periodicTick();
            check(pollCount.get() == 2, "no-op provider periodicTick polls events");

            // Deferred native early-window handoff routes ticks to native DisplayWindow ticker only on window thread.
            EarlyWindowCompat.beginDeferredEarlyWindowHandoff(77L, 0L, null);
            check(!EarlyWindowCompat.isDeferredEarlyWindowActive(), "zero early handle does not activate deferred early window");
            // Simulate active deferred early window without real native handles by calling tick with null caps (no GLFW calls).
            EarlyWindowCompat.beginDeferredEarlyWindowHandoff(77L, 123L, null);
            check(EarlyWindowCompat.isDeferredEarlyWindowActive(), "deferred early window active");
            check(EarlyWindowCompat.hasDeferredShowWindow(77L), "vulkan window stays deferred during native early display");

            // Background worker thread must not tick or complete deferred early window.
            Thread worker = new Thread(() -> {
                EarlyWindowCompat.tickDeferredEarlyWindow();
                EarlyWindowCompat.pollEventsOnWindowThread();
                EarlyWindowCompat.showDeferredWindow();
            }, "early-window-worker-test");
            worker.start();
            worker.join();
            check(earlyTickCount.get() == 0, "worker thread cannot tick deferred early window");
            check(showCount.get() == 0, "worker thread cannot show deferred window");

            // Window thread ticks deferred native early display and completes handoff cleanly.
            EarlyWindowCompat.pollEventsOnWindowThread();
            check(earlyTickCount.get() == 1, "window thread routes pollEvents to deferred early display ticker");

            // Deferred provider proxy intercepts periodicTick, loadingOverlay, positionWindow, crash, and close.
            AtomicInteger realOverlayCalls = new AtomicInteger();
            AtomicInteger realCloseCalls = new AtomicInteger();
            AtomicReference<String> crashMessage = new AtomicReference<>();
            FakeEarlyWindowProvider realProvider = new FakeEarlyWindowProvider() {
                @Override public String name() { return "fmlearlywindow"; }
                @Override public String getGLVersion() { return "4.6"; }
                @Override public void periodicTick() { earlyTickCount.incrementAndGet(); }
                @Override public boolean positionWindow(Optional<Object> m, IntConsumer w, IntConsumer h, IntConsumer x, IntConsumer y) { return true; }
                @Override public <T> Supplier<T> loadingOverlay(Supplier<?> mc, Supplier<?> ri, Consumer<Optional<Throwable>> ex, boolean fade) {
                    realOverlayCalls.incrementAndGet();
                    return () -> null;
                }
                @Override public void crash(String msg) { crashMessage.set(msg); }
                @Override public void close() { realCloseCalls.incrementAndGet(); }
            };
            FakeEarlyWindowProvider deferredProxy = (FakeEarlyWindowProvider) EarlyWindowCompat.createDeferredProviderProxy(
                    FakeEarlyWindowProvider.class, realProvider);
            check("fmlearlywindow".equals(deferredProxy.name()), "deferred proxy preserves real provider name");
            check("4.6".equals(deferredProxy.getGLVersion()), "deferred proxy delegates getGLVersion");
            check(!deferredProxy.positionWindow(Optional.empty(), null, null, null, null),
                    "deferred proxy suppresses FML positionWindow");
            deferredProxy.periodicTick();
            check(earlyTickCount.get() == 2, "deferred proxy periodicTick routes through tickDeferredEarlyWindow");
            Supplier<Object> overlaySupplier = deferredProxy.loadingOverlay(() -> null, () -> null, opt -> {}, false);
            check(overlaySupplier != null, "deferred proxy returns vanilla loading overlay supplier");
            check(realOverlayCalls.get() == 0, "deferred proxy does not delegate loadingOverlay to NeoForgeLoadingOverlay");
            deferredProxy.crash("boom");
            check("boom".equals(crashMessage.get()), "deferred proxy delegates crash");
            deferredProxy.close();
            check(!EarlyWindowCompat.isDeferredEarlyWindowActive(), "deferred proxy close completes deferred handoff");
            check(EarlyWindowCompat.isHandoffComplete(), "handoff marked complete");
            check(showCount.get() == 1 && shownHandle.get() == 77L, "completion shows Vulkan window");
            check(realCloseCalls.get() == 0, "null-cap test path skips native realProvider close without error");

            // Reset to normal deferred show window to verify showDeferredWindow idempotency and re-entrancy.
            EarlyWindowCompat.clearWindow();
            showCount.set(0);
            shownHandle.set(0L);
            pollCount.set(2);
            EarlyWindowCompat.registerWindow(42L, true);

            EarlyWindowCompat.eventPoller = () -> {
                pollCount.incrementAndGet();
                EarlyWindowCompat.pollEventsOnWindowThread();
            };
            EarlyWindowCompat.pollEventsOnWindowThread();
            check(pollCount.get() == 3, "re-entrant poll suppressed");

            EarlyWindowCompat.eventPoller = pollCount::incrementAndGet;
            EarlyWindowCompat.showDeferredWindow();
            check(showCount.get() == 1, "deferred window shown once");
            check(shownHandle.get() == 42L, "correct window handle shown");
            check(!EarlyWindowCompat.hasDeferredShowWindow(42L), "deferred flag cleared after show");
            check(pollCount.get() == 4, "showDeferredWindow polls events after showing");

            EarlyWindowCompat.showDeferredWindow();
            check(showCount.get() == 1, "second showDeferredWindow is a no-op");
            check(pollCount.get() == 4, "second showDeferredWindow does not re-poll");

            EarlyWindowCompat.clearWindow();
            EarlyWindowCompat.pollEventsOnWindowThread();
            check(pollCount.get() == 4, "poll ignored after clearWindow");
            check(!EarlyWindowCompat.isOnWindowThread(), "not on window thread after clearWindow");

            System.out.println("EarlyWindowCompatSmokeTest: " + checks + " checks passed");
        } finally {
            EarlyWindowCompat.clearWindow();
            EarlyWindowCompat.eventPoller = previousPoller;
            EarlyWindowCompat.deferredEarlyWindowTicker = previousEarlyTicker;
            EarlyWindowCompat.windowShower = previousShower;
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}
