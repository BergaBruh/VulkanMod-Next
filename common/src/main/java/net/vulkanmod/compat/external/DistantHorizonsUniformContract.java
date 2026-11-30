package net.vulkanmod.compat.external;

public final class DistantHorizonsUniformContract {
    private DistantHorizonsUniformContract() {
    }

    public static boolean hasRequiredUniformValues(boolean dhProgram, float[] matrix, float[] modelOffset,
                                                  float[] cameraPos, float[] worldYOffset) {
        return matrix != null && matrix.length >= 16
                && modelOffset != null && modelOffset.length >= 3
                && (dhProgram || cameraPos != null && cameraPos.length >= 3)
                && worldYOffset != null && worldYOffset.length > 0;
    }

    public static boolean hasUnsupportedFrameUniform(float[] frameMod8) {
        return false;
    }
}
