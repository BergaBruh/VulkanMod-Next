#version 460

layout (binding = 0) uniform ExternalLodUniforms {
    mat4 ExternalLodCombinedMatrix;
    vec4 ExternalLodRenderParams;
    vec4 ExternalLodFogColor;
    vec4 ExternalLodFogParams;
    vec4 ExternalLodFogConfig;
    vec4 ExternalLodHeightFogParams;
    vec4 ExternalLodHeightFogConfig;
    vec4 ExternalLodNoiseParams;
};

layout (binding = 2) uniform sampler2D uBlockAtlas;

layout (location = 0) in vec4 vertexColor;
layout (location = 1) in vec3 vertexWorldPos;
layout (location = 2) in vec4 vertexLocalPosAndWorldY;
layout (location = 3) flat in uvec2 vertexNormalAndTile;

layout (location = 0) out vec4 fragColor;

float bayer4x4(vec2 st) {
    int x = int(mod(st.x, 4.0));
    int y = int(mod(st.y, 4.0));
    int index = y * 4 + x;
    float values[16] = float[16](
        0.0, 8.0, 2.0, 10.0,
        12.0, 4.0, 14.0, 6.0,
        3.0, 11.0, 1.0, 9.0,
        15.0, 7.0, 13.0, 5.0
    );
    return values[index] / 16.0;
}

float blockNoiseHash(vec3 p) {
    p = fract(p * 0.3183099 + vec3(0.1, 0.2, 0.3));
    p *= 17.0;
    return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
}

// DH 3.3.3 terrain/gl/frag.frag: 0 down, 1 up, 2 north, 3 south, 4 west, 5 east
vec2 blockFaceUv(vec3 blockPos, uint normalIndex) {
    vec3 pos = fract(blockPos);
    switch (normalIndex) {
        case 0u: return vec2(pos.x, 1.0 - pos.z);
        case 1u: return vec2(pos.x, pos.z);
        case 2u: return vec2(1.0 - pos.x, 1.0 - pos.y);
        case 3u: return vec2(pos.x, 1.0 - pos.y);
        case 4u: return vec2(pos.z, 1.0 - pos.y);
        default: return vec2(1.0 - pos.z, 1.0 - pos.y);
    }
}

// DH 3.3.3 fog/gl/fog.frag: 0=LINEAR, 1=EXP, 2=EXP^2
float evaluateFogCurve(float dist, float start, float len, float fogMin, float fogRange, float density, int falloffType) {
    float t = (dist - start) / max(len, 0.0001);
    if (falloffType == 0) {
        return clamp(fogMin + fogRange * clamp(t, 0.0, 1.0), 0.0, 1.0);
    }
    float x = max(t, 0.0) * max(density, 0.0);
    if (falloffType == 1) {
        return clamp(fogMin + fogRange - fogRange / exp(x), 0.0, 1.0);
    }
    return clamp(fogMin + fogRange - fogRange / exp(x * x), 0.0, 1.0);
}

// DH 3.3.3 fog/gl/fog.frag mixFogThickness
float mixFogThickness(float farFog, float heightFog, int mixMode) {
    switch (mixMode) {
        case 0:
        case 1: return farFog;
        case 2: return max(farFog, heightFog);
        case 3: return farFog + heightFog;
        case 4: return farFog * heightFog;
        case 5: return 1.0 - (1.0 - farFog) * (1.0 - heightFog);
        case 6: return farFog + max(farFog, heightFog);
        case 7: return farFog + farFog * heightFog;
        case 8: return farFog + (1.0 - (1.0 - farFog) * (1.0 - heightFog));
        case 9: return (farFog + heightFog) * 0.5;
        default: return farFog;
    }
}

