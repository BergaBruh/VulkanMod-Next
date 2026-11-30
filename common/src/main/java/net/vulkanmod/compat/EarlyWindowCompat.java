package net.vulkanmod.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.server.packs.resources.ReloadInstance;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

public class EarlyWindowCompat {
    private static volatile boolean handoffComplete = false;
    private static volatile long windowHandle = 0L;
    private static volatile Thread windowThread = null;
    private static volatile long deferredShowWindow = 0L;
    private static volatile boolean deferredMaximize = false;
    private static volatile boolean hasHandoffBounds = false;
    private static volatile int handoffX = 0;
    private static volatile int handoffY = 0;
    private static volatile int handoffWidth = 0;
    private static volatile int handoffHeight = 0;

    private static volatile boolean deferredEarlyWindowActive = false;
    private static volatile long earlyGlHandle = 0L;
    private static volatile GLCapabilities earlyGlCapabilities = null;

    private static boolean pollingEvents = false;

    static Runnable eventPoller = GLFW::glfwPollEvents;
    static Runnable deferredEarlyWindowTicker = EarlyWindowCompat::invokeCurrentProviderPeriodicTick;
    static LongConsumer windowShower = EarlyWindowCompat::showGlfwWindow;

    public static boolean isHandoffComplete() {
        return handoffComplete;
    }

    public static void setHandoffComplete(boolean value) {
        handoffComplete = value;
    }

    public static boolean isDeferredEarlyWindowActive() {
        return deferredEarlyWindowActive;
    }

    public static void registerWindow(long handle, boolean deferShow) {
        windowHandle = handle;
        windowThread = handle != 0L ? Thread.currentThread() : null;
        deferredShowWindow = (handle != 0L && deferShow) ? handle : 0L;
    }

    public static void registerWindowIfAbsent(long handle, boolean deferShow) {
        if (windowHandle == 0L && handle != 0L) {
            registerWindow(handle, deferShow);
        }
    }

    /**
     * Keeps NeoForge's native DisplayWindow visible and pumping on its real OpenGL context while
     * Vulkan initializes on the hidden Vulkan window, completing the handoff right before LoadingOverlay.
     */
    public static void beginDeferredEarlyWindowHandoff(long vulkanWindowHandle, long earlyWindowHandle, GLCapabilities earlyCaps) {
        registerWindow(vulkanWindowHandle, true);
        earlyGlHandle = earlyWindowHandle;
        earlyGlCapabilities = earlyCaps;
        deferredEarlyWindowActive = earlyWindowHandle != 0L;
        if (deferredEarlyWindowActive) {
            installProgressWindowTick(EarlyWindowCompat::tickDeferredEarlyWindow);
        }
    }

    public static void tickDeferredEarlyWindow() {
        if (!deferredEarlyWindowActive || Thread.currentThread() != windowThread || pollingEvents) {
            return;
        }
        pollingEvents = true;
        long glHandle = earlyGlHandle;
        GLCapabilities earlyCaps = earlyGlCapabilities;
        GLCapabilities previousCaps = (glHandle != 0L && earlyCaps != null) ? getCurrentGlCapabilitiesSafe() : null;
        try {
            if (glHandle != 0L && earlyCaps != null) {
                GLFW.glfwMakeContextCurrent(glHandle);
                GL.setCapabilities(earlyCaps);
            }
            deferredEarlyWindowTicker.run();
            if (glHandle != 0L && earlyCaps != null && windowHandle != 0L && GLFW.glfwWindowShouldClose(glHandle)) {
                GLFW.glfwSetWindowShouldClose(windowHandle, true);
            }
        } catch (Throwable t) {
            System.err.println("[VulkanMod] Native early display tick failed; completing Vulkan handoff early: " + t.getMessage());
            pollingEvents = false;
            restoreGlCapabilitiesSafe(previousCaps);
            completeDeferredEarlyWindowHandoff();
            return;
        } finally {
            restoreGlCapabilitiesSafe(previousCaps);
            pollingEvents = false;
        }
    }

