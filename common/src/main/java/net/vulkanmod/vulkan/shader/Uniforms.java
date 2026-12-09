package net.vulkanmod.vulkan.shader;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.compat.sable.render.ScopedUniformResolver;
import net.vulkanmod.compat.sable.render.SublevelRenderScope;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.util.MappedBuffer;

import java.util.function.IntSupplier;
import java.util.function.Supplier;

public class Uniforms {

    @FunctionalInterface
    public interface FloatSupplier {
        float getAsFloat();
    }

    public record DirectBufferBinding(Supplier<MappedBuffer> defaultSupplier, long ptr, boolean requiresUnscoped) {
    }

    public static Object2ReferenceOpenHashMap<String, Supplier<Integer>> vec1i_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static Object2ReferenceOpenHashMap<String, Supplier<Float>> vec1f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec2f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec3f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec4f_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> mat4f_uniformMap = new Object2ReferenceOpenHashMap<>();

    private static final Object2ReferenceOpenHashMap<String, IntSupplier> vec1i_defaultPrimitiveMap = new Object2ReferenceOpenHashMap<>();
    private static final Object2ReferenceOpenHashMap<String, Supplier<Integer>> vec1i_defaultBoxedMap = new Object2ReferenceOpenHashMap<>();
    private static final Object2ReferenceOpenHashMap<String, FloatSupplier> vec1f_defaultPrimitiveMap = new Object2ReferenceOpenHashMap<>();
    private static final Object2ReferenceOpenHashMap<String, Supplier<Float>> vec1f_defaultBoxedMap = new Object2ReferenceOpenHashMap<>();
    private static final Object2ReferenceOpenHashMap<String, DirectBufferBinding> directBufferBindings = new Object2ReferenceOpenHashMap<>();

    private static void registerDirectBuffer(Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> map,
                                             String name, Supplier<MappedBuffer> supplier, long ptr, boolean requiresUnscoped) {
        map.put(name, supplier);
        directBufferBindings.put(name, new DirectBufferBinding(supplier, ptr, requiresUnscoped));
    }

    private static void registerFloat(String name, FloatSupplier primitive) {
        Supplier<Float> boxed = primitive::getAsFloat;
        vec1f_uniformMap.put(name, boxed);
        vec1f_defaultPrimitiveMap.put(name, primitive);
        vec1f_defaultBoxedMap.put(name, boxed);
    }

    private static void registerInt(String name, IntSupplier primitive) {
        Supplier<Integer> boxed = primitive::getAsInt;
        vec1i_uniformMap.put(name, boxed);
        vec1i_defaultPrimitiveMap.put(name, primitive);
        vec1i_defaultBoxedMap.put(name, boxed);
    }

    public static DirectBufferBinding getDirectBufferBinding(String name, Supplier<MappedBuffer> currentSupplier) {
        if (currentSupplier == null) {
            return null;
        }
        DirectBufferBinding binding = directBufferBindings.get(name);
        return (binding != null && binding.defaultSupplier() == currentSupplier) ? binding : null;
    }

    public static FloatSupplier getPrimitiveFloatSupplier(String name, Supplier<Float> currentSupplier) {
        if (currentSupplier == null) {
            return null;
        }
        return vec1f_defaultBoxedMap.get(name) == currentSupplier ? vec1f_defaultPrimitiveMap.get(name) : null;
    }

    public static IntSupplier getPrimitiveIntSupplier(String name, Supplier<Integer> currentSupplier) {
        if (currentSupplier == null) {
            return null;
        }
        return vec1i_defaultBoxedMap.get(name) == currentSupplier ? vec1i_defaultPrimitiveMap.get(name) : null;
    }

