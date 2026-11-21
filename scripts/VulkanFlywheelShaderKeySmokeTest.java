package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.resources.ResourceLocation;

public final class VulkanFlywheelShaderKeySmokeTest {
    public static void main(String[] args) {
        var flat = ResourceLocation.parse("flywheel:light/flat.glsl");
        var smooth = ResourceLocation.parse("flywheel:light/smooth.glsl");
        var a = new VulkanFlywheelDraws.ShaderKey(null, null, null, null, null, flat, false, false);
        var b = new VulkanFlywheelDraws.ShaderKey(null, null, null, null, null, smooth, false, false);
        var c = new VulkanFlywheelDraws.ShaderKey(null, null, null, null, null, flat, true, false);
        var d = new VulkanFlywheelDraws.ShaderKey(null, null, null, null, null, flat, false, true);
        if (a.equals(b) || a.equals(c) || a.equals(d)
                || !a.equals(new VulkanFlywheelDraws.ShaderKey(null, null, null, null, null, flat, false, false))) {
            throw new AssertionError("Shader variants must have distinct cache keys");
        }
    }
}
