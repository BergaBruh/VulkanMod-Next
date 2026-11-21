package net.vulkanmod.compat.sable.flywheel;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class FlywheelFallbackController {
    /** Survives engine teardown so a failed session keeps our backend out of the next backend selection. */
    private static final AtomicBoolean GLOBAL_DEMOTION = new AtomicBoolean();
    private static final AtomicReference<String> GLOBAL_REASON = new AtomicReference<>();
    private static final AtomicBoolean RELOAD_REQUESTED = new AtomicBoolean();
    private static final boolean DEBUG_FAIL_RELOAD =
            Boolean.getBoolean("vulkanmod.compat.sable.flywheel.debug.fail.reload");

    private final AtomicReference<String> pendingReason = new AtomicReference<>();
    private final AtomicBoolean demoted = new AtomicBoolean();

    public void requestDemotion(String reason) {
        if (!demoted.get()) {
            pendingReason.compareAndSet(null, reason == null ? "unknown" : reason);
        }
    }

    public boolean applyAtFrameBoundary() {
        if (pendingReason.getAndSet(null) == null) {
            return false;
        }
        return demoted.compareAndSet(false, true);
    }

    public boolean demoted() {
        return demoted.get();
    }

    /**
     * The engine's per-frame gate. It is the single place that decides "do we render at all", so the tests can
     * assert the real contract (sticky demotion plus the frame-boundary transition) instead of a copy of it.
     *
     * @return {@code true} while the engine may still publish draws
     */
    static boolean shouldRender(FlywheelFallbackController controller) {
        return !controller.demoted() && !controller.applyAtFrameBoundary();
    }

    /** Demotes this JVM for good; {@link VulkanFlywheelBackend#isSupported()} then reports false. */
    public static void demoteGlobally(String reason) {
        if (GLOBAL_DEMOTION.compareAndSet(false, true)) {
            GLOBAL_REASON.set(reason == null ? "unknown" : reason);
            requestBackendReselection();
        }
    }

    /**
     * Asks the client to reload resources so Flywheel re-runs backend selection.
     *
     * <p>Flywheel only chooses a backend on {@code BackendManagerImpl#onEndClientResourceReload}, a world change
     * or a relaunch. A demotion that does not reload leaves the pseudo blocks Flywheel was rendering invisible
     * until the player does it by hand, so the demotion queues exactly one reload.
     */
    private static void requestBackendReselection() {
        if (!RELOAD_REQUESTED.compareAndSet(false, true)) {
            return;
        }
        var client = net.minecraft.client.Minecraft.getInstance();
        if (client == null) {
            // Headless (smoke tests): there is no client to recover, the demotion flag is all that matters.
            return;
        }
        // The demotion flag is already set here, so the reload below selects a backend with our backend out of the
        // running. Queue through tell(), never execute(): execute() runs inline on the client thread inside the
        // frame, which is exactly what made the old recovery reload while the level renderer was rendering.
        var recovery = new VulkanFlywheelRecovery(
                client::tell,
                () -> {
                    var renderer = net.vulkanmod.vulkan.Renderer.getInstance();
                    net.vulkanmod.Initializer.LOGGER.warn(
                            "Flywheel Vulkan backend demoted ({}); reloading client resources between ticks so "
                                    + "Flywheel reselects its backend (render pass open: {})",
                            globalReason(), renderer != null && renderer.getBoundRenderPass() != null);
                    if (DEBUG_FAIL_RELOAD) {
                        // ponytail: synthetic hook, only reachable with -Dvulkanmod.compat.sable.flywheel.debug.fail.reload
                        throw new IllegalStateException("Flywheel synthetic reload failure "
                                + "(-Dvulkanmod.compat.sable.flywheel.debug.fail.reload)");
                    }
                    return client.reloadResourcePacks();
                },
                () -> {
                    var renderer = net.vulkanmod.vulkan.Renderer.getInstance();
                    return renderer == null || renderer.getBoundRenderPass() == null;
                },
                reason -> reportRecoveryFailure(client, reason));
        recovery.start();
    }

    /** Says out loud that the automatic recovery gave up, and how to restore rendering by hand. */
    private static void reportRecoveryFailure(net.minecraft.client.Minecraft client, String reason) {
        // The reason already carries the real state (attempts, deferred ticks, last failure), so do not restate
        // a hardcoded attempt count here.
        net.vulkanmod.Initializer.LOGGER.error(
                "Flywheel Vulkan backend recovery gave up ({}). The Flywheel backend stays demoted; run"
                        + " \"/flywheel backend off\" or \"/flywheel backend DEFAULT\" to restore rendering without"
                        + " restarting the game",
                reason);
        var message = net.minecraft.network.chat.Component.literal(
                "[VulkanMod] Flywheel recovery gave up (" + reason
                        + "). Run /flywheel backend off to restore rendering.");
        client.tell(() -> {
            var player = client.player;
            if (player != null) {
                player.displayClientMessage(message, false);
            }
        });
    }

    /** Test seam: whether the one-shot recovery reload has already been queued. */
    static boolean reloadRequested() {
        return RELOAD_REQUESTED.get();
    }

    public static boolean globallyDemoted() {
        return GLOBAL_DEMOTION.get();
    }

    public static String globalReason() {
        var reason = GLOBAL_REASON.get();
        return reason == null ? "unknown" : reason;
    }
}
