package net.vulkanmod.vulkan.shader;

import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.Pipeline.StorageBinding;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;

import net.vulkanmod.vulkan.shader.descriptor.ManualUBO;
import net.vulkanmod.vulkan.shader.descriptor.UBO;

import java.util.List;

import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_VERTEX_BIT;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_FRAGMENT_BIT;

/** Compile with the project classpath and run net.vulkanmod.vulkan.shader.PipelineStorageBindingSmokeTest. */
public final class PipelineStorageBindingSmokeTest {
    public static void main(String[] args) {
        var builder = new Pipeline.Builder(null);
        builder.setUniforms(List.of(new UBO(0, VK_SHADER_STAGE_VERTEX_BIT, 4, List.of())),
                List.of(new ImageDescriptor(1, "sampler2D", "texture", 0)));
        builder.manualUBO = new ManualUBO(2, VK_SHADER_STAGE_VERTEX_BIT, 1);
        builder.validateStorageBufferBinding(); // Disabled by default.
        rejects(() -> builder.setStorageBufferBinding(-1));
        for (int binding : new int[]{0, 1, 2}) {
            builder.setStorageBufferBinding(binding);
            rejects(builder::validateStorageBufferBinding);
        }
        builder.setStorageBufferBinding(7); // No requirement to make binding numbers dense.
        builder.validateStorageBufferBinding();
        if (!builder.storageBindings.equals(List.of(new StorageBinding(7, VK_SHADER_STAGE_VERTEX_BIT))))
            throw new AssertionError("Legacy setter must replace the previous storage binding");
        rejects(() -> builder.addStorageBufferBinding(5, 0));
        rejects(() -> builder.addStorageBufferBinding(7, VK_SHADER_STAGE_FRAGMENT_BIT));
        builder.addStorageBufferBinding(5, VK_SHADER_STAGE_FRAGMENT_BIT);
        builder.addStorageBufferBinding(6, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
        builder.validateStorageBufferBinding();
        if (!builder.storageBindings.equals(List.of(new StorageBinding(7, VK_SHADER_STAGE_VERTEX_BIT),
                new StorageBinding(5, VK_SHADER_STAGE_FRAGMENT_BIT),
                new StorageBinding(6, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT))))
            throw new AssertionError("Storage bindings must preserve declaration order and stage visibility");
        StorageBinding.validateBuffers(List.of(), new StorageBuffer[0]);
        rejects(() -> StorageBinding.validateBuffers(builder.storageBindings, new StorageBuffer[2]));
        rejects(() -> StorageBinding.validateBuffers(builder.storageBindings, new StorageBuffer[3]));
        rejects(() -> StorageBinding.validateBuffers(builder.storageBindings, new StorageBuffer[4]));
        builder.addStorageBufferBinding(1, VK_SHADER_STAGE_FRAGMENT_BIT);
        rejects(builder::validateStorageBufferBinding);
    }

    private static void rejects(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected an invalid storage buffer binding to be rejected");
    }
}
