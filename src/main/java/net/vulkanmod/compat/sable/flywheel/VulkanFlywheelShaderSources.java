package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.backend.compile.component.InstanceStructComponent;
import dev.engine_room.flywheel.backend.compile.component.SsboInstanceComponent;
import dev.engine_room.flywheel.backend.engine.indirect.BufferBindings;
import dev.engine_room.flywheel.backend.glsl.ShaderSources;
import dev.engine_room.flywheel.backend.glsl.SourceComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Source assembly only. Recreate with the current resource manager on each reload. */
public final class VulkanFlywheelShaderSources {
    private static final String UPSTREAM_INSTANCE_LAYOUT = "layout(std430, binding = " + BufferBindings.INSTANCE + ")";
    private static final ResourceLocation FRAGMENT_API = ResourceLocation.parse("vulkanmod:instancing/api.frag");
    private static final ResourceLocation FRAGMENT_MAIN = ResourceLocation.parse("vulkanmod:instancing/main.frag");
    private static final ResourceLocation FRAGMENT_LIGHT = ResourceLocation.parse("vulkanmod:instancing/light.glsl");
    private static final ResourceLocation FRAGMENT_OIT_COMPOSITE =
            ResourceLocation.parse("vulkanmod:instancing/oit_composite.frag");
    private static final ResourceLocation FRAGMENT_OIT_DEPTH =
            ResourceLocation.parse("vulkanmod:instancing/oit_depth.frag");
    private static final ResourceLocation UPSTREAM_LIGHT_LUT =
            ResourceLocation.parse("flywheel:internal/light_lut.glsl");

    private final ShaderSources sources;
    private Boolean sceneIndexedLightLut;

    public VulkanFlywheelShaderSources(ResourceManager resourceManager) {
        sources = new ShaderSources(resourceManager);
    }

    /**
     * Detects whether the active resource pack (e.g. Sable) overrides {@code flywheel:internal/light_lut.glsl}
     * with a 4-level scene-indexed LUT ({@code sceneId -> y -> x -> z}) instead of Flywheel's 3-level LUT.
     */
    boolean usesSceneIndexedLightLut() {
        if (sceneIndexedLightLut == null) {
            String src = sources.get(UPSTREAM_LIGHT_LUT).source();
            sceneIndexedLightLut = src.contains("_flw_chunkCoordToSectionIndex(uint sceneId,");
        }
        return sceneIndexedLightLut;
    }

    /** All resource IDs are relative to assets/&lt;namespace&gt;/flywheel/. */
    public String vertex(InstanceType<?> type, ResourceLocation materialVertex, ResourceLocation api,
                         ResourceLocation inputs, ResourceLocation main, String defines, int descriptorSet,
                         int instanceBinding) {
        if (descriptorSet < 0 || instanceBinding < 0) {
            throw new IllegalArgumentException("Instance descriptor set and binding must be non-negative");
        }

        var glsl = new StringBuilder("#version 450\n#define VERTEX_SHADER\n").append(defines).append('\n');
        Set<SourceComponent> seen = new HashSet<>();
        append(glsl, seen, sources.get(api));
        append(glsl, seen, new InstanceStructComponent(type));
        append(glsl, seen, sources.get(type.vertexShader()));
        append(glsl, seen, sources.get(materialVertex));
        append(glsl, seen, sources.get(inputs));

        String unpacker = new SsboInstanceComponent(type).source();
        if (!unpacker.contains(UPSTREAM_INSTANCE_LAYOUT)) {
            throw new IllegalStateException("Flywheel instance SSBO declaration changed");
        }
        glsl.append(unpacker.replace(UPSTREAM_INSTANCE_LAYOUT,
                "layout(std430, set = " + descriptorSet + ", binding = " + instanceBinding + ")")).append('\n');
        append(glsl, seen, sources.get(main));
        return glsl.toString();
    }

    /** Single-pass standalone fragment shader using the material's fog and alpha-cutout hooks. */
    public String fragment(ResourceLocation materialFragment, ResourceLocation fog, ResourceLocation cutout) {
        return fragment(materialFragment, fog, cutout, ResourceLocation.parse("flywheel:light/flat.glsl"), false, 2);
    }

    public String fragment(ResourceLocation materialFragment, ResourceLocation fog, ResourceLocation cutout,
                           ResourceLocation light, boolean embedded, int smoothness) {
        return fragment(materialFragment, fog, cutout, light, embedded, smoothness, "");
    }

    public String fragment(ResourceLocation materialFragment, ResourceLocation fog, ResourceLocation cutout,
                           ResourceLocation light, boolean embedded, int smoothness, String defines) {
        if (smoothness < 0 || smoothness > 2) {
            throw new IllegalArgumentException("Light smoothness must be 0, 1 or 2");
        }
        var glsl = new StringBuilder("#version 450\n#define FRAGMENT_SHADER\n#define _FLW_LIGHT_SMOOTHNESS ")
                .append(smoothness).append('\n').append(defines).append('\n');
        if (embedded) glsl.append("#define FLW_EMBEDDED\n");
        Set<SourceComponent> seen = new HashSet<>();
        for (var id : List.of(FRAGMENT_API, FRAGMENT_LIGHT, materialFragment, fog, cutout, light, FRAGMENT_MAIN)) {
            append(glsl, seen, sources.get(id));
        }
        return glsl.toString();
    }

    /** Fullscreen OIT resolve: no material hooks, only the shared frame uniform and OIT targets. */
    public String oitComposite() {
        var glsl = new StringBuilder("#version 450\n#define FRAGMENT_SHADER\n")
                .append("#define _VKM_OIT_DEPTH_RANGE_READ\n#define _VKM_OIT_COEFFS_READ\n#define _VKM_OIT_ACCUMULATE_READ\n");
        Set<SourceComponent> seen = new HashSet<>();
        append(glsl, seen, sources.get(FRAGMENT_OIT_COMPOSITE));
        return glsl.toString();
    }

    /** Fullscreen OIT depth reconstruction: reads the depth range and the coefficient targets only. */
    public String oitDepth() {
        var glsl = new StringBuilder("#version 450\n#define FRAGMENT_SHADER\n")
                .append("#define _VKM_OIT_DEPTH_RANGE_READ\n#define _VKM_OIT_COEFFS_READ\n");
        Set<SourceComponent> seen = new HashSet<>();
        append(glsl, seen, sources.get(FRAGMENT_OIT_DEPTH));
        return glsl.toString();
    }

    private static void append(StringBuilder glsl, Set<SourceComponent> seen, SourceComponent component) {
        if (seen.add(component)) {
            for (SourceComponent include : component.included()) {
                append(glsl, seen, include);
            }
            glsl.append('\n').append(component.source()).append('\n');
        }
    }
}
