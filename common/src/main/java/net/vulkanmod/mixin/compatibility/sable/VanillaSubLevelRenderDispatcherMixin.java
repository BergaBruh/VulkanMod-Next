package net.vulkanmod.mixin.compatibility.sable;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.path.RenderPath;
import net.vulkanmod.compat.path.RenderPathOwnership;
import net.vulkanmod.compat.render.RenderStateSnapshot;
import net.vulkanmod.compat.sable.render.SublevelRenderScope;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.render.chunk.TerrainRenderState;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.VRenderSystem;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "dev.ryanhcode.sable.sublevel.render.dispatcher.VanillaSubLevelRenderDispatcher", remap = false)
public abstract class VanillaSubLevelRenderDispatcherMixin {
    @Unique
    private static void vulkanmod$rebindMainTargetAfterExternalLod() {
        if (ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer()
                && RenderPathOwnership.isPathActive(RenderPath.LOD_TERRAIN)) {
            if (GlFramebuffer.getBoundId() != 0) {
                GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            }
            if (VRenderSystem.clearDepthValue != 1.0f) {
                VRenderSystem.clearDepth(1.0);
            }
        }
    }

    @WrapMethod(method = "renderSectionLayer(Ljava/lang/Iterable;Lnet/minecraft/client/renderer/RenderType;Lnet/minecraft/client/renderer/ShaderInstance;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;F)V", remap = false, require = 1)
    private void vulkanmod$sectionLayerScope(Iterable<?> levels, RenderType renderType, ShaderInstance shader,
                                            double cameraX, double cameraY, double cameraZ,
                                            Matrix4f modelView, Matrix4f projection, float partialTick,
                                            Operation<Void> original) {
        vulkanmod$rebindMainTargetAfterExternalLod();
        SublevelRenderScope.Pass pass = renderType == RenderType.translucent()
                ? SublevelRenderScope.Pass.TRANSLUCENT : SublevelRenderScope.Pass.TERRAIN;
        RenderStateSnapshot snapshot = new RenderStateSnapshot();
        float previousAlphaCutout = VRenderSystem.alphaCutout;
        try (var scope = SublevelRenderScope.enter(pass, shader, () -> {
            VRenderSystem.alphaCutout = previousAlphaCutout;
            snapshot.restore();
        })) {
            TerrainRenderState.prepareWorldTerrainState();
            renderType.setupRenderState();
            TerrainRenderType terrainRenderType = TerrainRenderType.get(renderType);
            if (terrainRenderType != null) {
                terrainRenderType.setCutoutUniform();
            }
            GlFramebuffer.ensureDrawFramebufferRendering();
            original.call(levels, renderType, shader, cameraX, cameraY, cameraZ, modelView, projection, partialTick);
        }
    }

    @WrapMethod(method = "renderAfterSections(Ljava/lang/Iterable;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;F)V", remap = false, require = 1)
    private void vulkanmod$afterSectionsScope(Iterable<?> levels, double cameraX, double cameraY, double cameraZ,
                                             Matrix4f modelView, Matrix4f projection, float partialTick,
                                             Operation<Void> original) {
        vulkanmod$rebindMainTargetAfterExternalLod();
        RenderStateSnapshot snapshot = new RenderStateSnapshot();
        try (var scope = SublevelRenderScope.enter(SublevelRenderScope.Pass.AFTER_SECTIONS, null, snapshot::restore)) {
            GlFramebuffer.ensureDrawFramebufferRendering();
            original.call(levels, cameraX, cameraY, cameraZ, modelView, projection, partialTick);
        }
    }

    @WrapMethod(method = "renderBlockEntities(Ljava/lang/Iterable;Ldev/ryanhcode/sable/sublevel/render/dispatcher/SubLevelRenderDispatcher$BlockEntityRenderer;DDDF)V", remap = false, require = 1)
    private void vulkanmod$blockEntitiesScope(Iterable<?> levels, @Coerce Object blockEntityRenderer,
                                             double cameraX, double cameraY, double cameraZ, float partialTick,
                                             Operation<Void> original) {
        vulkanmod$rebindMainTargetAfterExternalLod();
        RenderStateSnapshot snapshot = new RenderStateSnapshot();
        try (var scope = SublevelRenderScope.enter(SublevelRenderScope.Pass.BLOCK_ENTITIES, null, snapshot::restore)) {
            GlFramebuffer.ensureDrawFramebufferRendering();
            original.call(levels, blockEntityRenderer, cameraX, cameraY, cameraZ, partialTick);
        }
    }
}
