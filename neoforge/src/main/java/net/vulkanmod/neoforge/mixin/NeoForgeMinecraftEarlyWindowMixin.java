package net.vulkanmod.neoforge.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfig;
import net.vulkanmod.compat.EarlyWindowCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class NeoForgeMinecraftEarlyWindowMixin {

    @Inject(method = "<init>", at = @At("RETURN"))
    private void ensureHandoffCompletedAfterInit(GameConfig gameConfig, CallbackInfo ci) {
        EarlyWindowCompat.completeDeferredEarlyWindowHandoff();
        EarlyWindowCompat.showDeferredWindow();
    }
}
