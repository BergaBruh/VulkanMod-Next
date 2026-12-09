package net.vulkanmod.mixin.optimization;

import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import net.vulkanmod.render.optimization.WeakInterner;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(StateHolder.class)
public abstract class StateHolderMixin {

    @Unique
    private static final WeakInterner<Reference2ObjectArrayMap<Property<?>, Comparable<?>>> vulkanmod$valuesMapCache =
            new WeakInterner<>();

    @Shadow
    @Final
    @Mutable
    private Reference2ObjectArrayMap<Property<?>, Comparable<?>> values;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void onInit(CallbackInfo ci) {
        if (this.values != null) {
            this.values = vulkanmod$valuesMapCache.intern(this.values);
        }
    }
}
