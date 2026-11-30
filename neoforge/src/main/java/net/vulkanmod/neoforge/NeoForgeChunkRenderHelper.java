package net.vulkanmod.neoforge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.common.util.TriState;
import net.vulkanmod.platform.PlatformChunkRenderHelper;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public final class NeoForgeChunkRenderHelper implements PlatformChunkRenderHelper {
    @Override
    public Object getModelData(BlockAndTintGetter region, BlockPos pos, BlockState state, BakedModel model) {
        ModelData modelData = ModelData.EMPTY;
        if (state.hasBlockEntity() && region != null) {
            BlockEntity blockEntity = region.getBlockEntity(pos);
            if (blockEntity != null) {
                modelData = blockEntity.getModelData();
            }
        }
        return model.getModelData(region, pos, state, modelData);
    }

    @Override
    public Iterable<RenderType> getBlockRenderTypes(BakedModel model, BlockState state, RandomSource random,
                                                    Object modelData) {
        return model.getRenderTypes(state, random, asModelData(modelData));
    }

    @Override
    public boolean useAmbientOcclusion(BakedModel model, BlockState state, Object modelData, RenderType renderType) {
        TriState ambientOcclusion = model.useAmbientOcclusion(state, asModelData(modelData), renderType);
        return ambientOcclusion.isDefault() ? model.useAmbientOcclusion() : ambientOcclusion.isTrue();
    }

    @Override
    public List<BakedQuad> getQuads(BakedModel model, BlockState state, @Nullable Direction side, RandomSource random,
                                    Object modelData, RenderType renderType) {
        return model.getQuads(state, side, random, asModelData(modelData), renderType);
    }

    @Override
    public FluidAppearance getFluidAppearance(FluidState fluidState, BlockAndTintGetter region, BlockPos pos) {
        IClientFluidTypeExtensions extensions = IClientFluidTypeExtensions.of(fluidState);
        int color = extensions.getTintColor(fluidState, region, pos);

        var atlas = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS);
        var still = atlas.apply(extensions.getStillTexture(fluidState, region, pos));
        var flowing = atlas.apply(extensions.getFlowingTexture(fluidState, region, pos));
        var overlayLocation = extensions.getOverlayTexture(fluidState, region, pos);
        var overlay = overlayLocation != null ? atlas.apply(overlayLocation) : null;
        return new FluidAppearance(color, still, flowing, overlay);
    }

    private static ModelData asModelData(Object modelData) {
        return modelData instanceof ModelData data ? data : ModelData.EMPTY;
    }
}