    public static void completeDeferredEarlyWindowHandoff() {
        if (!deferredEarlyWindowActive) {
            return;
        }
        if (windowThread != null && Thread.currentThread() != windowThread) {
            return;
        }

        deferredEarlyWindowActive = false;
        long earlyHandle = earlyGlHandle;
        GLCapabilities earlyCaps = earlyGlCapabilities;
        earlyGlHandle = 0L;
        earlyGlCapabilities = null;

        GLCapabilities previousCaps = (earlyHandle != 0L && earlyCaps != null) ? getCurrentGlCapabilitiesSafe() : null;
        boolean destroyEarlyAfterShow = false;
        try {
            if (earlyHandle != 0L && earlyCaps != null) {
                if (windowHandle != 0L) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        IntBuffer px = stack.ints(0);
                        IntBuffer py = stack.ints(0);
                        IntBuffer pw = stack.ints(0);
                        IntBuffer ph = stack.ints(0);
                        GLFW.glfwGetWindowPos(earlyHandle, px, py);
                        GLFW.glfwGetWindowSize(earlyHandle, pw, ph);
                        boolean maximized = GLFW.glfwGetWindowAttrib(earlyHandle, GLFW.GLFW_MAXIMIZED) == GLFW.GLFW_TRUE;
                        int w = pw.get(0);
                        int h = ph.get(0);
                        if (w > 0 && h > 0) {
                            if (maximized) {
                                deferredMaximize = true;
                            } else {
                                IntBuffer curW = stack.ints(0);
                                IntBuffer curH = stack.ints(0);
                                GLFW.glfwGetWindowSize(windowHandle, curW, curH);
                                GLFW.glfwSetWindowPos(windowHandle, px.get(0), py.get(0));
                                if (curW.get(0) != w || curH.get(0) != h) {
                                    GLFW.glfwSetWindowSize(windowHandle, w, h);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                try {
                    GLFW.glfwMakeContextCurrent(earlyHandle);
                    GL.setCapabilities(earlyCaps);
                } catch (Throwable ignored) {
                }
                closeCurrentFmlProvider();
                try {
                    GLFW.glfwMakeContextCurrent(0L);
                } catch (Throwable ignored) {
                }
                destroyEarlyAfterShow = true;
            }
        } finally {
            restoreGlCapabilitiesSafe(previousCaps);
            handoffComplete = true;
            disableFmlEarlyWindowProvider();
        }

        // Reveal the already-rendered Vulkan window right on top of the early window first,
        // then destroy the early window underneath so there is no blank gap on screen.
        showDeferredWindow();

        if (destroyEarlyAfterShow && earlyHandle != 0L) {
            try {
                GLFW.glfwHideWindow(earlyHandle);
                GLFW.glfwDestroyWindow(earlyHandle);
                pollEventsOnWindowThread();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void completeEarlyProgressMeter() {
        try {
            Class<?> clazz = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler");
            Field progressField = clazz.getDeclaredField("earlyProgress");
            progressField.setAccessible(true);
            Object progress = progressField.get(null);
            if (progress != null) {
                progress.getClass().getMethod("complete").invoke(progress);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> Supplier<T> createVanillaLoadingOverlaySupplier(
            Supplier<?> minecraft,
            Supplier<?> reload,
            Consumer<Optional<Throwable>> listener,
            boolean fade) {
        return (Supplier<T>) createLoadingOverlaySupplier(new Object[]{minecraft, reload, listener, fade});
    }

    public static void recordHandoffBounds(int x, int y, int width, int height, boolean maximized) {
        if (width > 0 && height > 0) {
            handoffX = x;
            handoffY = y;
            handoffWidth = width;
            handoffHeight = height;
            hasHandoffBounds = true;
            deferredMaximize = maximized;
        }
    }

    public static boolean applyHandoffBounds(IntConsumer widthConsumer, IntConsumer heightConsumer,
                                             IntConsumer xConsumer, IntConsumer yConsumer) {
        if (!hasHandoffBounds) {
            return false;
        }
        hasHandoffBounds = false;
        if (widthConsumer != null) widthConsumer.accept(handoffWidth);
        if (heightConsumer != null) heightConsumer.accept(handoffHeight);
        if (xConsumer != null) xConsumer.accept(handoffX);
        if (yConsumer != null) yConsumer.accept(handoffY);
        return true;
    }

    public static boolean isOnWindowThread() {
        return windowHandle != 0L && Thread.currentThread() == windowThread;
    }

    public static void clearWindow() {
        completeDeferredEarlyWindowHandoff();
        windowHandle = 0L;
        windowThread = null;
        deferredShowWindow = 0L;
        deferredMaximize = false;
        hasHandoffBounds = false;
    }

    public static boolean hasDeferredShowWindow(long handle) {
        return handle != 0L && deferredShowWindow == handle;
    }

    public static boolean hasAnyDeferredShowWindow() {
        return deferredShowWindow != 0L;
    }

    public static void pollEventsOnWindowThread() {
        if (deferredEarlyWindowActive) {
            tickDeferredEarlyWindow();
            return;
        }
        if (windowHandle == 0L || Thread.currentThread() != windowThread || pollingEvents) {
            return;
        }
        pollingEvents = true;
        try {
            eventPoller.run();
        } catch (Throwable ignored) {
        } finally {
            pollingEvents = false;
        }
    }

    public static void showDeferredWindow() {
        long handle = deferredShowWindow;
        if (handle == 0L || Thread.currentThread() != windowThread) {
            return;
        }
        boolean maximize = deferredMaximize;
        deferredShowWindow = 0L;
        deferredMaximize = false;
        try {
            if (maximize) {
                GLFW.glfwMaximizeWindow(handle);
            }
            windowShower.accept(handle);
        } catch (Throwable ignored) {
        }
        pollEventsOnWindowThread();
    }

    private static void showGlfwWindow(long handle) {
        if (GLFW.glfwGetWindowAttrib(handle, GLFW.GLFW_VISIBLE) == GLFW.GLFW_FALSE) {
            GLFW.glfwShowWindow(handle);
        }
    }

    private static GLCapabilities getCurrentGlCapabilitiesSafe() {
        try {
            return GL.getCapabilities();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void restoreGlCapabilitiesSafe(GLCapabilities caps) {
        if (caps == null) {
            return;
        }
        try {
            GL.setCapabilities(caps);
        } catch (Throwable ignored) {
        }
    }

    public static void invokeCurrentProviderPeriodicTick() {
        try {
            Class<?> clazz = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler");
            Field providerField = clazz.getDeclaredField("provider");
            providerField.setAccessible(true);
            Object provider = providerField.get(null);
            if (provider != null) {
                providerField.getType().getMethod("periodicTick").invoke(provider);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void closeCurrentFmlProvider() {
        try {
            Class<?> clazz = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler");
            Field providerField = clazz.getDeclaredField("provider");
            providerField.setAccessible(true);
            Object provider = providerField.get(null);
            if (provider != null) {
                Object name = providerField.getType().getMethod("name").invoke(provider);
                if (!"dummyprovider".equals(name) && !"vulkanmod_noop_earlywindow".equals(name)) {
                    providerField.getType().getMethod("close").invoke(provider);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isDummyEarlyWindowProvider() {
        try {
            Class<?> clazz = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler");
            Field providerField = clazz.getDeclaredField("provider");
            providerField.setAccessible(true);
            Object provider = providerField.get(null);
            if (provider == null) {
                return true;
            }
            Object name = providerField.getType().getMethod("name").invoke(provider);
            return "dummyprovider".equals(name) || "vulkanmod_noop_earlywindow".equals(name);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void disableFmlEarlyWindowProvider() {
        try {
            Class<?> clazz = Class.forName("net.neoforged.fml.loading.ImmediateWindowHandler");
            Field providerField = clazz.getDeclaredField("provider");
            providerField.setAccessible(true);
            providerField.set(null, createNoOpProvider(providerField.getType()));
            installProgressWindowTick(EarlyWindowCompat::pollEventsOnWindowThread);
        } catch (Throwable t) {
            System.err.println("[VulkanMod] Failed to replace FML provider field: " + t.getMessage());
        }
    }

    public static void clearFmlProvider() {
        disableFmlEarlyWindowProvider();
    }

    static Object createNoOpProvider(Class<?> providerType) {
        return Proxy.newProxyInstance(providerType.getClassLoader(), new Class<?>[] { providerType }, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "name" -> "vulkanmod_noop_earlywindow";
                case "initialize" -> (Runnable) () -> { };
                case "setupMinecraftWindow" -> 0L;
                case "positionWindow" -> false;
                case "periodicTick" -> {
                    pollEventsOnWindowThread();
                    yield null;
                }
                case "loadingOverlay" -> createLoadingOverlaySupplier(args);
                case "getGLVersion" -> "3.2";
                case "toString" -> "VulkanModNoOpEarlyWindowProvider";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            };
        });
    }

    @SuppressWarnings("unchecked")
    private static Supplier<LoadingOverlay> createLoadingOverlaySupplier(Object[] args) {
        Supplier<Minecraft> minecraft = (Supplier<Minecraft>) args[0];
        Supplier<ReloadInstance> reload = (Supplier<ReloadInstance>) args[1];
        Consumer<Optional<Throwable>> listener = (Consumer<Optional<Throwable>>) args[2];
        boolean fade = (Boolean) args[3];
        return () -> new LoadingOverlay(minecraft.get(), reload.get(), listener, fade);
    }

    private static void installProgressWindowTick(Runnable tick) {
        try {
            Class<?> loaderClass = Class.forName("net.neoforged.fml.loading.FMLLoader");
            Field tickField = loaderClass.getDeclaredField("progressWindowTick");
            tickField.setAccessible(true);
            tickField.set(null, tick);
        } catch (Throwable ignored) {
        }
    }
}
