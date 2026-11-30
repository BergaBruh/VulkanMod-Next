package net.vulkanmod.compat;

import net.vulkanmod.platform.PlatformHelper;
import net.vulkanmod.platform.PlatformServices;

import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class CompatState {
    private static final Set<String> CORE_MOD_IDS = Set.of(
            "minecraft", "neoforge", "fml", "fabricloader", "fabric-api", "fabric", "java", "vulkanmod");

    private static volatile boolean externalModsPresent = true;
    private static volatile boolean detected = false;

    private CompatState() {
    }

    public static boolean compatActive() {
        ensureDetected();
        return externalModsPresent;
    }

    public static boolean soloMode() {
        return !compatActive();
    }

    private static void ensureDetected() {
        if (detected) {
            return;
        }
        synchronized (CompatState.class) {
            if (!detected) {
                externalModsPresent = computeExternalModsPresent();
                detected = true;
            }
        }
    }

    private static boolean computeExternalModsPresent() {
        try {
            List<PlatformHelper.LoadedModInfo> mods = PlatformServices.PLATFORM.getLoadedMods();
            if (mods.isEmpty()) {
                return true;
            }
            for (PlatformHelper.LoadedModInfo mod : mods) {
                if (mod.id() == null) {
                    continue;
                }
                String id = mod.id().toLowerCase(Locale.ROOT);
                if (!CORE_MOD_IDS.contains(id)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }
}