void main() {
    float clipDistance = ExternalLodRenderParams.y;
    int renderFlags = int(ExternalLodRenderParams.z + 0.5);
    bool hasBlockAtlas = (renderFlags & 4) != 0;
    bool dither = ExternalLodRenderParams.w != 0.0;

    // 2D horizontal distance keeps DH clipped beneath vanilla ocean chunks even when elevated.
    float clipDist2D = length(vertexWorldPos.xz);
    if (clipDistance > 0.0) {
        if (dither) {
            float noise = bayer4x4(gl_FragCoord.xy) + 0.001;
            float fadeStep = smoothstep(clipDistance, clipDistance * 1.5, clipDist2D);
            if (fadeStep <= noise) {
                discard;
            }
        } else if (clipDist2D < clipDistance) {
            discard;
        }
    }

    vec4 color = vertexColor;
    uint normalIndex = vertexNormalAndTile.x;
    uint tileId = vertexNormalAndTile.y;

    if (hasBlockAtlas && tileId != 0u) {
        ivec2 atlasSize = textureSize(uBlockAtlas, 0);
        if (atlasSize.x > 0 && atlasSize.y > 0) {
            vec2 tileOrigin = vec2(float(tileId % 256u), float(tileId / 256u)) * 16.0;
            vec2 faceUv = clamp(blockFaceUv(vertexLocalPosAndWorldY.xyz, normalIndex), vec2(0.001), vec2(0.999));
            vec2 uv = (tileOrigin + faceUv * 16.0) / vec2(atlasSize);
            vec4 tile = texture(uBlockAtlas, uv);
            vec3 clampedColor = clamp(color.rgb * (tile.rgb * 2.0), 0.0, 1.0);
            color.rgb = mix(color.rgb, clampedColor, tile.a);
        }
    }

    float viewDistance = length(vertexWorldPos);
    float noiseEnabled = ExternalLodNoiseParams.x;
    float noiseSteps = max(ExternalLodNoiseParams.y, 1.0);
    float noiseIntensity = ExternalLodNoiseParams.z;
    float noiseDropoff = ExternalLodNoiseParams.w;
    if (noiseEnabled > 0.5 && noiseIntensity > 0.0 && (!hasBlockAtlas || tileId == 0u)) {
        float distAtten = noiseDropoff > 0.0
                ? (1.0 - smoothstep(0.0, noiseDropoff, viewDistance))
                : 1.0;
        if (distAtten > 0.001) {
            float n = (blockNoiseHash(floor(vertexLocalPosAndWorldY.xyz * noiseSteps)) - 0.5) * 2.0;
            color.rgb = clamp(color.rgb + vec3(n * noiseIntensity * distAtten * color.a), 0.0, 1.0);
        }
    }

    float fogStrength = ExternalLodFogColor.a;
    if (fogStrength > 0.001) {
        float farStart = ExternalLodFogParams.x;
        float farEnd = max(ExternalLodFogParams.y, farStart + 1.0);
        float farMin = clamp(ExternalLodFogParams.z, 0.0, 1.0);
        float farRange = clamp(ExternalLodFogParams.w, 0.0, 1.0);
        float farDensity = ExternalLodFogConfig.x;
        int farFalloffType = int(ExternalLodFogConfig.y + 0.5);
        bool useSphericalFog = ExternalLodFogConfig.z > 0.5;
        int heightMixMode = int(ExternalLodFogConfig.w + 0.5);

        float fogDist = useSphericalFog ? viewDistance : clipDist2D;
        float farFog = evaluateFogCurve(fogDist, farStart, farEnd - farStart, farMin, farRange, farDensity, farFalloffType);
        float fogFactor = farFog;

        int heightFlags = int(ExternalLodHeightFogConfig.w + 0.5);
        bool heightEnabled = (heightFlags & 1) != 0;
        if (heightEnabled && heightMixMode > 1) {
            bool heightBasedOnCamera = (heightFlags & 2) != 0;
            bool appliesUp = (heightFlags & 4) != 0;
            bool appliesDown = (heightFlags & 8) != 0;
            bool useCameraRelativeRefY = (heightFlags & 16) != 0;

            float y;
            if (heightBasedOnCamera) {
                y = vertexWorldPos.y;
            } else if (useCameraRelativeRefY) {
                y = vertexWorldPos.y - ExternalLodHeightFogParams.z;
            } else {
                y = vertexLocalPosAndWorldY.w - ExternalLodHeightFogParams.z;
            }

            float heightFog = 0.0;
            if (appliesUp || appliesDown) {
                float heightDist = (appliesUp && appliesDown) ? abs(y) : (appliesDown ? -y : y);
                float heightStart = ExternalLodHeightFogParams.x;
                float heightEnd = max(ExternalLodHeightFogParams.y, heightStart + 1.0);
                float heightDensity = ExternalLodHeightFogParams.w;
                float heightMin = clamp(ExternalLodHeightFogConfig.x, 0.0, 1.0);
                float heightRange = clamp(ExternalLodHeightFogConfig.y, 0.0, 1.0);
                int heightFalloffType = int(ExternalLodHeightFogConfig.z + 0.5);
                heightFog = evaluateFogCurve(heightDist, heightStart, heightEnd - heightStart,
                        heightMin, heightRange, heightDensity, heightFalloffType);
            }
            fogFactor = mixFogThickness(farFog, heightFog, heightMixMode);
        }

        fogFactor = clamp(fogFactor * fogStrength, 0.0, 1.0);
        color.rgb = mix(color.rgb, ExternalLodFogColor.rgb, fogFactor);
        color.a = mix(color.a, 1.0, fogFactor);
    }

    fragColor = color;
}
