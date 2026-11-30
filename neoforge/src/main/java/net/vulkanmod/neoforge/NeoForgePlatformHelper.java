package net.vulkanmod.neoforge;

import com.mojang.datafixers.util.Pair;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.neoforged.fml.ModList;
import net.neoforged.fml.ModLoader;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.vulkanmod.platform.PlatformHelper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class NeoForgePlatformHelper implements PlatformHelper {
    @Override
    public String getLoaderName() {
        return "NeoForge";
    }

    @Override
    public String getLoaderVersion() {
        return getModVersion("neoforge");
    }

    @Override
    public boolean isModLoaded(String modId) {
        if (modId == null) return false;
        ModList modList = ModList.get();
        return modList != null && modList.isLoaded(modId);
    }

    @Override
    public String getModVersion(String modId) {
        if (modId == null) return "UNKNOWN";
        ModList modList = ModList.get();
        if (modList == null) return "UNKNOWN";
        return modList.getModContainerById(modId)
                .map(container -> container.getModInfo().getVersion().toString())
                .orElse("UNKNOWN");
    }

    @Override
    public List<LoadedModInfo> getLoadedMods() {
        ModList modList = ModList.get();
        if (modList == null) return List.of();
        List<LoadedModInfo> mods = new ArrayList<>();
        for (var mod : modList.getMods()) {
            mods.add(new LoadedModInfo(mod.getModId(), mod.getDisplayName(), mod.getVersion().toString()));
        }
        return List.copyOf(mods);
    }

    @Override
    public Path getConfigDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    @Override
    public void registerClientTickPost(Runnable listener) {
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> listener.run());
    }

    @Override
    public void postRegisterShaders(ResourceProvider provider,
                                    List<Pair<ShaderInstance, Consumer<ShaderInstance>>> shaderList) {
        ModLoader.postEvent(new RegisterShadersEvent(provider, shaderList));
    }
}
