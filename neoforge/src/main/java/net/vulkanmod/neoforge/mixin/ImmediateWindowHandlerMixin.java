package net.vulkanmod.neoforge.mixin;

import net.neoforged.fml.loading.ImmediateWindowHandler;
import net.vulkanmod.compat.EarlyWindowCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Mixin(value = ImmediateWindowHandler.class, remap = false)
public class ImmediateWindowHandlerMixin {

    @Overwrite
    public static void renderTick() {
        if (EarlyWindowCompat.isDeferredEarlyWindowActive()) {
            EarlyWindowCompat.tickDeferredEarlyWindow();
            return;
        }
        if (EarlyWindowCompat.isHandoffComplete()) {
            EarlyWindowCompat.pollEventsOnWindowThread();
            return;
        }

        EarlyWindowCompat.invokeCurrentProviderPeriodicTick();
    }

    @Inject(method = "loadingOverlay", at = @At("HEAD"), cancellable = true)
    private static <T> void useVanillaLoadingOverlayDuringDeferredHandoff(
            Supplier<?> mc,
            Supplier<?> ri,
            Consumer<Optional<Throwable>> ex,
            boolean fade,
            CallbackInfoReturnable<Supplier<T>> cir) {
        if (EarlyWindowCompat.isDeferredEarlyWindowActive()) {
            EarlyWindowCompat.completeEarlyProgressMeter();
            cir.setReturnValue(EarlyWindowCompat.createVanillaLoadingOverlaySupplier(mc, ri, ex, fade));
        }
    }
}
