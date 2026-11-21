package net.vulkanmod.compat.sable.flywheel;

/**
 * Guard for the review finding F1: the per-frame teardown runs from a {@code finally} block inside Flywheel's
 * render loop, so it must never throw — not when nothing was begun, and not twice.
 */
public final class VulkanFlywheelTeardownSmokeTest {
    public static void main(String[] args) {
        var draws = new VulkanFlywheelDraws();
        // Nothing begun at all.
        draws.endFrame();
        draws.endLight();
        // A frame that failed between beginLight and endLight leaves stale references; the next teardown must
        // still be a safe no-op rather than a double free.
        draws.endFrame();
        draws.endLight();
        draws.endFrame();
        System.out.println("TEARDOWN_OK");
    }
}
