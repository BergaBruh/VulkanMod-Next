package net.vulkanmod.mixin.compatibility.dh;

import net.vulkanmod.compat.opengl.GlDirectDispatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Routes Distant Horizons' {@code GLState.close()} direct LWJGL {@code glIs*} checks
 * straight to VulkanMod's Java state registries instead of crossing JNI + libffi.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.openGl.glObject.GLState", remap = false)
public abstract class DhGlStateMixin {

    @Redirect(
            method = "close()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30;glIsFramebuffer(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsFramebuffer(int framebuffer) {
        return GlDirectDispatch.glIsFramebuffer(framebuffer);
    }

    @Redirect(
            method = "close()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30;glIsVertexArray(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsVertexArray(int array) {
        return GlDirectDispatch.glIsVertexArray(array);
    }

    @Redirect(
            method = "close()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15;glIsBuffer(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsBuffer(int buffer) {
        return GlDirectDispatch.glIsBuffer(buffer);
    }

    @Redirect(
            method = "close()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20;glIsProgram(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsProgram(int program) {
        return GlDirectDispatch.glIsProgram(program);
    }
}
