package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.core.SectionPos;
import java.util.Map;

public final class VulkanFlywheelLightLutSmokeTest {
    public static void main(String[] args) {
        long a = SectionPos.asLong(-3, 2, 5), b = SectionPos.asLong(4, 2, -6);
        int[] lut = VulkanFlywheelLightLut.build(Map.of(a, 1, b, 0));
        if (lookup(lut, -3, 2, 5) != 2 || lookup(lut, 4, 2, -6) != 1
                || lookup(lut, 0, 2, 0) != 0 || lookup(VulkanFlywheelLightLut.build(Map.of()), 0, 0, 0) != 0)
            throw new AssertionError("Flywheel light LUT ABI");
    }

    private static int lookup(int[] words, int x, int y, int z) {
        int base = 0;
        for (int coord : new int[]{y, x, z}) {
            int offset = coord - words[base];
            if (offset < 0 || offset >= words[base + 1]) return 0;
            base = words[base + 2 + offset];
            if (base == 0) return 0;
        }
        return base;
    }
}
