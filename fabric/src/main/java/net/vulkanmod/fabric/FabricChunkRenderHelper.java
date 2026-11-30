package net.vulkanmod.fabric;

import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandlerRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.vulkanmod.platform.PlatformChunkRenderHelper;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public final class FabricChunkRenderHelper implements PlatformChunkRenderHelper {
    @Override
    public Object getModelData(BlockAndTintGetter region, BlockPos pos, BlockState state, BakedModel model) {
        return null;
    }

    @Override
    public Iterable<RenderType> getBlockRenderTypes(BakedModel model, BlockState state, RandomSource random,
                                                    Object modelData) {
        return List.of(ItemBlockRenderTypes.getChunkRenderType(state));
    }

    @Override
    public boolean useAmbientOcclusion(BakedModel model, BlockState state, Object modelData, RenderType renderType) {
        return model.useAmbientOcclusion();
    }

    @Override
    public List<BakedQuad> getQuads(BakedModel model, BlockState state, @Nullable Direction side, RandomSource random,
                                    Object modelData, RenderType renderType) {
        return model.getQuads(state, side, random);
    }

    @Override
    public FluidAppearance getFluidAppearance(FluidState fluidState, BlockAndTintGetter region, BlockPos pos) {
        FluidRenderHandler handler = FluidRenderHandlerRegistry.INSTANCE.get(fluidState.getType());
        if (handler != null) {
            TextureAtlasSprite[] sprites = handler.getFluidSprites(region, pos, fluidState);
            TextureAtlasSprite still = sprites.length > 0 ? sprites[0] : null;
            TextureAtlasSprite flowing = sprites.length > 1 ? sprites[1] : still;
            TextureAtlasSprite overlay = sprites.length > 2 ? sprites[2] : null;
            int rawColor = handler.getFluidColor(region, pos, fluidState);
            int argb = rawColor == -1 ? 0xFFFFFFFF : (0xFF000000 | (rawColor & 0x00FFFFFF));
            return new FluidAppearance(argb, still, flowing, overlay);
        }

        boolean isLava = fluidState.is(FluidTags.LAVA);
        var modelShaper = Minecraft.getInstance().getBlockRenderer().getBlockModelShaper();
        if (isLava) {
            TextureAtlasSprite still = modelShaper.getBlockModel(Blocks.LAVA.defaultBlockState()).getParticleIcon();
            TextureAtlasSprite flowing = ModelBakery.LAVA_FLOW.sprite();
            return new FluidAppearance(0xFFFFFFFF, still, flowing, null);
        }

        TextureAtlasSprite still = modelShaper.getBlockModel(Blocks.WATER.defaultBlockState()).getParticleIcon();
        TextureAtlasSprite flowing = ModelBakery.WATER_FLOW.sprite();
        TextureAtlasSprite overlay = ModelBakery.WATER_OVERLAY.sprite();
        int waterColor = 0xFF000000 | (BiomeColors.getAverageWaterColor(region, pos) & 0x00FFFFFF);
        return new FluidAppearance(waterColor, still, flowing, overlay);
    }
}
