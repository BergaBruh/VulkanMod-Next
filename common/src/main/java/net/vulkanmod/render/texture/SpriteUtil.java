package net.vulkanmod.render.texture;

import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Arrays;

public abstract class SpriteUtil {

    private static boolean doUpload = false;

    private static VulkanImage[] transitionedLayouts = new VulkanImage[8];
    private static int transitionedCount = 0;
    private static VulkanImage lastTransitioned = null;

    public static void setDoUpload(boolean b) {
        doUpload = b;
    }

    public static boolean shouldUpload() {
        return doUpload;
    }

    public static void addTransitionedLayout(VulkanImage image) {
        if (image == null || image == lastTransitioned) {
            return;
        }
        int count = transitionedCount;
        VulkanImage[] layouts = transitionedLayouts;
        for (int i = 0; i < count; i++) {
            if (layouts[i] == image) {
                lastTransitioned = image;
                return;
            }
        }
        if (count == layouts.length) {
            layouts = Arrays.copyOf(layouts, layouts.length * 2);
            transitionedLayouts = layouts;
        }
        layouts[count] = image;
        transitionedCount = count + 1;
        lastTransitioned = image;
    }

    public static void removeTransitionedLayout(VulkanImage image) {
        int count = transitionedCount;
        if (image == null || count == 0) {
            return;
        }
        if (lastTransitioned == image) {
            lastTransitioned = null;
        }
        VulkanImage[] layouts = transitionedLayouts;
        for (int i = 0; i < count; i++) {
            if (layouts[i] == image) {
                int last = count - 1;
                layouts[i] = layouts[last];
                layouts[last] = null;
                transitionedCount = last;
                return;
            }
        }
    }

    public static void transitionLayouts(VkCommandBuffer commandBuffer) {
        int count = transitionedCount;
        if (count == 0) {
            return;
        }
        VulkanImage[] layouts = transitionedLayouts;
        transitionedCount = 0;
        lastTransitioned = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            for (int i = 0; i < count; i++) {
                VulkanImage image = layouts[i];
                layouts[i] = null;
                if (image != null) {
                    image.readOnlyLayout(stack, commandBuffer);
                }
            }
        } finally {
            for (int i = 0; i < count; i++) {
                layouts[i] = null;
            }
        }
    }
}
