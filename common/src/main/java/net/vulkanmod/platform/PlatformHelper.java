package net.vulkanmod.platform;

import com.mojang.datafixers.util.Pair;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

public interface PlatformHelper {
    record LoadedModInfo(String id, String displayName, String version) {}

    String getLoaderName();

    String getLoaderVersion();

    boolean isModLoaded(String modId);

    String getModVersion(String modId);

    List<LoadedModInfo> getLoadedMods();

    Path getConfigDir();

    void registerClientTickPost(Runnable listener);

    void postRegisterShaders(ResourceProvider provider,
                             List<Pair<ShaderInstance, Consumer<ShaderInstance>>> shaderList);
}
