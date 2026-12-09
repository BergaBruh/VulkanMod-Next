package net.vulkanmod.render.texture;

import com.mojang.blaze3d.platform.NativeImage;


final class SpriteInterpolationTight {
    private SpriteInterpolationTight() {}

    interface Memory {
        long pixels(NativeImage image);
        long size(NativeImage image);
    }

    public static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                                      int firstX, int firstY, int nextX, int nextY, double delta) {
        return SpriteInterpolationScalar.interpolate(source, output, width, height,
                firstX, firstY, nextX, nextY, delta);
    }

    static boolean interpolate(NativeImage[] source, NativeImage[] output, int width, int height,
                               int firstX, int firstY, int nextX, int nextY, double delta, Memory memory) {
        if (memory == null) {
            return false;
        }
        SpriteInterpolationScalar.Memory scalarMemory = memory instanceof SpriteInterpolationScalar.Memory direct
                ? direct
                : new SpriteInterpolationScalar.Memory() {
                    public long pixels(NativeImage image) {
                        return memory.pixels(image);
                    }
                    public long size(NativeImage image) {
                        return memory.size(image);
                    }
                };
        return SpriteInterpolationScalar.interpolate(source, output, width, height,
                firstX, firstY, nextX, nextY, delta, scalarMemory);
    }
}
