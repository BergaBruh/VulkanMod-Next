#include "flywheel:internal/packed_material.glsl"
#include "flywheel:internal/diffuse.glsl"
#include "vulkanmod:instancing/oit.glsl"

#if defined(_VKM_OIT_DEPTH_RANGE)
layout(location = 0) out vec2 _vkm_outputDepthRange;
#elif defined(_VKM_OIT_COEFFS) || defined(_VKM_OIT_ACCUMULATE)
layout(location = 0) out vec4 _vkm_outputOit;
#else
layout(location = 0) out vec4 _flw_outputColor;
#endif

// One entry point for every Flywheel pass variant. _VKM_OIT_* select an OIT target instead of
// the framebuffer; _FLW_CRUMBLING overlays the destroy-stage texture.
void main() {
    _flw_unpackMaterialProperties(_flw_packedMaterialProperties, flw_material);
    flw_sampleColor = texture(flw_diffuseTex, flw_vertexTexCoord);
    flw_fragColor = flw_vertexColor * flw_sampleColor;
    flw_fragOverlay = flw_vertexOverlay;
    flw_fragLight = flw_vertexLight;
    flw_materialFragment();
#ifdef _FLW_CRUMBLING
    vec4 crumblingSampleColor = texture(flw_crumblingTex, flw_vertexCrumblingTexCoord);
    flw_fragColor.rgb = crumblingSampleColor.rgb;
    flw_fragColor.a *= crumblingSampleColor.a;
#endif
    flw_shaderLight();

    vec4 color = flw_fragColor;
    if (flw_discardPredicate(color)) {
        discard;
    }

    if (flw_material.cardinalLightingMode == FLW_MAT_CARDINAL_LIGHTING_MODE_ENTITY) {
        color.rgb *= diffuseFromLightDirections(flw_vertexNormal);
    } else if (flw_material.cardinalLightingMode == FLW_MAT_CARDINAL_LIGHTING_MODE_CHUNK) {
        color.rgb *= flw_constantAmbientLight == 1u ? diffuseNether(flw_vertexNormal) : diffuse(flw_vertexNormal);
    }
    if (flw_material.useOverlay) {
        vec4 overlay = texelFetch(flw_overlayTex, flw_fragOverlay, 0);
        color.rgb = mix(overlay.rgb, color.rgb, overlay.a);
    }
    if (flw_material.useLight) {
        color *= texture(flw_lightTex, clamp(flw_fragLight, 0.5 / 16.0, 15.5 / 16.0));
    }
    color = flw_fogFilter(color);

#ifdef _VKM_OIT_FORCE_ALPHA
    // ponytail: debug-only. Opaque geometry forced through the OIT passes carries alpha 1.0, which the
    // wavelet stack can only represent as an infinite absorber; a synthetic alpha keeps that synthetic
    // input inside the domain the real (translucent-only) path produces.
    color.a = _VKM_OIT_FORCE_ALPHA;
#endif

#ifdef _VKM_OIT_DEPTH_RANGE
    float linearDepth = _vkm_linearDepth();
    _vkm_outputDepthRange = vec2(-linearDepth + 1e-5, linearDepth + 1e-2);
#elif defined(_VKM_OIT_COEFFS) || defined(_VKM_OIT_ACCUMULATE)
    float linearDepth = _vkm_linearDepth();
    vec2 depthRange = texelFetch(_vkm_depthRange, ivec2(gl_FragCoord.xy), 0).rg;
    float delta = depthRange.x + depthRange.y;
    float ourDepth = (linearDepth + depthRange.x) / delta;
    float ourTransmittance = 1.0 - color.a;
    // ponytail: no blue-noise dither on ourDepth; add a 64x64 noise texture if banding shows up.
  #ifdef _VKM_OIT_COEFFS
    vec4 coefficients[4] = vec4[4](vec4(0.0), vec4(0.0), vec4(0.0), vec4(0.0));
    add_transmittance(coefficients, ourTransmittance, ourDepth);
    _vkm_outputOit = coefficients[_VKM_OIT_GROUP];
  #else
    _vkm_outputOit = vec4(color.rgb * color.a, color.a) * signal_corrected_transmittance(ourDepth, ourTransmittance);
  #endif
#else
    _flw_outputColor = color;
#endif
}
