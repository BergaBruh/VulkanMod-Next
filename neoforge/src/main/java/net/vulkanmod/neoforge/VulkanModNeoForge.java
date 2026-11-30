package net.vulkanmod.neoforge;

import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.gui.VOptionScreen;

import java.util.function.Supplier;

@Mod("vulkanmod")
public final class VulkanModNeoForge {
    public VulkanModNeoForge(IEventBus modEventBus, ModContainer modContainer) {
        Initializer.init(modContainer.getModInfo().getVersion().toString());
        modEventBus.addListener(this::onClientSetup);
        modContainer.registerExtensionPoint(IConfigScreenFactory.class,
                (Supplier<IConfigScreenFactory>) () ->
                        (container, parent) -> new VOptionScreen(Component.literal("VulkanMod Settings"), parent));
    }

    private void onClientSetup(FMLClientSetupEvent event) {
        Initializer.onClientSetup();
        event.enqueueWork(Initializer::onClientSetupWork);
    }
}
