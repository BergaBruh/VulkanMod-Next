package net.vulkanmod.mixin.render.block;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.Direction;
import net.vulkanmod.render.model.quad.BakedQuadDeduplicator;
import net.vulkanmod.render.model.quad.DeduplicatableQuad;
import net.vulkanmod.render.model.quad.ModelQuadFlags;
import net.vulkanmod.render.model.quad.QuadView;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import static net.vulkanmod.render.model.quad.ModelQuad.VERTEX_SIZE;

@Mixin(BakedQuad.class)
public class BakedQuadM implements QuadView, DeduplicatableQuad {

    @Shadow @Final @Mutable protected int[] vertices;
    @Shadow @Final protected Direction direction;
    @Shadow @Final protected int tintIndex;
    @Unique private int flags;

    @Inject(method = "<init>+", at = @At("RETURN"), remap = false)
    private void onInit(CallbackInfo ci) {
        vulkanmod$updateFlags();
    }

    @Override
    public void vulkanmod$deduplicateVertices() {
        if (this.vertices != null) {
            this.vertices = BakedQuadDeduplicator.deduplicateVertices(this.vertices);
            vulkanmod$updateFlags();
        }
    }

    @Unique
    private void vulkanmod$updateFlags() {
        if (this.vertices != null && this.direction != null && this.vertices.length >= 4 * VERTEX_SIZE) {
            this.flags = ModelQuadFlags.getQuadFlags(this.vertices, this.direction);
        } else {
            this.flags = 0;
        }
    }

    @Override
    public int getFlags() {
        return flags;
    }

    @Override
    public float getX(int idx) {
        return Float.intBitsToFloat(this.vertices[vertexOffset(idx) + 0]);
    }

    @Override
    public float getY(int idx) {
        return Float.intBitsToFloat(this.vertices[vertexOffset(idx) + 1]);
    }

    @Override
    public float getZ(int idx) {
        return Float.intBitsToFloat(this.vertices[vertexOffset(idx) + 2]);
    }

    @Override
    public int getColor(int idx) {
        return this.vertices[vertexOffset(idx) + 3];
    }

    @Override
    public float getU(int idx) {
        return Float.intBitsToFloat(this.vertices[vertexOffset(idx) + 4]);
    }

    @Override
    public float getV(int idx) {
        return Float.intBitsToFloat(this.vertices[vertexOffset(idx) + 5]);
    }

    @Override
    public int getColorIndex() {
        return this.tintIndex;
    }

    @Override
    public Direction getFacingDirection() {
        return this.direction;
    }

    @Override
    public boolean isTinted() {
        return this.tintIndex != -1;
    }

    private static int vertexOffset(int vertexIndex) {
        return vertexIndex * VERTEX_SIZE;
    }
}
