package net.vulkanmod.neoforge.mixin;

import net.minecraft.client.Minecraft;
import net.vulkanmod.Initializer;
import net.vulkanmod.compat.EarlyWindowCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.function.Consumer;
import java.util.function.Supplier;

@Mixin(Minecraft.class)
public class NeoForgeMinecraftEarlyWindowMixin {

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Redirect(
            method = "setOverlay",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/neoforged/fml/loading/ImmediateWindowHandler;loadingOverlay(Ljava/util/function/Supplier;Ljava/util/function/Supplier;Ljava/util/function/Consumer;Z)Ljava/util/function/Supplier;",
                    remap = false
            ),
            require = 0
    )
    private Supplier redirectLoadingOverlay(Supplier mc, Supplier rm, Consumer listener, boolean bl) {
        if (EarlyWindowCompat.isHandoffComplete()) {
            Initializer.LOGGER.info("VulkanMod: Handoff is active, forcing vanilla LoadingOverlay instead of FML overlay.");
            return mc;
        }
        return net.neoforged.fml.loading.ImmediateWindowHandler.loadingOverlay(mc, rm, listener, bl);
    }
}
