package net.vulkanmod.compat;

import net.vulkanmod.compat.dh.DistantHorizonsCompatibilityAdapter;
import net.vulkanmod.compat.sable.SableCompatibilityAdapter;
import net.vulkanmod.compat.voxy.VoxyCompatibilityAdapter;

public final class CompatBootstrap {
    private static boolean initialized;

    private CompatBootstrap() {
    }

    public static void init() {
        if (initialized) {
            return;
        }

        initialized = true;

        if (CompatState.soloMode()) {
            return;
        }

        CompatAdapterRegistry.register(new SableCompatibilityAdapter());
        CompatAdapterRegistry.register(new VoxyCompatibilityAdapter());
        CompatAdapterRegistry.register(new DistantHorizonsCompatibilityAdapter());
        registerRenderPathClaims("/assets/vulkanmod/compat/hud_path_claim_mod_ids.txt");
    }

    private static void registerRenderPathClaims(String resourcePath) {
        for (String modId : CompatMods.loadLines(resourcePath)) {
            CompatAdapterRegistry.register(new RenderPathClaimAdapter(modId, modId));
        }
    }
}
