#include "vulkanmod:instancing/frame.glsl"
#include "vulkanmod:instancing/oit.glsl"

// Reconstructs depth for the accumulated transparent surfaces and writes it into the main depth
// buffer, so anything drawn after the resolve depth-tests against the transparent geometry.
// Mirrors flywheel:internal/oit_depth.frag, but converts the eye depth through the shared depth
// contract instead of znear/zfar.
void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec2 depthRange = texelFetch(_vkm_depthRange, pixel, 0).rg;
    float delta = depthRange.x + depthRange.y;

    const float threshold = 0.0001;
    if (total_transmittance() > threshold) {
        // Not enough transparency in front of this pixel to occlude anything.
        discard;
    }

    // Binary search the normalized depth at which transmittance drops below the threshold.
    float normalizedDepth = 1.0;
    float sampleDepth = 0.5;
    float stepSize = 0.25;
    for (int i = 0; i < 6; ++i) {
        if (transmittance(sampleDepth) <= threshold) {
            normalizedDepth = sampleDepth;
            sampleDepth -= stepSize;
        } else {
            sampleDepth += stepSize;
        }
        stepSize *= 0.5;
    }

    float linearDepth = normalizedDepth * delta - depthRange.x;
    gl_FragDepth = _vkm_ndcDepth(linearDepth);
}
