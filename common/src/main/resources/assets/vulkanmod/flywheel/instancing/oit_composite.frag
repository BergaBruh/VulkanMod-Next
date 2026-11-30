#include "vulkanmod:instancing/frame.glsl"
#include "vulkanmod:instancing/oit.glsl"

layout(location = 0) out vec4 _flw_outputColor;

// Resolves the accumulated OIT buffers into the main target. Emitted alpha is the total
// transmittance complement so later blending sees a sane alpha, and gl_FragDepth records the
// nearest transparent surface for anything drawn afterwards.
void main() {
    vec4 texel = texelFetch(_vkm_accumulate, ivec2(gl_FragCoord.xy), 0);
    if (texel.a < 1e-5) {
        discard;
    }
    float totalTransmittance = total_transmittance();
    float minDepth = -texelFetch(_vkm_depthRange, ivec2(gl_FragCoord.xy), 0).r;
    gl_FragDepth = _vkm_ndcDepth(minDepth);
    // A dense stack can drive alpha to the discard threshold; dividing by it would produce NaN and
    // paint the surface black, so clamp the divisor instead.
    _flw_outputColor = vec4(texel.rgb / max(texel.a, 1e-5), 1.0 - totalTransmittance);
}
