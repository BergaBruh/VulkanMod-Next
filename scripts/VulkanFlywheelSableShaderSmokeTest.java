package net.vulkanmod.compat.sable.flywheel;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public final class VulkanFlywheelSableShaderSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        testSceneIndexedLightLut();
        testLightCacheExtraSections();
        testFrameLightingOffsets();
        testSableEmbeddedSpirvCompilation();
        System.out.println("VulkanFlywheelSableShaderSmokeTest: " + checks + " checks passed");
    }

    private static void testLightCacheExtraSections() {
        var collected = new java.util.ArrayList<Long>();
        var cache = new VulkanFlywheelLightCache((buf, sec) -> collected.add(sec));
        long s1 = packSectionPos(1, 2, 3);
        long s2 = packSectionPos(16, 4, -52);
        cache.sections(java.util.List.of(s1));
        cache.extraSections(java.util.List.of(s2));
        var snap = cache.snapshot();
        check(snap.lut().containsKey(s1) && snap.lut().containsKey(s2), "light cache merges requested and extra sections");
        check(collected.size() == 2, "both sections collected once");
        // Repeating the same extraSections must not re-collect
        cache.extraSections(java.util.List.of(s2));
        cache.snapshot();
        check(collected.size() == 2, "unchanged extraSections is a no-op");
        // Clearing extraSections drops s2 cleanly
        cache.extraSections(java.util.List.of());
        var snap2 = cache.snapshot();
        check(snap2.lut().containsKey(s1) && !snap2.lut().containsKey(s2), "clearing extraSections drops old extra section");
    }

    private static void testSceneIndexedLightLut() {
        int[] empty = VulkanFlywheelLightLut.buildSceneIndexed(Map.of());
        check(empty.length == 2 && empty[0] == 0 && empty[1] == 0, "empty LUT returns [0, 0]");
        check(lookupSceneLut(empty, 0, 0, 0, 0) == -1, "empty LUT misses cleanly");

        Map<Long, Integer> sections = new HashMap<>();
        sections.put(packSectionPos(-3, -2, 5), 0);
        sections.put(packSectionPos(0, 4, -1), 1);
        sections.put(packSectionPos(2, -2, 5), 2);
        sections.put(packSectionPos(2, -2, 9), 3);
        sections.put(packSectionPos(10, 12, -8), 4);

        int[] lut = VulkanFlywheelLightLut.buildSceneIndexed(sections);
        check(lookupSceneLut(lut, 0, -3, -2, 5) == 0, "LUT hits (-3,-2,5) -> 0");
        check(lookupSceneLut(lut, 0, 0, 4, -1) == 1, "LUT hits (0,4,-1) -> 1");
        check(lookupSceneLut(lut, 0, 2, -2, 5) == 2, "LUT hits (2,-2,5) -> 2");
        check(lookupSceneLut(lut, 0, 2, -2, 9) == 3, "LUT hits (2,-2,9) -> 3");
        check(lookupSceneLut(lut, 0, 10, 12, -8) == 4, "LUT hits (10,12,-8) -> 4");

        check(lookupSceneLut(lut, 0, -1, -2, 5) == -1, "LUT misses gap X");
        check(lookupSceneLut(lut, 0, 2, -2, 7) == -1, "LUT misses gap Z");
        check(lookupSceneLut(lut, 0, 0, 0, 0) == -1, "LUT misses gap Y");
        check(lookupSceneLut(lut, 1, -3, -2, 5) == -1, "LUT misses non-zero sceneId");
    }

    // Mirrors SectionPos.asLong(x, y, z) without requiring Minecraft classes.
    private static long packSectionPos(int x, int y, int z) {
        long l = 0L;
        l |= ((long) x & 4194303L) << 42;
        l |= ((long) y & 1048575L);
        l |= ((long) z & 4194303L) << 20;
        return l;
    }

    // Mirrors Sable's _flw_nextLut / _flw_chunkCoordToSectionIndex in light_lut.glsl.
    private static int lookupSceneLut(int[] lut, int sceneId, int sx, int sy, int sz) {
        int scene = nextLut(lut, 0, sceneId);
        if (scene <= 0) return -1;
        int first = nextLut(lut, scene, sy);
        if (first <= 0) return -1;
        int second = nextLut(lut, first, sx);
        if (second <= 0) return -1;
        int sectionIndex = nextLut(lut, second, sz);
        if (sectionIndex <= 0) return -1;
        return sectionIndex - 1;
    }

    private static int nextLut(int[] lut, int base, int coord) {
        int start = lut[base];
        int size = lut[base + 1];
        int i = coord - start;
        if (i < 0 || i >= size) {
            return -1;
        }
        return lut[base + 2 + i];
    }

    private static void testFrameLightingOffsets() {
        check(VulkanFlywheelFrame.SIZE == 384, "VulkanFlywheelFrame.SIZE == 384");
        check(VulkanFlywheelFrame.SIZE % 16 == 0, "VulkanFlywheelFrame.SIZE is std140 16-byte aligned");

        ByteBuffer buf = MemoryUtil.memCalloc(VulkanFlywheelFrame.SIZE);
        try {
            Matrix4f pose = new Matrix4f().translation(1.0f, 2.0f, 3.0f);
            VulkanFlywheelFrame.writeLighting(buf, pose, 0, 1.0f);
            check(Math.abs(buf.getFloat(304 + 12 * 4) - 1.0f) < 1e-6f, "default lighting matrix m30");
            check(Math.abs(buf.getFloat(304 + 13 * 4) - 2.0f) < 1e-6f, "default lighting matrix m31");
            check(Math.abs(buf.getFloat(304 + 14 * 4) - 3.0f) < 1e-6f, "default lighting matrix m32");
            check(buf.getInt(368) == 0, "default lighting sceneId == 0");
            check(Math.abs(buf.getFloat(372) - 1.0f) < 1e-6f, "default skyLightScale == 1.0");

            Matrix4f custom = new Matrix4f().translation(4.0f, 5.0f, 6.0f);
            VulkanFlywheelFrame.writeLighting(buf, custom, 7, 0.5f);
            check(Math.abs(buf.getFloat(304 + 12 * 4) - 4.0f) < 1e-6f, "custom lighting matrix m30");
            check(buf.getInt(368) == 7, "custom lighting sceneId == 7");
            check(Math.abs(buf.getFloat(372) - 0.5f) < 1e-6f, "custom skyLightScale == 0.5");
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    private static void testSableEmbeddedSpirvCompilation() throws Exception {
        Path base = Path.of("src/main/resources/assets/vulkanmod/flywheel/instancing");
        String frame = Files.readString(base.resolve("frame.glsl"));
        String apiVert = stripIncludes(Files.readString(base.resolve("api.vert")));
        String apiFrag = stripIncludes(Files.readString(base.resolve("api.frag")));
        String inputsVert = stripIncludes(Files.readString(base.resolve("inputs.vert")));
        String mainVert = stripIncludes(Files.readString(base.resolve("main.vert")));
        String mainFrag = stripIncludes(Files.readString(base.resolve("main.frag")));
        String lightGlsl = stripIncludes(Files.readString(base.resolve("light.glsl")));
        String oitGlsl = stripIncludes(Files.readString(base.resolve("oit.glsl")));

        String stubMaterialAndApi = """
                const uint FLW_MAT_CARDINAL_LIGHTING_MODE_ENTITY = 1u;
                const uint FLW_MAT_CARDINAL_LIGHTING_MODE_CHUNK = 2u;
                struct FlwMaterial {
                    bool ambientOcclusion;
                    uint cardinalLightingMode;
                    bool useOverlay;
                    bool useLight;
                };
                void _flw_unpackMaterialProperties(uint packed, out FlwMaterial mat) {
                    mat.ambientOcclusion = true;
                    mat.cardinalLightingMode = 0u;
                    mat.useOverlay = false;
                    mat.useLight = true;
                }
                struct FlwLightAo {
                    vec2 light;
                    float ao;
                };
                bool flw_light(uint scene, vec3 worldPos, vec3 normal, ivec3 renderOrigin, out FlwLightAo light);
                bool flw_lightFetch(uint scene, ivec3 blockPos, out vec2 light);
                bool flw_light(vec3 worldPos, vec3 normal, ivec3 renderOrigin, out FlwLightAo light) {
                    return flw_light(0u, worldPos, normal, renderOrigin, light);
                }
                bool flw_lightFetch(ivec3 blockPos, out vec2 light) {
                    return flw_lightFetch(0u, blockPos, light);
                }
                float fogDistance(vec3 pos, vec3 cam, int shape) { return length(pos - cam); }
                float diffuseFromLightDirections(vec3 n) { return 1.0; }
                float diffuseNether(vec3 n) { return 1.0; }
                float diffuse(vec3 n) { return 1.0; }
                """;

        String stubSableLightLut = """
                uint _flw_indexLut(uint index);
                uint _flw_indexLight(uint index);
                bool flw_lightFetch(uint scene, ivec3 blockPos, out vec2 lightCoord) {
                    lightCoord = vec2(float(_flw_indexLut(scene) & 15u) / 16.0, float(_flw_indexLight(0u) & 15u) / 16.0);
                    return true;
                }
                bool flw_light(uint scene, vec3 worldPos, vec3 normal, ivec3 renderOrigin, out FlwLightAo light) {
                    light.light = vec2(float(_flw_indexLut(scene) & 15u) / 16.0);
                    light.ao = 1.0;
                    return true;
                }
                """;

        String[] sableLightShaders = {
                // flat.glsl (Sable 2.0.6)
                """
                void flw_shaderLight() {
                    vec2 embeddedLight;
                    uint sceneId = 0u;
                    vec4 vertexLightingPos;
                    ivec3 renderOrigin;
                    #ifdef FLW_EMBEDDED
                    renderOrigin = flw_renderOrigin;
                    sceneId = flw_vertexLightingSceneId;
                    vertexLightingPos = flw_vertexLightingPos;
                    if (sceneId != 0u) { renderOrigin = ivec3(0); }
                    #else
                    renderOrigin = flw_renderOrigin;
                    vertexLightingPos = flw_vertexPos;
                    #endif
                    if (flw_lightFetch(sceneId, ivec3(floor(vertexLightingPos.xyz)) + renderOrigin, embeddedLight)) {
                        flw_fragLight = max(flw_fragLight, embeddedLight);
                    }
                    #ifdef FLW_EMBEDDED
                    flw_fragLight.y *= flw_skyLightScale;
                    #endif
                }
                """,
                // smooth.glsl (Sable 2.0.6)
                """
                void flw_shaderLight() {
                    uint sceneId = 0u;
                    vec4 vertexLightingPos;
                    ivec3 renderOrigin;
                    #ifdef FLW_EMBEDDED
                    renderOrigin = flw_renderOrigin;
                    sceneId = flw_vertexLightingSceneId;
                    vertexLightingPos = flw_vertexLightingPos;
                    if (sceneId != 0u) { renderOrigin = ivec3(0); }
                    #else
                    renderOrigin = flw_renderOrigin;
                    vertexLightingPos = flw_vertexPos;
                    #endif
                    FlwLightAo light;
                    if (flw_light(sceneId, vertexLightingPos.xyz, flw_vertexNormal, renderOrigin, light)) {
                        flw_fragLight = max(flw_fragLight, light.light);
                        if (flw_material.ambientOcclusion) { flw_fragColor.rgb *= light.ao; }
                    }
                    #ifdef FLW_EMBEDDED
                    flw_fragLight.y *= flw_skyLightScale;
                    #endif
                }
                """,
                // smooth_when_embedded.glsl (Sable 2.0.6)
                """
                void flw_shaderLight() {
                    #ifdef FLW_EMBEDDED
                    ivec3 renderOrigin = flw_renderOrigin;
                    if (flw_vertexLightingSceneId != 0u) { renderOrigin = ivec3(0); }
                    FlwLightAo light;
                    if (flw_light(flw_vertexLightingSceneId, flw_vertexLightingPos.xyz, flw_vertexNormal, renderOrigin, light)) {
                        flw_fragLight = max(flw_fragLight, light.light);
                        if (flw_material.ambientOcclusion) { flw_fragColor.rgb *= light.ao; }
                    }
                    flw_fragLight.y *= flw_skyLightScale;
                    #endif
                }
                """
        };

        for (boolean embedded : new boolean[] { false, true }) {
            for (boolean crumbling : new boolean[] { false, true }) {
                String defines = (embedded ? "#define FLW_EMBEDDED\n" : "")
                        + (crumbling ? "#define _FLW_CRUMBLING\n" : "");
                String vertSrc = "#version 450\n#define VERTEX_SHADER\n" + defines
                        + stubMaterialAndApi + "\n" + frame + "\n" + apiVert + "\n"
                        + "struct FlwInstance { uint pad; };\n"
                        + "layout(std430, set = 0, binding = 1) restrict readonly buffer Instances { FlwInstance _inst[]; };\n"
                        + "FlwInstance _flw_unpackInstance(uint i) { return _inst[i]; }\n"
                        + "void flw_instanceVertex(in FlwInstance i) {}\n"
                        + "void flw_materialVertex() {}\n"
                        + inputsVert + "\n" + mainVert;
                SPIRVUtils.SPIRV vertSpirv = SPIRVUtils.compileShader("flywheel.vert", vertSrc, SPIRVUtils.ShaderKind.VERTEX_SHADER);
                try {
                    check(vertSpirv.bytecode().remaining() > 0, "compiled flywheel.vert embedded=" + embedded + " crumbling=" + crumbling);
                } finally {
                    vertSpirv.free();
                }

                for (int i = 0; i < sableLightShaders.length; i++) {
                    String fragSrc = "#version 450\n#define FRAGMENT_SHADER\n#define _FLW_LIGHT_SMOOTHNESS 2\n" + defines
                            + stubMaterialAndApi + "\n" + frame + "\n" + apiFrag + "\n"
                            + stubSableLightLut + "\n" + lightGlsl + "\n"
                            + "void flw_materialFragment() {}\n"
                            + "vec4 flw_fogFilter(vec4 c) { return c; }\n"
                            + "bool flw_discardPredicate(vec4 c) { return false; }\n"
                            + sableLightShaders[i] + "\n" + oitGlsl + "\n" + mainFrag;
                    SPIRVUtils.SPIRV fragSpirv = SPIRVUtils.compileShader("flywheel.frag", fragSrc, SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
                    try {
                        check(fragSpirv.bytecode().remaining() > 0,
                                "compiled flywheel.frag embedded=" + embedded + " crumbling=" + crumbling + " light=" + i);
                    } finally {
                        fragSpirv.free();
                    }
                }
            }
        }
    }

    private static String stripIncludes(String src) {
        StringBuilder sb = new StringBuilder();
        for (String line : src.split("\\R")) {
            if (!line.trim().startsWith("#include")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}
