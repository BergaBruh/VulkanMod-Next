package net.vulkanmod.compat.voxy;

import java.util.List;

public final class VoxyVersionSupport {
    public static final List<String> SUPPORTED_PREFIXES = List.of(
            "0.2.9-alpha", "0.2.15-beta", "0.2.16-beta", "0.2.19");

    private VoxyVersionSupport() {
    }

    public static boolean supported(String version) {
        if (version == null || version.isBlank()) {
            return false;
        }
        String normalized = version.trim();
        return SUPPORTED_PREFIXES.stream().anyMatch(normalized::startsWith);
    }
}
