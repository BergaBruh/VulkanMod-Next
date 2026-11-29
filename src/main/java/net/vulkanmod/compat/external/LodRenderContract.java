package net.vulkanmod.compat.external;

import java.util.List;

/** Contract of the external LOD draw path shared by the Voxy/DH bridge. */
public final class LodRenderContract {
    public static final int TRIANGLES = 0x0004;             // GL_TRIANGLES
    public static final int UNSIGNED_SHORT = 0x1403;        // GL_UNSIGNED_SHORT
    public static final int UNSIGNED_INT = 0x1405;          // GL_UNSIGNED_INT
    public static final int VERTEX_SIZE_BYTES = 16;

    public static final List<String> REQUIRED_UNIFORMS = List.of(
            "uCombinedMatrix", "uModelOffset", "uCameraPos", "uWorldYOffset");

    private LodRenderContract() {
    }

    public static boolean supportedMode(int glMode) {
        return glMode == TRIANGLES;
    }

    public static boolean supportedIndexType(int glType) {
        return glType == UNSIGNED_SHORT || glType == UNSIGNED_INT;
    }

    public static int indexSizeBytes(int glType) {
        return glType == UNSIGNED_SHORT ? Short.BYTES : glType == UNSIGNED_INT ? Integer.BYTES : 0;
    }

    public static int vertexCount(int glBufferBytes) {
        return glBufferBytes >= 0 ? glBufferBytes / VERTEX_SIZE_BYTES : 0;
    }
}
