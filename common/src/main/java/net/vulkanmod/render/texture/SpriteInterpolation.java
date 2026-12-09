package net.vulkanmod.render.texture;

import com.mojang.blaze3d.platform.NativeImage;


public final class SpriteInterpolation {
    private SpriteInterpolation() {}

    public static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                                      int firstX, int firstY, int nextX, int nextY, double delta) {
        return SpriteInterpolationScalar.interpolate(source, output, width, height,
                firstX, firstY, nextX, nextY, delta);
    }

    interface Memory extends SpriteInterpolationScalar.Memory, SpriteInterpolationTight.Memory {}

    static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                               int firstX, int firstY, int nextX, int nextY, double delta, Memory memory) {
        return SpriteInterpolationScalar.interpolate(source, output, width, height,
                firstX, firstY, nextX, nextY, delta, memory);
    }
}
