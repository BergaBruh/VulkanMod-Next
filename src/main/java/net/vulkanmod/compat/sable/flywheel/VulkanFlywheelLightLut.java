package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.backend.engine.LightLut;

import java.util.Map;

final class VulkanFlywheelLightLut {
    static int[] build(Map<Long, Integer> sections) {
        var lut = new LightLut();
        sections.forEach(lut::add);
        int[] words = lut.flatten().toIntArray();
        return words.length < 2 ? new int[2] : words;
    }
}
