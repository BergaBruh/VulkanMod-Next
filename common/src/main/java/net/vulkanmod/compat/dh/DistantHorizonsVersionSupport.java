package net.vulkanmod.compat.dh;

import java.util.List;

public final class DistantHorizonsVersionSupport {
    // 2.4.2-b, 3.3.2, and 3.3.3 all use a 16-byte LOD vertex layout matching CustomVertexFormat.EXTERNAL_LOD.
    public static final List<String> SUPPORTED_PREFIXES = List.of("2.4.2-b", "3.3.2", "3.3.3");
    private static final List<String> STRUCTURAL_MISMATCH_PREFIXES = List.of();

    private DistantHorizonsVersionSupport() {
    }

    public static boolean supported(String version) {
        if (version == null || version.isBlank()) {
            return false;
        }
        String normalized = version.trim();
        return SUPPORTED_PREFIXES.stream().anyMatch(normalized::startsWith);
    }

    public static boolean hasStructuralMismatch(String version) {
        if (version == null) {
            return false;
        }
        String normalized = version.trim();
        return STRUCTURAL_MISMATCH_PREFIXES.stream().anyMatch(normalized::startsWith);
    }
}
