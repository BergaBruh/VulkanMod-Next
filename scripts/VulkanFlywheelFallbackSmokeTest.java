package net.vulkanmod.compat.sable.flywheel;

/**
 * Checks the degradation contract of the Vulkan Flywheel backend through the same gate the engine uses:
 * a demotion keeps the first reason, is applied exactly once, keeps the engine silent for every following
 * frame (not just the boundary frame), and survives engine teardown so the backend is not selected again.
 * Needs no game and no Vulkan device.
 */
public final class VulkanFlywheelFallbackSmokeTest {
    public static void main(String[] args) {
        var controller = new FlywheelFallbackController();

        check(FlywheelFallbackController.shouldRender(controller),
                "a fresh controller must keep the engine rendering");
        check(!controller.demoted(), "a fresh controller must not be demoted");
        check(!controller.applyAtFrameBoundary(), "nothing pending means no boundary demotion");

        for (int frame = 0; frame < 10; frame++) {
            check(FlywheelFallbackController.shouldRender(controller),
                    "a healthy engine must render on frame " + frame);
        }

        controller.requestDemotion("first");
        controller.requestDemotion("second");
        check(!FlywheelFallbackController.shouldRender(controller),
                "the demotion must stop rendering on the boundary frame itself");
        check(controller.demoted(), "the controller must report the demotion");
        // Regression guard: the gate used to be applyAtFrameBoundary() alone, which returns false again on the
        // next frame, so the engine resumed drawing into a backend it had already abandoned.
        for (int frame = 1; frame < 10; frame++) {
            check(!FlywheelFallbackController.shouldRender(controller),
                    "a demoted engine must stay silent on frame " + frame);
        }
        check(!controller.applyAtFrameBoundary(), "a demotion is applied once, not once per frame");

        check(!FlywheelFallbackController.globallyDemoted(), "global demotion starts clear");
        FlywheelFallbackController.demoteGlobally("render pass failed");
        FlywheelFallbackController.demoteGlobally("later failure");
        check(FlywheelFallbackController.globallyDemoted(), "global demotion must stick");
        check("render pass failed".equals(FlywheelFallbackController.globalReason()),
                "global demotion must keep the first reason, got " + FlywheelFallbackController.globalReason());
        check(!VulkanFlywheelBackend.instance().isSupported(),
                "a globally demoted backend must stop reporting support");
        // The demotion must queue the one recovery reload Flywheel needs to reselect a backend. Headless there is
        // no client, so the queue flag is the observable contract: requested once, never repeatedly.
        check(FlywheelFallbackController.reloadRequested(),
                "a global demotion must queue the backend reselection reload");
        FlywheelFallbackController.demoteGlobally("even later failure");
        check(FlywheelFallbackController.reloadRequested(), "the recovery reload stays queued");
        check("render pass failed".equals(FlywheelFallbackController.globalReason()),
                "repeated demotions must not overwrite the first reason");

        System.out.println("FALLBACK_OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
