package net.vulkanmod.fabric;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.vulkanmod.Initializer;

public final class VulkanModFabric implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        String version = FabricLoader.getInstance()
                .getModContainer("vulkanmod")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .orElse(null);

        Initializer.init(version);
        Initializer.onClientSetup();
        Initializer.onClientSetupWork();
    }
}
