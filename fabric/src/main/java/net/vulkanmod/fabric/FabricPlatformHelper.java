package net.vulkanmod.fabric;

import com.mojang.datafixers.util.Pair;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.vulkanmod.platform.PlatformHelper;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

public final class FabricPlatformHelper implements PlatformHelper {
    @Override
    public String getLoaderName() {
        return "Fabric";
    }

    @Override
    public String getLoaderVersion() {
        return FabricLoader.getInstance()
                .getModContainer("fabricloader")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("Unknown");
    }

    @Override
    public boolean isModLoaded(String modId) {
        return modId != null && FabricLoader.getInstance().isModLoaded(modId);
    }

    @Override
    public String getModVersion(String modId) {
        if (modId == null) return "UNKNOWN";
        return FabricLoader.getInstance()
                .getModContainer(modId)
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse("UNKNOWN");
    }

    @Override
    public List<LoadedModInfo> getLoadedMods() {
        return FabricLoader.getInstance().getAllMods().stream()
                .map(mod -> new LoadedModInfo(
                        mod.getMetadata().getId(),
                        mod.getMetadata().getName(),
                        mod.getMetadata().getVersion().getFriendlyString()))
                .toList();
    }

    @Override
    public Path getConfigDir() {
        return FabricLoader.getInstance().getConfigDir();
    }

    @Override
    public void registerClientTickPost(Runnable listener) {
        ClientTickEvents.END_CLIENT_TICK.register(client -> listener.run());
    }

    @Override
    public void postRegisterShaders(ResourceProvider provider,
                                    List<Pair<ShaderInstance, Consumer<ShaderInstance>>> shaderList) {
        // Fabric shaders are registered through vanilla / Fabric ResourceLoader paths.
    }
}
