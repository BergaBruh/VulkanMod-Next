package net.vulkanmod.fabric.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.vulkanmod.render.texture.SpriteInterpolationBridge;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.client.renderer.texture.SpriteContents$InterpolationData")
public abstract class FabricSpriteInterpolationMixin {
    @Shadow @Final private NativeImage[] activeFrame;
    @Shadow(remap = false) @Final private SpriteContents field_21757;

    @Inject(method = "uploadInterpolatedFrame(IILnet/minecraft/client/renderer/texture/SpriteContents$Ticker;)V",
            at = @At("HEAD"), cancellable = true)
    private void vulkanmod$interpolate(int x, int y, SpriteContents.Ticker ticker, CallbackInfo callback) {
        if (SpriteInterpolationBridge.handleUploadInterpolatedFrame(this.field_21757, this.activeFrame, x, y, ticker)) {
            callback.cancel();
        }
    }
}
