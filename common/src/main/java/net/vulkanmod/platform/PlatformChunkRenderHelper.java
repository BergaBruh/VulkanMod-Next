package net.vulkanmod.platform;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public interface PlatformChunkRenderHelper {
    record FluidAppearance(int tintColor, TextureAtlasSprite still, TextureAtlasSprite flowing,
                           @Nullable TextureAtlasSprite overlay) {}

    Object getModelData(BlockAndTintGetter region, BlockPos pos, BlockState state, BakedModel model);

    Iterable<RenderType> getBlockRenderTypes(BakedModel model, BlockState state, RandomSource random, Object modelData);

    boolean useAmbientOcclusion(BakedModel model, BlockState state, Object modelData, RenderType renderType);

    List<BakedQuad> getQuads(BakedModel model, BlockState state, @Nullable Direction side, RandomSource random,
                             Object modelData, RenderType renderType);

    FluidAppearance getFluidAppearance(FluidState fluidState, BlockAndTintGetter region, BlockPos pos);
}
