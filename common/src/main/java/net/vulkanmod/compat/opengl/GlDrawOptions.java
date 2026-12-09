package net.vulkanmod.compat.opengl;

public final class GlDrawOptions {
    private static final String PRESERVE_LEGACY_PROPERTY = "vulkanmod.compat.glDraw.preserveLegacyBridge";
    private static final String DEBUG_PROPERTY = "vulkanmod.compat.glDraw.debug";

    private static final boolean PRESERVE_LEGACY_BRIDGE =
            Boolean.parseBoolean(System.getProperty(PRESERVE_LEGACY_PROPERTY, "true"));
    private static final boolean DEBUG =
            Boolean.parseBoolean(System.getProperty(DEBUG_PROPERTY, "false"));

    private GlDrawOptions() {
    }

    public static boolean shouldPreserveLegacyBridge() {
        return PRESERVE_LEGACY_BRIDGE;
    }

    public static boolean debugDrawContracts() {
        return DEBUG;
    }
}
