package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.lib.instance.InstanceTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.lwjgl.util.shaderc.Shaderc.*;

/**
 * Compiles every OIT/crumbling shader variant the Flywheel backend can emit, against the real Flywheel 1.0.6
 * resources. Run with the project compile classpath, the compiled main classes and the LWJGL natives on the
 * classpath. Needs no game or Vulkan device: shaderc only compiles GLSL.
 */
public final class VulkanFlywheelOitShaderSmokeTest {
    private static final ResourceLocation MATERIAL = ResourceLocation.parse("flywheel:material/default.frag");
    private static final ResourceLocation FOG = ResourceLocation.parse("flywheel:fog/none.glsl");
    private static final ResourceLocation LIGHT = ResourceLocation.parse("flywheel:light/flat.glsl");
    private static final ResourceLocation DEFAULT_VERTEX = ResourceLocation.parse("flywheel:material/default.vert");
    private static final ResourceLocation API_VERTEX = ResourceLocation.parse("vulkanmod:instancing/api.vert");
    private static final ResourceLocation INPUTS_VERTEX = ResourceLocation.parse("vulkanmod:instancing/inputs.vert");
    private static final ResourceLocation MAIN_VERTEX = ResourceLocation.parse("vulkanmod:instancing/main.vert");

    public static void main(String[] args) throws Exception {
        try (var flywheel = FileSystems.newFileSystem(Path.of("libs/flywheel-neoforge-1.21.1-1.0.6.jar"));
             var resources = new MultiPackResourceManager(PackType.CLIENT_RESOURCES,
                     List.of(pack(flywheel.getPath("/")), pack(Path.of("src/main/resources"))))) {
            var sources = new VulkanFlywheelShaderSources(resources);
            long compiler = shaderc_compiler_initialize();
            long options = shaderc_compile_options_initialize();
            int compiled = 0;
            try {
                shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan,
                        shaderc_env_version_vulkan_1_2);

                for (boolean crumbling : List.of(false, true)) {
                    String defines = crumbling ? "#define _FLW_CRUMBLING" : "";
                    String glsl = sources.vertex(InstanceTypes.TRANSFORMED, DEFAULT_VERTEX, API_VERTEX,
                            INPUTS_VERTEX, MAIN_VERTEX, defines, 0, 1);
                    require(glsl, crumbling);
                    compile(compiler, options, glsl, shaderc_glsl_vertex_shader, "oit.vert.crumbling=" + crumbling);
                    compiled++;
                }

                for (var mode : VulkanFlywheelPipeline.OitMode.values()) {
                    if (mode == VulkanFlywheelPipeline.OitMode.NONE) continue;
                    for (int group = 0; group < 4; group++) {
                        if (mode != VulkanFlywheelPipeline.OitMode.COEFFICIENTS && group > 0) continue;
                        for (String cutout : List.of("flywheel:cutout/off.glsl", "flywheel:cutout/one_tenth.glsl")) {
                            for (boolean crumbling : List.of(false, true)) {
                                String defines = mode.defines(group) + (crumbling ? "#define _FLW_CRUMBLING" : "");
                                String glsl = sources.fragment(MATERIAL, FOG, ResourceLocation.parse(cutout), LIGHT,
                                        false, 2, defines);
                                require(glsl, crumbling);
                                compile(compiler, options, glsl, shaderc_glsl_fragment_shader,
                                        "oit.frag." + mode + "-group" + group + "-"
                                                + cutout.substring(cutout.lastIndexOf('/') + 1) + "-crumbling=" + crumbling);
                                compiled++;
                            }
                        }
                    }
                }

                // The debug hook forces opaque geometry through OIT, which carries alpha 1.0; the synthetic
                // alpha define must exist and compile, otherwise that hook would feed the wavelet stack an
                // opaque (infinitely absorbing) stack again.
                String forced = "#define _VKM_OIT_FORCE_ALPHA 0.5\n"
                        + VulkanFlywheelPipeline.OitMode.ACCUMULATE.defines(-1);
                String forcedGlsl = sources.fragment(MATERIAL, FOG, ResourceLocation.parse("flywheel:cutout/off.glsl"),
                        LIGHT, false, 2, forced);
                if (!forcedGlsl.contains("color.a = _VKM_OIT_FORCE_ALPHA;")) {
                    throw new AssertionError("forced-alpha OIT variant lost its synthetic alpha override");
                }
                compile(compiler, options, forcedGlsl, shaderc_glsl_fragment_shader, "oit.frag.forced-alpha");
                compiled++;

                String composite = sources.oitComposite();
                if (!composite.contains("vec4(texel.rgb / max(texel.a, 1e-5), 1.0 - totalTransmittance)")
                        || !composite.contains("_vkm_ndcDepth(minDepth)")) {
                    throw new AssertionError("OIT resolve lost its composite maths or divisor guard");
                }
                compile(compiler, options, composite, shaderc_glsl_fragment_shader, "oit.resolve.frag");
                compiled++;

                String depth = sources.oitDepth();
                if (!depth.contains("gl_FragDepth = _vkm_ndcDepth(linearDepth)")
                        || !depth.contains("transmittance(sampleDepth)")
                        || !depth.contains("_vkm_depthRange")) {
                    throw new AssertionError("OIT depth reconstruction lost its binary search or depth contract");
                }
                compile(compiler, options, depth, shaderc_glsl_fragment_shader, "oit.depth.frag");
                compiled++;
            } finally {
                shaderc_compile_options_release(options);
                shaderc_compiler_release(compiler);
            }
            System.out.println("OIT_SHADERS_OK " + compiled);
        }
    }

    /** Cheap structural checks that survive compilation but would silently break the pass wiring. */
    private static void require(String glsl, boolean crumbling) {
        if (glsl.contains("#include")) {
            throw new AssertionError("Unresolved #include in the generated shader");
        }
        if (!glsl.contains("ivec3 flw_renderOrigin;") || !glsl.contains("vec4 _vkm_depthZW;")) {
            throw new AssertionError("Frame uniform is missing the render origin or the depth rows");
        }
        if (glsl.contains("#define _FLW_CRUMBLING") != crumbling) {
            throw new AssertionError("Crumbling define leaked into the wrong variant");
        }
        if (crumbling && !glsl.contains("flw_vertexCrumblingTexCoord")) {
            throw new AssertionError("Crumbling variant does not carry the destroy-stage texture coordinate");
        }
    }

    private static void compile(long compiler, long options, String glsl, int stage, String name) {
        long result = shaderc_compile_into_spv(compiler, glsl, stage, name, "main", options);
        if (result == 0) throw new AssertionError("shaderc returned no result for " + name);
        try {
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
                throw new AssertionError(name + ": " + shaderc_result_get_error_message(result));
            }
        } finally {
            shaderc_result_release(result);
        }
    }

    private static PathPackResources pack(Path root) {
        var name = root.toUri().toString();
        return new PathPackResources(new PackLocationInfo(name, Component.literal(name), PackSource.DEFAULT,
                Optional.empty()), root);
    }
}
