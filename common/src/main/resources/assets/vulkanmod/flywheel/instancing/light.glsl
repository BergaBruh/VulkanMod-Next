#include "flywheel:internal/light_lut.glsl"

layout(std430, set = 0, binding = 5) restrict readonly buffer VulkanFlywheelLightLut {
    uint _flw_lightLut[];
};
layout(std430, set = 0, binding = 6) restrict readonly buffer VulkanFlywheelLightSections {
    uint _flw_lightSections[];
};

uint _flw_indexLut(uint index) {
    return _flw_lightLut[index];
}

uint _flw_indexLight(uint index) {
    return _flw_lightSections[index];
}
