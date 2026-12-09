package net.vulkanmod.mixin.optimization;

import net.minecraft.core.Holder;
import net.minecraft.tags.TagKey;
import net.vulkanmod.render.optimization.WeakInterner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;
import java.util.Set;

@Mixin(Holder.Reference.class)
public abstract class HolderReferenceMixin<T> {

    @Unique
    private static final WeakInterner<Set<?>> vulkanmod$tagSetCache = new WeakInterner<>();

    @Shadow
    private Set<TagKey<T>> tags;

    @SuppressWarnings("unchecked")
    @Inject(method = "bindTags", at = @At("TAIL"))
    private void onBindTags(Collection<TagKey<T>> collection, CallbackInfo ci) {
        if (this.tags != null && !this.tags.isEmpty()) {
            this.tags = (Set<TagKey<T>>) vulkanmod$tagSetCache.intern(this.tags);
        }
    }
}
