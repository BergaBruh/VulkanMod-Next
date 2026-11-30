package net.vulkanmod.platform;

import com.mojang.datafixers.util.Pair;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.function.Consumer;

public final class PlatformServices {
    public static final PlatformHelper PLATFORM = load(PlatformHelper.class, new FallbackPlatformHelper());
    public static final PlatformChunkRenderHelper CHUNK_RENDER =
            load(PlatformChunkRenderHelper.class, new FallbackChunkRenderHelper());

    private PlatformServices() {
    }

    private static <T> T load(Class<T> serviceType, T fallback) {
        return ServiceLoader.load(serviceType, PlatformServices.class.getClassLoader())
                .findFirst()
                .orElse(fallback);
    }

    private static final class FallbackPlatformHelper implements PlatformHelper {
        @Override
        public String getLoaderName() {
            return "Unknown";
        }

        @Override
        public String getLoaderVersion() {
            return "Unknown";
        }

        @Override
        public boolean isModLoaded(String modId) {
            return false;
        }

        @Override
        public String getModVersion(String modId) {
            return "UNKNOWN";
        }

        @Override
        public List<LoadedModInfo> getLoadedMods() {
            return List.of();
        }

        @Override
        public Path getConfigDir() {
            return Path.of("config");
        }

        @Override
        public void registerClientTickPost(Runnable listener) {
        }

        @Override
        public void postRegisterShaders(ResourceProvider provider,
                                        List<Pair<ShaderInstance, Consumer<ShaderInstance>>> shaderList) {
        }
    }

    private static final class FallbackChunkRenderHelper implements PlatformChunkRenderHelper {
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
        public List<BakedQuad> getQuads(BakedModel model, BlockState state, @Nullable Direction side,
                                        RandomSource random, Object modelData, RenderType renderType) {
            return model.getQuads(state, side, random);
        }

        @Override
        public FluidAppearance getFluidAppearance(FluidState fluidState, BlockAndTintGetter region, BlockPos pos) {
            return new FluidAppearance(0xFFFFFFFF, null, null, null);
        }
    }
}
