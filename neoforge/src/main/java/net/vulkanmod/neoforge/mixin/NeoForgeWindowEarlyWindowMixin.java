package net.vulkanmod.neoforge.mixin;

import com.mojang.blaze3d.platform.Window;
import net.vulkanmod.Initializer;
import net.vulkanmod.compat.EarlyWindowCompat;
import net.vulkanmod.config.Platform;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Optional;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.lwjgl.glfw.GLFW.GLFW_CLIENT_API;
import static org.lwjgl.glfw.GLFW.GLFW_DECORATED;
import static org.lwjgl.glfw.GLFW.GLFW_FALSE;
import static org.lwjgl.glfw.GLFW.GLFW_NO_API;
import static org.lwjgl.glfw.GLFW.GLFW_TRUE;

@Mixin(Window.class)
public abstract class NeoForgeWindowEarlyWindowMixin {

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

            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            boolean waylandUndecorated = (Platform.isGnome() | Platform.isWeston() | Platform.isGeneric()) && Platform.isWayLand();
            GLFW.glfwWindowHint(GLFW_DECORATED, waylandUndecorated ? GLFW_FALSE : GLFW_TRUE);
            long freshWindow = GLFW.glfwCreateWindow(width.getAsInt(), height.getAsInt(), (CharSequence) title.get(), monitor.getAsLong(), 0L);
            if (freshWindow == 0L) {
                throw new RuntimeException("Failed to create contextless Vulkan window");
            }
            Initializer.LOGGER.info("VulkanMod: Created single contextless Vulkan window.");
            return freshWindow;
        }

        long handle = net.neoforged.fml.loading.ImmediateWindowHandler.setupMinecraftWindow(width, height, (Supplier<String>) title, monitor);

        if (GLFW.glfwGetWindowAttrib(handle, GLFW_CLIENT_API) != GLFW_NO_API) {
            Initializer.LOGGER.info("VulkanMod: Intercepted OpenGL early window. Performing Vulkan handoff...");

            EarlyWindowCompat.setHandoffComplete(true);
            EarlyWindowCompat.disableFmlEarlyWindowProvider();

            GLFW.glfwMakeContextCurrent(0L);
            GLFW.glfwHideWindow(handle);
            GLFW.glfwDestroyWindow(handle);
            GLFW.glfwPollEvents();

            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW_CLIENT_API, GLFW_NO_API);
            boolean waylandUndecorated = (Platform.isGnome() | Platform.isWeston() | Platform.isGeneric()) && Platform.isWayLand();
            GLFW.glfwWindowHint(GLFW_DECORATED, waylandUndecorated ? GLFW_FALSE : GLFW_TRUE);
            long freshWindow = GLFW.glfwCreateWindow(width.getAsInt(), height.getAsInt(), (CharSequence) title.get(), monitor.getAsLong(), 0L);
            if (freshWindow == 0L) {
                throw new RuntimeException("Failed to create fresh contextless Vulkan window during FML handoff");
            }
            Initializer.LOGGER.info("VulkanMod: Vulkan handoff complete. Fresh contextless window created.");
            return freshWindow;
        }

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
        if (EarlyWindowCompat.isHandoffComplete()) {
            return false;
        }
        return net.neoforged.fml.loading.ImmediateWindowHandler.positionWindow((Optional<Object>) opt, c1, c2, c3, c4);
    }
}
