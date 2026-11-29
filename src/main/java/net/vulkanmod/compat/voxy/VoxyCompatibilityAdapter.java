package net.vulkanmod.compat.voxy;

import net.vulkanmod.Initializer;
import net.vulkanmod.compat.CompatAdapter;
import net.vulkanmod.compat.CompatDetector;
import net.vulkanmod.compat.CompatMode;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;

import java.util.List;

public final class VoxyCompatibilityAdapter implements CompatAdapter {
    public static final String MOD_ID = "voxy";
    public static final String ENABLE_PROPERTY = "vulkanmod.compat.voxy";

    private static final List<String> MOD_IDS = List.of(MOD_ID, "voxy-neoforge", "voxyneoforge");
    private static final List<String> ADDON_IDS = List.of(
            "lod-server-support", "voxy-extra", "voxy_worldgen_v2", "voxyworldgenv2", "voxyseedgen", "chunksmith");
    private static final String ROXY_MOD_ID = "roxy";
    private static volatile boolean active;

    public static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    public static boolean active() {
        return active;
    }

    public static boolean isRoxyDetected() {
        return CompatDetector.isModLoaded(ROXY_MOD_ID);
    }

    public static String loadedModId() {
        for (String id : MOD_IDS) {
            if (CompatDetector.isModLoaded(id)) {
                return id;
            }
        }
        return null;
    }

    public static List<String> detectedAddons() {
        return ADDON_IDS.stream().filter(CompatDetector::isModLoaded).toList();
    }

    @Override
    public String getModId() {
        return MOD_ID;
    }

    @Override
    public String getDisplayName() {
        return "Voxy LOD";
    }

    @Override
    public boolean isAvailable() {
        String loaded = loadedModId();
        return loaded != null && enabled() && ExternalRenderPathSupport.isExternalLodBridgeEnabled()
                && VoxyVersionSupport.supported(CompatDetector.getModVersion(loaded));
    }

    @Override
    public void init() {
        if (isRoxyDetected()) {
            Initializer.LOGGER.warn(
                    "Roxy detected ({}): Roxy requires Sodium >= 0.6.13 which is incompatible with VulkanMod, "
                            + "and Voxy MDICSectionRenderer requires OpenGL 4.6 compute/SSBO/indirect draws "
                            + "(glMultiDrawElementsIndirectCountARB/glDispatchCompute) not yet implemented in VulkanMod",
                    CompatDetector.getModVersion(ROXY_MOD_ID));
        }
        String loaded = loadedModId();
        if (loaded == null) {
            return;
        }
        String version = CompatDetector.getModVersion(loaded);
        if (!VoxyVersionSupport.supported(version)) {
            Initializer.LOGGER.warn("Voxy {} is not in the tested version list; LOD bridge stays disabled", version);
        } else if (!enabled()) {
            Initializer.LOGGER.info("Voxy found; add -D{}=true and -D{}=experimental to enable the Vulkan LOD bridge",
                    ENABLE_PROPERTY, ExternalRenderPathSupport.MODE_PROPERTY);
        } else if (!ExternalRenderPathSupport.isExternalLodBridgeEnabled()) {
            Initializer.LOGGER.info("Voxy found; set -D{}=experimental to enable the Vulkan LOD bridge",
                    ExternalRenderPathSupport.MODE_PROPERTY);
        } else if (isAvailable()) {
            onEnable();
        }
    }

    @Override
    public void onEnable() {
        if (active || !isAvailable()) {
            return;
        }
        String owner = RenderPathOwnership.getPathOwner(RenderPath.LOD_TERRAIN);
        if (!"minecraft".equals(owner) && !MOD_IDS.contains(owner)) {
            Initializer.LOGGER.warn("LOD path is already owned by {}; Voxy bridge not enabled", owner);
            return;
        }
        RenderPathOwnership.assignOwnership(RenderPath.LOD_TERRAIN, MOD_ID, CompatMode.OBSERVE);
        active = true;
        Initializer.LOGGER.info("Voxy LOD bridge armed (unverified) for {} with addons {}",
                CompatDetector.getModVersion(loadedModId()), detectedAddons());
    }

    @Override
    public void onDisable() {
        active = false;
        if (MOD_IDS.contains(RenderPathOwnership.getPathOwner(RenderPath.LOD_TERRAIN))) {
            RenderPathOwnership.releaseOwnership(RenderPath.LOD_TERRAIN, MOD_ID);
            ExternalTerrainRenderBridge.clearBuffers();
        }
    }
}
