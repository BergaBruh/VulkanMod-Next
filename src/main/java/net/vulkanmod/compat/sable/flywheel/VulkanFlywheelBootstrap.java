package net.vulkanmod.compat.sable.flywheel;

import net.vulkanmod.Initializer;

public final class VulkanFlywheelBootstrap {
    private VulkanFlywheelBootstrap() {
    }

    public static boolean registerIfPresent() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null || loader.getResource("dev/engine_room/flywheel/api/backend/Backend.class") == null) {
            return false;
        }
        try {
            Class<?> backend = Class.forName(
                    "net.vulkanmod.compat.sable.flywheel.VulkanFlywheelBackend", true, loader);
            boolean registered = (boolean) backend.getMethod("register").invoke(null);
            if (registered) {
                // The block entity bridge must keep running after our backend is demoted: Flywheel then falls back to
                // flywheel:off, our engine is gone, and only this client tick can still flush the section rebuilds that
                // hand skipped vanilla renderers back. Registering it here keeps the bridge independent of the engine.
                net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
                        net.neoforged.neoforge.client.event.ClientTickEvent.Post.class,
                        event -> FlywheelBlockEntityBridge.tick());
            }
            return registered;
        } catch (Throwable throwable) {
            Initializer.LOGGER.warn("Unable to register the optional Vulkan Flywheel backend", throwable);
            return false;
        }
    }
}
