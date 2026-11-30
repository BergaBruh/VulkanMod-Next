package net.vulkanmod.neoforge.mixin;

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
public abstract class NeoForgeSpriteInterpolationMixin {
    @Shadow @Final private NativeImage[] activeFrame;
    @Shadow @Final private SpriteContents this$0;

    @Inject(method = "uploadInterpolatedFrame(IILnet/minecraft/client/renderer/texture/SpriteContents$Ticker;)V",
            at = @At("HEAD"), cancellable = true)
    private void vulkanmod$interpolate(int x, int y, SpriteContents.Ticker ticker, CallbackInfo callback) {
        if (SpriteInterpolationBridge.handleUploadInterpolatedFrame(this.this$0, this.activeFrame, x, y, ticker)) {
            callback.cancel();
        }
    }
}
