#include "flywheel:internal/fog_distance.glsl"
#include "flywheel:internal/packed_material.glsl"

#ifdef _FLW_CRUMBLING
const int _vkm_DOWN = 0;
const int _vkm_UP = 1;
const int _vkm_NORTH = 2;
const int _vkm_SOUTH = 3;
const int _vkm_WEST = 4;
const int _vkm_EAST = 5;

// Based on net.minecraftforge.client.ForgeHooksClient.getNearestStable.
int _vkm_getNearestFacing(vec3 normal) {
    float maxAlignment = -2;
    int face = _vkm_NORTH;

    // -dot(normal, axis) == dot(normal, -axis)
    vec3 alignment = vec3(
        dot(normal, vec3(1., 0., 0.)),
        dot(normal, vec3(0., 1., 0.)),
        dot(normal, vec3(0., 0., 1.))
    );

    if (-alignment.y > maxAlignment) {
        maxAlignment = -alignment.y;
        face = _vkm_DOWN;
    }
    if (alignment.y > maxAlignment) {
        maxAlignment = alignment.y;
        face = _vkm_UP;
    }
    if (-alignment.z > maxAlignment) {
        maxAlignment = -alignment.z;
        face = _vkm_NORTH;
    }
    if (alignment.z > maxAlignment) {
        maxAlignment = alignment.z;
        face = _vkm_SOUTH;
    }
    if (-alignment.x > maxAlignment) {
        maxAlignment = -alignment.x;
        face = _vkm_WEST;
    }
    if (alignment.x > maxAlignment) {
        maxAlignment = alignment.x;
        face = _vkm_EAST;
    }

    return face;
}

vec2 _vkm_crumblingTexCoord() {
    switch (_vkm_getNearestFacing(flw_vertexNormal)) {
        case _vkm_DOWN: return vec2(flw_vertexPos.x, -flw_vertexPos.z);
        case _vkm_UP: return vec2(flw_vertexPos.x, flw_vertexPos.z);
        case _vkm_NORTH: return vec2(-flw_vertexPos.x, -flw_vertexPos.y);
        case _vkm_SOUTH: return vec2(flw_vertexPos.x, -flw_vertexPos.y);
        case _vkm_WEST: return vec2(-flw_vertexPos.z, -flw_vertexPos.y);
        case _vkm_EAST: return vec2(flw_vertexPos.z, -flw_vertexPos.y);
    }

    // Default to north.
    return vec2(-flw_vertexPos.x, -flw_vertexPos.y);
}
#endif

// Standalone meshes use zero base vertex and a single instance per buffer.
void main() {
    _flw_unpackMaterialProperties(_flw_packedMaterialProperties, flw_material);
    flw_vertexId = uint(gl_VertexIndex);
    _flw_layoutVertex();
    flw_instanceVertex(_flw_unpackInstance(uint(gl_InstanceIndex)));
    flw_materialVertex();
#ifdef _FLW_CRUMBLING
    flw_vertexCrumblingTexCoord = _vkm_crumblingTexCoord();
#endif
#ifdef FLW_EMBEDDED
    flw_vertexLightingPos = _vkm_lightingSceneMatrix * flw_vertexPos;
    flw_vertexLightingSceneId = _vkm_lightingSceneId;
    flw_skyLightScale = _vkm_skyLightScale;
#endif
    flw_vertexPos = _vkm_embeddingPose * flw_vertexPos;
    flw_vertexNormal = normalize(_vkm_embeddingNormal * flw_vertexNormal);
    flw_distance = fogDistance(flw_vertexPos.xyz, _flw_cameraPos.xyz, flw_fogShape);
    gl_Position = flw_viewProjection * flw_vertexPos;
}
