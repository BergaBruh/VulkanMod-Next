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

layout (push_constant) uniform ExternalLodPushConstants {
    vec4 ExternalLodModelOffsetAndYOffset;
};

layout (binding = 1) uniform sampler2D uLightMap;

layout (location = 0) in uvec4 Position;
layout (location = 1) in vec4 Color;
layout (location = 2) in uvec4 IrisData;

layout (location = 0) out vec4 vertexColor;
layout (location = 1) out vec3 vertexWorldPos;
layout (location = 2) out vec4 vertexLocalPosAndWorldY;
layout (location = 3) flat out uvec2 vertexNormalAndTile;

void main() {
    vec3 modelOffset = ExternalLodModelOffsetAndYOffset.xyz;
    float worldYOffset = ExternalLodModelOffsetAndYOffset.w;
    float microOffset = ExternalLodRenderParams.x;
    int flags = int(ExternalLodRenderParams.z + 0.5);
    bool isWhiteWorld = (flags & 1) != 0;
    bool clipDepthZeroToOne = (flags & 2) != 0;

    vec3 localPos = vec3(Position.xyz);
    vertexWorldPos = localPos + modelOffset;

    uint meta = Position.w;
    uint micro = (meta & 0xFF00u) >> 8u;

    float mx = (micro & 1u) != 0u ? microOffset : 0.0;
    mx = (micro & 2u) != 0u ? -mx : mx;
    float mz = (micro & 16u) != 0u ? microOffset : 0.0;
    mz = (micro & 32u) != 0u ? -mz : mz;

    vertexWorldPos.x += mx;
    vertexWorldPos.z += mz;
    vertexLocalPosAndWorldY = vec4(localPos, localPos.y + worldYOffset);
    vertexNormalAndTile = uvec2(IrisData.y, IrisData.z | (IrisData.w << 8u));

    uint lights = meta & 0xFFu;
    int skyLight = clamp(int(lights & 15u), 0, 15);
    int blockLight = clamp(int(lights >> 4u), 0, 15);
    vec4 lightMapColor = vec4(texelFetch(uLightMap, ivec2(blockLight, skyLight), 0).rgb, 1.0);

    vertexColor = isWhiteWorld ? lightMapColor : Color * lightMapColor;

    vec4 clip = ExternalLodCombinedMatrix * vec4(vertexWorldPos, 1.0);
    if (!clipDepthZeroToOne) {
        clip.z = (clip.z + clip.w) * 0.5;
    }
    gl_Position = clip;
}
