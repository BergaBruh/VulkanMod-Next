package net.vulkanmod.compat.dh;

import net.vulkanmod.Initializer;
import net.vulkanmod.compat.CompatAdapter;
import net.vulkanmod.compat.CompatDetector;
import net.vulkanmod.compat.CompatMode;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;

import java.util.List;

public final class DistantHorizonsCompatibilityAdapter implements CompatAdapter {
    public static final String MOD_ID = "distanthorizons";
    public static final String ENABLE_PROPERTY = "vulkanmod.compat.distanthorizons";

    private static final List<String> MOD_IDS = List.of(MOD_ID, "distant-horizons");
    private static final List<String> ADDON_IDS = List.of(
            "dhturbo", "turbo-for-distant-horizons", "vista-dh-shader-feed-fix", "dh-polygon-fix");
    private static final List<String> CONFLICT_IDS = List.of("dhvulkanmod", "distant-horizons-vulkanmod");
    private static volatile boolean active;

    public static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLE_PROPERTY, "false"));
    }

    public static boolean active() {
        return active;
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

    public static List<String> conflictingAddons() {
        return CONFLICT_IDS.stream().filter(CompatDetector::isModLoaded).toList();
    }

    @Override
    public String getModId() {
        return MOD_ID;
    }

    @Override
    public String getDisplayName() {
        return "Distant Horizons LOD";
    }

    @Override
    public boolean isAvailable() {
        String loaded = loadedModId();
        return loaded != null && enabled() && ExternalRenderPathSupport.isExternalLodBridgeEnabled()
                && DistantHorizonsVersionSupport.supported(CompatDetector.getModVersion(loaded))
                && conflictingAddons().isEmpty();
    }

    @Override
    public void init() {
        String loaded = loadedModId();
        if (loaded == null) {
            return;
        }
        String version = CompatDetector.getModVersion(loaded);
        List<String> conflicts = conflictingAddons();
        if (!conflicts.isEmpty()) {
            Initializer.LOGGER.warn("Distant Horizons Vulkan bridge conflicts with {}; LOD bridge stays disabled", conflicts);
        } else if (DistantHorizonsVersionSupport.hasStructuralMismatch(version)) {
            Initializer.LOGGER.warn("Distant Horizons {} uses a 14-byte LOD vertex format (bridge requires 16); LOD bridge stays disabled", version);
        } else if (!DistantHorizonsVersionSupport.supported(version)) {
            Initializer.LOGGER.warn("Distant Horizons {} is not in the tested version list; LOD bridge stays disabled", version);
        } else if (!enabled()) {
            Initializer.LOGGER.info("Distant Horizons found; add -D{}=true and -D{}=experimental to enable the Vulkan LOD bridge",
                    ENABLE_PROPERTY, ExternalRenderPathSupport.MODE_PROPERTY);
        } else if (!ExternalRenderPathSupport.isExternalLodBridgeEnabled()) {
            Initializer.LOGGER.info("Distant Horizons found; set -D{}=experimental to enable the Vulkan LOD bridge",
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
            Initializer.LOGGER.warn("LOD path is already owned by {}; Distant Horizons bridge not enabled", owner);
            return;
        }
        RenderPathOwnership.assignOwnership(RenderPath.LOD_TERRAIN, MOD_ID, CompatMode.OBSERVE);
        active = true;
        Initializer.LOGGER.info("Distant Horizons LOD bridge armed (structurally matched, runtime unverified) for {} with addons {}",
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
