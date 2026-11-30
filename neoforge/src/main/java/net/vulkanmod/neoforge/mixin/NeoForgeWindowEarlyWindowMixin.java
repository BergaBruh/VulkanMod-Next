package net.vulkanmod.neoforge.mixin;

import com.mojang.blaze3d.platform.Window;
import net.vulkanmod.Initializer;
import net.vulkanmod.compat.EarlyWindowCompat;
import net.vulkanmod.config.Platform;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.IntBuffer;
import java.util.Optional;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.lwjgl.glfw.GLFW.GLFW_CLIENT_API;
import static org.lwjgl.glfw.GLFW.GLFW_DECORATED;
import static org.lwjgl.glfw.GLFW.GLFW_FALSE;
import static org.lwjgl.glfw.GLFW.GLFW_MAXIMIZED;
import static org.lwjgl.glfw.GLFW.GLFW_NO_API;
import static org.lwjgl.glfw.GLFW.GLFW_TRUE;
import static org.lwjgl.glfw.GLFW.GLFW_VISIBLE;

@Mixin(Window.class)
public abstract class NeoForgeWindowEarlyWindowMixin {

    @Unique
    private static long vulkanmod$createVulkanWindow(int width, int height, CharSequence title, long monitorHandle, boolean deferShow, String failureMessage) {
        GLFW.glfwDefaultWindowHints();
        GLFW.glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
        boolean waylandUndecorated = (Platform.isGnome() | Platform.isWeston() | Platform.isGeneric()) && Platform.isWayLand();
        GLFW.glfwWindowHint(GLFW_DECORATED, waylandUndecorated ? GLFW_FALSE : GLFW_TRUE);
        if (deferShow) {
            GLFW.glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        }

        long freshWindow = GLFW.glfwCreateWindow(width, height, title, monitorHandle, 0L);
        if (deferShow) {
            GLFW.glfwWindowHint(GLFW_VISIBLE, GLFW_TRUE);
        }
        if (freshWindow == 0L) {
            throw new RuntimeException(failureMessage);
        }
        return freshWindow;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/fml/loading/ImmediateWindowHandler;setupMinecraftWindow(Ljava/util/function/IntSupplier;Ljava/util/function/IntSupplier;Ljava/util/function/Supplier;Ljava/util/function/LongSupplier;)J",
                    remap = false
            ),
            require = 0
    )
    private long redirectSetupMinecraftWindow(IntSupplier width, IntSupplier height, Supplier title, LongSupplier monitor) {
        if (EarlyWindowCompat.isDummyEarlyWindowProvider()) {
            EarlyWindowCompat.setHandoffComplete(true);
            EarlyWindowCompat.disableFmlEarlyWindowProvider();

            long monitorHandle = monitor.getAsLong();
            boolean deferShow = Platform.isWindows() && monitorHandle == 0L;
            long freshWindow = vulkanmod$createVulkanWindow(
                    width.getAsInt(),
                    height.getAsInt(),
                    (CharSequence) title.get(),
                    monitorHandle,
                    deferShow,
                    "Failed to create contextless Vulkan window"
            );
            EarlyWindowCompat.registerWindow(freshWindow, deferShow);
            Initializer.LOGGER.info("VulkanMod: Created single contextless Vulkan window.");
            return freshWindow;
        }

        long handle = net.neoforged.fml.loading.ImmediateWindowHandler.setupMinecraftWindow(width, height, (Supplier<String>) title, monitor);

        if (GLFW.glfwGetWindowAttrib(handle, GLFW_CLIENT_API) != GLFW_NO_API) {
            int targetWidth = width.getAsInt();
            int targetHeight = height.getAsInt();
            long monitorHandle = monitor.getAsLong();

            if (monitorHandle == 0L) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    IntBuffer px = stack.ints(0);
                    IntBuffer py = stack.ints(0);
                    IntBuffer pw = stack.ints(0);
                    IntBuffer ph = stack.ints(0);
                    GLFW.glfwGetWindowPos(handle, px, py);
                    GLFW.glfwGetWindowSize(handle, pw, ph);
                    boolean maximized = GLFW.glfwGetWindowAttrib(handle, GLFW_MAXIMIZED) == GLFW_TRUE;
                    if (pw.get(0) > 0 && ph.get(0) > 0) {
                        targetWidth = pw.get(0);
                        targetHeight = ph.get(0);
                        EarlyWindowCompat.recordHandoffBounds(px.get(0), py.get(0), targetWidth, targetHeight, maximized);
                    }
                }
            }

            // On Windows in windowed mode, keep NeoForge's native DisplayWindow alive throughout
            // ClientModLoader.begin() while Vulkan initializes on a hidden window, then swap seamlessly
            // right before LoadingOverlay starts rendering.
            if (Platform.isWindows() && monitorHandle == 0L) {
                GLCapabilities earlyGlCaps = null;
                try {
                    GLFW.glfwMakeContextCurrent(handle);
                    earlyGlCaps = GL.createCapabilities();
                } catch (Throwable t) {
                    Initializer.LOGGER.warn("VulkanMod: Could not capture NeoForge early display GL capabilities; falling back to immediate handoff.", t);
                }

                if (earlyGlCaps != null) {
                    long freshWindow = vulkanmod$createVulkanWindow(
                            targetWidth,
                            targetHeight,
                            (CharSequence) title.get(),
                            0L,
                            true,
                            "Failed to create hidden Vulkan window for deferred NeoForge handoff"
                    );
                    EarlyWindowCompat.beginDeferredEarlyWindowHandoff(freshWindow, handle, earlyGlCaps);
                    Initializer.LOGGER.info("VulkanMod: Keeping native NeoForge early display active during mod loading; Vulkan window prepared in background.");
                    return freshWindow;
                }
            }

            Initializer.LOGGER.info("VulkanMod: Intercepted OpenGL early window. Performing immediate Vulkan handoff...");

            EarlyWindowCompat.closeCurrentFmlProvider();
            EarlyWindowCompat.setHandoffComplete(true);
            EarlyWindowCompat.disableFmlEarlyWindowProvider();

            GLFW.glfwMakeContextCurrent(0L);
            GLFW.glfwHideWindow(handle);
            GLFW.glfwDestroyWindow(handle);
            GLFW.glfwPollEvents();

            boolean deferShow = Platform.isWindows() && monitorHandle == 0L;
            long freshWindow = vulkanmod$createVulkanWindow(
                    targetWidth,
                    targetHeight,
                    (CharSequence) title.get(),
                    monitorHandle,
                    deferShow,
                    "Failed to create fresh contextless Vulkan window during FML handoff"
            );
            EarlyWindowCompat.registerWindow(freshWindow, deferShow);
            Initializer.LOGGER.info("VulkanMod: Vulkan handoff complete. Fresh contextless window created.");
            return freshWindow;
        }

        EarlyWindowCompat.registerWindow(handle, false);
        return handle;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Redirect(
            method = "<init>",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/fml/loading/ImmediateWindowHandler;positionWindow(Ljava/util/Optional;Ljava/util/function/IntConsumer;Ljava/util/function/IntConsumer;Ljava/util/function/IntConsumer;Ljava/util/function/IntConsumer;)Z",
                    remap = false
            ),
            require = 0
    )
    private boolean redirectPositionWindow(Optional opt, IntConsumer c1, IntConsumer c2, IntConsumer c3, IntConsumer c4) {
        if (EarlyWindowCompat.isHandoffComplete() || EarlyWindowCompat.isDeferredEarlyWindowActive()) {
            EarlyWindowCompat.applyHandoffBounds(c1, c2, c3, c4);
            return false;
        }
        return net.neoforged.fml.loading.ImmediateWindowHandler.positionWindow((Optional<Object>) opt, c1, c2, c3, c4);
    }
}
