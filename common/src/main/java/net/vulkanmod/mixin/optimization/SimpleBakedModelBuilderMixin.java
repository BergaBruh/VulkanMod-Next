package net.vulkanmod.mixin.optimization;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.core.Direction;
import net.vulkanmod.render.model.quad.DeduplicatableQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Deduplicates finalized BakedQuad vertex arrays only when quads are committed to a SimpleBakedModel.
 * Doing this after baking avoids aliasing fresh vertex arrays that NeoForge FaceBakery, IQuadTransformer,
 * or mod quad cloners (such as Create's BakedQuadHelper.clone) mutate in place right after BakedQuad.<init>.
 */
@Mixin(SimpleBakedModel.Builder.class)
public abstract class SimpleBakedModelBuilderMixin {

    @Inject(method = "addCulledFace", at = @At("HEAD"))
    private void vulkanmod$deduplicateCulledQuad(Direction facing, BakedQuad quad,
                                                 CallbackInfoReturnable<SimpleBakedModel.Builder> cir) {
        if (quad instanceof DeduplicatableQuad deduplicatable) {
            deduplicatable.vulkanmod$deduplicateVertices();
        }
    }

    @Inject(method = "addUnculledFace", at = @At("HEAD"))
    private void vulkanmod$deduplicateUnculledQuad(BakedQuad quad,
                                                   CallbackInfoReturnable<SimpleBakedModel.Builder> cir) {
        if (quad instanceof DeduplicatableQuad deduplicatable) {
            deduplicatable.vulkanmod$deduplicateVertices();
        }
    }
}
