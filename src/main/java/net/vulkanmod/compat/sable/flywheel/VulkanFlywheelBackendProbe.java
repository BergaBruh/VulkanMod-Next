package net.vulkanmod.compat.sable.flywheel;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;

/**
 * Decides whether Flywheel should use this backend.
 *
 * <p>The backend is on by default and can be switched off by the user in {@code config/vulkanmod/config.json}
 * ({@code flywheelBackend: false}). A system property still wins so verification runs can force either side:
 * {@code -Dvulkanmod.compat.sable.flywheel.experimental=true|false}.
 *
 * <p>Being on by default is safe because the engine already has a proven way out of a broken render pass: it
 * demotes itself, queues one client resource reload between ticks and lets Flywheel reselect its own backend
 * (see {@link VulkanFlywheelEngine#demote} and {@link VulkanFlywheelRecovery}). Nothing here fabricates GL
 * capabilities; it only selects which backend Flywheel instantiates.
 */
final class VulkanFlywheelBackendProbe {
    static final String PROPERTY = "vulkanmod.compat.sable.flywheel.experimental";

    private static boolean loggedDecision;

    private VulkanFlywheelBackendProbe() {
    }

    static boolean probe() {
        if (Renderer.getInstance() == null) return false;
        var override = System.getProperty(PROPERTY);
        if (override != null) {
            boolean enabled = Boolean.parseBoolean(override);
            logOnce("system property " + PROPERTY + "=" + override, enabled);
            return enabled;
        }
        var config = Initializer.CONFIG;
        boolean enabled = config == null || config.flywheelBackend;
        logOnce("config flywheelBackend=" + enabled, enabled);
        return enabled;
    }

    private static void logOnce(String source, boolean enabled) {
        if (loggedDecision) return;
        loggedDecision = true;
        if (enabled) {
            Initializer.LOGGER.info("Flywheel Vulkan backend enabled ({})", source);
        } else {
            Initializer.LOGGER.info("Flywheel Vulkan backend disabled ({})", source);
        }
    }
}