    public static void setupDefaultUniforms() {

        registerDirectBuffer(mat4f_uniformMap, "ModelViewMat",
                () -> SublevelRenderScope.isActive()
                        ? ScopedUniformResolver.buffer("ModelViewMat", "mat4", VRenderSystem::getModelViewMatrix)
                        : VRenderSystem.modelViewMatrix,
                VRenderSystem.modelViewMatrix.ptr, true);
        registerDirectBuffer(mat4f_uniformMap, "ProjMat",
                VRenderSystem::getProjectionMatrix,
                VRenderSystem.projectionMatrix.ptr, false);
        mat4f_uniformMap.put("MVP", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.mvp(VRenderSystem::getMVP)
                : VRenderSystem.getMVP());
        registerDirectBuffer(mat4f_uniformMap, "TextureMat",
                VRenderSystem::getTextureMatrix,
                VRenderSystem.TextureMatrix.ptr, false);
        if (ExternalRenderPathSupport.isExternalLodBridgeEnabled()) {
            mat4f_uniformMap.put("ExternalLodCombinedMatrix", ExternalTerrainRenderBridge::getCombinedMatrix);
        }

        registerInt("EndPortalLayers", () -> 15);
        registerInt("FogShape", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.intValue("FogShape", () -> RenderSystem.getShaderFogShape().getIndex())
                : RenderSystem.getShaderFogShape().getIndex());

        registerFloat("FogStart", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.floatValue("FogStart", RenderSystem::getShaderFogStart)
                : RenderSystem.getShaderFogStart());
        registerFloat("FogEnd", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.floatValue("FogEnd", RenderSystem::getShaderFogEnd)
                : RenderSystem.getShaderFogEnd());
        registerFloat("LineWidth", RenderSystem::getShaderLineWidth);
        registerFloat("GameTime", RenderSystem::getShaderGameTime);
        registerFloat("GlintAlpha", RenderSystem::getShaderGlintAlpha);
        registerFloat("AlphaCutout", () -> VRenderSystem.alphaCutout);
        registerFloat("SableSkyLightScale", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.floatValue("SableSkyLightScale", () -> 1.0f)
                : 1.0f);
        registerFloat("SableEnableNormalLighting", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.floatValue("SableEnableNormalLighting", () -> 0.0f)
                : 0.0f);
        registerFloat("SableShadowsEnabled", () -> SublevelRenderScope.isActive()
                ? ScopedUniformResolver.floatValue("SableShadowsEnabled", () -> 0.0f)
                : 0.0f);

        vec2f_uniformMap.put("ScreenSize", VRenderSystem::getScreenSize);

        registerDirectBuffer(vec3f_uniformMap, "Light0_Direction",
                () -> VRenderSystem.lightDirection0,
                VRenderSystem.lightDirection0.ptr, false);
        registerDirectBuffer(vec3f_uniformMap, "Light1_Direction",
                () -> VRenderSystem.lightDirection1,
                VRenderSystem.lightDirection1.ptr, false);
        registerDirectBuffer(vec3f_uniformMap, "ChunkOffset",
                () -> SublevelRenderScope.isActive()
                        ? ScopedUniformResolver.buffer("ChunkOffset", "vec3", () -> VRenderSystem.ChunkOffset)
                        : VRenderSystem.ChunkOffset,
                VRenderSystem.ChunkOffset.ptr, true);

        registerDirectBuffer(vec4f_uniformMap, "ColorModulator",
                VRenderSystem::getShaderColor,
                VRenderSystem.shaderColor.ptr, false);
        registerDirectBuffer(vec4f_uniformMap, "FogColor",
                () -> SublevelRenderScope.isActive()
                        ? ScopedUniformResolver.buffer("FogColor", "vec4", VRenderSystem::getShaderFogColor)
                        : VRenderSystem.shaderFogColor,
                VRenderSystem.shaderFogColor.ptr, true);
        if (ExternalRenderPathSupport.isExternalLodBridgeEnabled()) {
            vec4f_uniformMap.put("ExternalLodModelOffsetAndYOffset", ExternalTerrainRenderBridge::getModelOffsetAndYOffset);
            vec4f_uniformMap.put("ExternalLodRenderParams", ExternalTerrainRenderBridge::getRenderParams);
            vec4f_uniformMap.put("ExternalLodFogColor", ExternalTerrainRenderBridge::getFogColor);
            vec4f_uniformMap.put("ExternalLodFogParams", ExternalTerrainRenderBridge::getFogParams);
            vec4f_uniformMap.put("ExternalLodFogConfig", ExternalTerrainRenderBridge::getFogConfig);
            vec4f_uniformMap.put("ExternalLodHeightFogParams", ExternalTerrainRenderBridge::getHeightFogParams);
            vec4f_uniformMap.put("ExternalLodHeightFogConfig", ExternalTerrainRenderBridge::getHeightFogConfig);
            vec4f_uniformMap.put("ExternalLodNoiseParams", ExternalTerrainRenderBridge::getNoiseParams);
        }

    }
}
