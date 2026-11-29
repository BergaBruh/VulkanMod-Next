package net.vulkanmod.compat.external;

public final class DistantHorizonsDrawPathSmokeTest {
    private static int checks;

    public static void main(String[] args) {
        float[] matrix = new float[16];
        float[] offset = {0f, 0f, 0f};
        float[] yOffset = {0f};

        check(DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, offset, null, yOffset),
                "DH accepts draws without uCameraPos");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(false, matrix, offset, null, yOffset),
                "legacy draws still require uCameraPos");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, new float[15], offset, null, yOffset),
                "short matrix rejected");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, null, null, yOffset),
                "missing model offset rejected");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, offset, null, null),
                "missing world Y offset rejected");
        check(!DistantHorizonsUniformContract.hasUnsupportedFrameUniform(null), "DH 2.4.2 layout accepted");
        check(!DistantHorizonsUniformContract.hasUnsupportedFrameUniform(new float[] {0f}), "DH 3.3.x layout with uFrameMod8 accepted");
        System.out.println("DistantHorizonsDrawPathSmokeTest: " + checks + " checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
