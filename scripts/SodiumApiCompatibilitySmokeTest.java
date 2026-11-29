import net.caffeinemc.mods.sodium.api.memory.MemoryIntrinsics;
import net.caffeinemc.mods.sodium.api.util.ColorABGR;
import net.caffeinemc.mods.sodium.api.util.ColorARGB;
import net.caffeinemc.mods.sodium.api.util.ColorMixer;
import net.caffeinemc.mods.sodium.api.util.ColorU8;
import net.caffeinemc.mods.sodium.api.util.NormI8;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.ColorAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.LightAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.NormalAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.OverlayAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.PositionAttribute;
import net.caffeinemc.mods.sodium.api.vertex.attributes.common.TextureAttribute;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

public final class SodiumApiCompatibilitySmokeTest {
    private static int checks;

    public static void main(String[] args) {
        check(ColorU8.normalizedFloatToByte(0.0f) == 0, "ColorU8 0.0 -> 0");
        check(ColorU8.normalizedFloatToByte(1.0f) == 255, "ColorU8 1.0 -> 255");
        check(ColorU8.normalizedFloatToByte(1.5f) == 255, "ColorU8 clamped high");
        check(ColorU8.normalizedFloatToByte(-0.5f) == 0, "ColorU8 clamped low");
        check(Math.abs(ColorU8.byteToNormalizedFloat(255) - 1.0f) < 1e-6f, "ColorU8 255 -> 1.0");

        int abgr = ColorABGR.pack(10, 20, 30, 40);
        check(ColorABGR.unpackRed(abgr) == 10, "ColorABGR red");
        check(ColorABGR.unpackGreen(abgr) == 20, "ColorABGR green");
        check(ColorABGR.unpackBlue(abgr) == 30, "ColorABGR blue");
        check(ColorABGR.unpackAlpha(abgr) == 40, "ColorABGR alpha");
        check(ColorABGR.unpackAlpha(ColorABGR.pack(1, 2, 3)) == 255, "ColorABGR default alpha");
        check(ColorABGR.unpackAlpha(ColorABGR.pack(0.0f, 0.0f, 0.0f, 1.0f)) == 255, "ColorABGR float pack alpha");
        check(ColorABGR.unpackAlpha(ColorABGR.withAlpha(abgr, 0.5f)) == 128, "ColorABGR float withAlpha");
        check(ColorABGR.unpackAlpha(ColorABGR.withAlpha(abgr, 99)) == 99, "ColorABGR int withAlpha");
        check(ColorABGR.mulComponent(200, 0.5f) == 100, "ColorABGR mulComponent");

        int argb = ColorARGB.pack(10, 20, 30, 40);
        check(ColorARGB.unpackAlpha(argb) == 40, "ColorARGB alpha");
        check(ColorARGB.unpackRed(argb) == 10, "ColorARGB red");
        check(ColorARGB.unpackGreen(argb) == 20, "ColorARGB green");
        check(ColorARGB.unpackBlue(argb) == 30, "ColorARGB blue");
        check(ColorARGB.toABGR(argb) == abgr, "ColorARGB toABGR roundtrip");
        check(ColorARGB.fromABGR(abgr) == argb, "ColorARGB fromABGR roundtrip");
        check(ColorARGB.toABGR(argb, 200) == ColorABGR.withAlpha(abgr, 200), "ColorARGB toABGR alpha override");
        check(ColorARGB.unpackAlpha(ColorARGB.withAlpha(argb, 77)) == 77, "ColorARGB withAlpha");
        check(ColorARGB.unpackRed(ColorARGB.mulRGB(argb, 0.5f)) == 5, "ColorARGB mulRGB red");
        check(ColorARGB.unpackAlpha(ColorARGB.mulRGB(argb, 0.5f)) == 40, "ColorARGB mulRGB preserves alpha");

        check(ColorMixer.mix(0xFF000000, 0xFFFEFEFE) == 0xFF7F7F7F, "ColorMixer mix 2");
        check(ColorMixer.mix(0x00000000, 0x04040404, 0x08080808, 0x0C0C0C0C) == 0x06060606, "ColorMixer mix 4");
        check(ColorMixer.mulSingleWithoutAlpha(ColorABGR.pack(200, 100, 50, 77), ColorABGR.pack(255, 0, 255, 1))
                == ColorABGR.pack(200, 0, 50, 77), "ColorMixer mulSingleWithoutAlpha");

        int packedNorm = NormI8.pack(new Vector3f(0.0f, 1.0f, -1.0f));
        check(Math.abs(NormI8.unpackX(packedNorm)) < 1e-6f, "NormI8 x");
        check(Math.abs(NormI8.unpackY(packedNorm) - 1.0f) < 1e-6f, "NormI8 y");
        check(Math.abs(NormI8.unpackZ(packedNorm) + 1.0f) < 1e-6f, "NormI8 z");
        check(NormI8.pack(0.0f, 1.0f, -1.0f) == packedNorm, "NormI8 float overload");

        try (MemoryStack stack = MemoryStack.stackPush()) {
            long src = stack.nmalloc(4, 36);
            long dst = stack.nmalloc(4, 36);
            PositionAttribute.put(src, 1.5f, -2.5f, 3.25f);
            ColorAttribute.set(src + 12, abgr);
            TextureAttribute.put(src + 16, 0.25f, 0.75f);
            OverlayAttribute.set(src + 24, 0x000A0000);
            LightAttribute.set(src + 28, 0x00F000F0);
            NormalAttribute.set(src + 32, packedNorm);

            MemoryIntrinsics.copyMemory(src, dst, 36);
            check(Float.compare(MemoryUtil.memGetFloat(dst), 1.5f) == 0, "PositionAttribute x");
            check(Float.compare(MemoryUtil.memGetFloat(dst + 4), -2.5f) == 0, "PositionAttribute y");
            check(Float.compare(MemoryUtil.memGetFloat(dst + 8), 3.25f) == 0, "PositionAttribute z");
            check(MemoryUtil.memGetInt(dst + 12) == abgr, "ColorAttribute");
            check(Float.compare(MemoryUtil.memGetFloat(dst + 16), 0.25f) == 0, "TextureAttribute u");
            check(Float.compare(MemoryUtil.memGetFloat(dst + 20), 0.75f) == 0, "TextureAttribute v");
            check(MemoryUtil.memGetInt(dst + 24) == 0x000A0000, "OverlayAttribute");
            check(MemoryUtil.memGetInt(dst + 28) == 0x00F000F0, "LightAttribute");
            check(MemoryUtil.memGetInt(dst + 32) == packedNorm, "NormalAttribute");
        }

        System.out.println("SodiumApiCompatibilitySmokeTest: " + checks + " checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}
