package net.vulkanmod.compat.external;

import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.gl.GlRenderbuffer;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.gl.GlVertexArray;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.memory.MemoryType;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.SamplerTextureSlot;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.vulkan.VK10;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class DistantHorizonsDrawPathSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        float[] matrix = new float[16];
        float[] offset = {10f, 20f, 30f};
        float[] camera = {1f, 2f, 3f};
        float[] yOffset = {64f};

        check(DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, offset, null, yOffset),
                "DH accepts draws without uCameraPos");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(false, matrix, offset, null, yOffset),
                "legacy draws still require uCameraPos");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, new float[15], offset, null, yOffset),
                "short matrix rejected");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, null, null, yOffset),
                "missing model offset rejected");
        check(!DistantHorizonsUniformContract.hasRequiredUniformValues(true, matrix, offset, null, null),
                "missing world Y offset rejected");
        check(!DistantHorizonsUniformContract.hasUnsupportedFrameUniform(null), "DH 2.4.2 layout accepted");
        check(!DistantHorizonsUniformContract.hasUnsupportedFrameUniform(new float[] {0f}), "DH 3.3.x layout with uFrameMod8 accepted");

        // Offscreen default vs explicit directToMain override
        check(!ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer(
                        ExternalRenderPathSupport.Mode.EXPERIMENTAL, "true"),
                "directToMain defaults to false in EXPERIMENTAL mode");
        check(!ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer(
                        ExternalRenderPathSupport.Mode.EXPERIMENTAL, "true", "false"),
                "explicit directToMain=false stays offscreen");
        check(ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer(
                        ExternalRenderPathSupport.Mode.EXPERIMENTAL, "true", "true"),
                "explicit directToMain=true override works");

        // clipDepthZeroToOne state contract on VRenderSystem
        boolean prevClip = VRenderSystem.isClipDepthZeroToOne();
        try {
            VRenderSystem.setClipDepthZeroToOne(true);
            check(VRenderSystem.isClipDepthZeroToOne(), "clipDepthZeroToOne setter enables zero-to-one");
            VRenderSystem.setClipDepthZeroToOne(false);
            check(!VRenderSystem.isClipDepthZeroToOne(), "clipDepthZeroToOne setter restores negative-one-to-one");
        } finally {
            VRenderSystem.setClipDepthZeroToOne(prevClip);
        }

        // Dedicated sampler slots avoid unit-0 collisions
        check(SamplerTextureSlot.getTextureIdx("uBlockAtlas") == SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT,
                "uBlockAtlas maps to dedicated block atlas slot");
        check(SamplerTextureSlot.getTextureIdx("uLightMap") == SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT,
                "uLightMap maps to dedicated lightmap slot");
        check(SamplerTextureSlot.getTextureIdx("ExternalLodColor") == SamplerTextureSlot.EXTERNAL_LOD_COLOR_SLOT,
                "ExternalLodColor maps to dedicated composite color slot");
        check(SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT != 0
                        && SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT != 0
                        && SamplerTextureSlot.EXTERNAL_LOD_COLOR_SLOT != 0
                        && SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT != SamplerTextureSlot.EXTERNAL_LOD_LIGHTMAP_SLOT
                        && SamplerTextureSlot.EXTERNAL_LOD_ATLAS_SLOT != SamplerTextureSlot.EXTERNAL_LOD_COLOR_SLOT,
                "external LOD sampler slots are distinct and do not alias unit 0");

        // CustomVertexFormat.EXTERNAL_LOD carries 16-byte Position + Color + UBYTE×4 IrisData
        check(CustomVertexFormat.EXTERNAL_LOD.getVertexSize() == 16,
                "EXTERNAL_LOD vertex stride remains 16 bytes");
        check(CustomVertexFormat.ELEMENT_EXTERNAL_LOD_IRIS_DATA.type() == VertexFormatElement.Type.UBYTE
                        && CustomVertexFormat.ELEMENT_EXTERNAL_LOD_IRIS_DATA.usage() == VertexFormatElement.Usage.GENERIC
                        && CustomVertexFormat.ELEMENT_EXTERNAL_LOD_IRIS_DATA.count() == 4,
                "EXTERNAL_LOD loc 2 IrisData uses UBYTE×4 GENERIC (R8G8B8A8_UINT)");

        // DH does not double-subtract uCameraPos; legacy path still subtracts uCameraPos
        MappedBuffer modelOffsetBuf = new MappedBuffer(4 * Float.BYTES);
        ExternalTerrainRenderBridge.writeModelOffsetAndYOffset(modelOffsetBuf, true, offset, camera, yOffset);
        check(modelOffsetBuf.getFloat(0) == 10f && modelOffsetBuf.getFloat(4) == 20f
                        && modelOffsetBuf.getFloat(8) == 30f && modelOffsetBuf.getFloat(12) == 64f,
                "DH program keeps camera-relative uModelOffset intact");
        ExternalTerrainRenderBridge.writeModelOffsetAndYOffset(modelOffsetBuf, false, offset, camera, yOffset);
        check(modelOffsetBuf.getFloat(0) == 9f && modelOffsetBuf.getFloat(4) == 18f
                        && modelOffsetBuf.getFloat(8) == 27f && modelOffsetBuf.getFloat(12) == 64f,
                "legacy program subtracts uCameraPos from uModelOffset");

        // VAO layout validation (16-byte integer packed accepted; 14-byte / float quad rejected)
        GlVertexArray.Attribute dhPos = new GlVertexArray.Attribute(0, 4, GL11.GL_UNSIGNED_SHORT, false, true, 16, 0, null, 0);
        GlVertexArray.Attribute dhCol = new GlVertexArray.Attribute(1, 4, GL11.GL_UNSIGNED_BYTE, true, false, 16, 8, null, 0);
        GlVertexArray.Attribute badStride = new GlVertexArray.Attribute(0, 4, GL11.GL_UNSIGNED_SHORT, false, true, 14, 0, null, 0);
        GlVertexArray.Attribute floatQuad = new GlVertexArray.Attribute(0, 2, GL11.GL_FLOAT, false, false, 16, 0, null, 0);
        check(ExternalTerrainRenderBridge.isCompatibleVertexLayout(List.of(dhPos, dhCol), 64),
                "16-byte DH VAO layout accepted");
        check(!ExternalTerrainRenderBridge.isCompatibleVertexLayout(List.of(dhPos, dhCol), 62),
                "non-multiple-of-16 vertex buffer rejected");
        check(!ExternalTerrainRenderBridge.isCompatibleVertexLayout(List.of(badStride), 64),
                "14-byte mismatched stride rejected");
        check(!ExternalTerrainRenderBridge.isCompatibleVertexLayout(List.of(floatQuad), 64),
                "float quad VAO layout rejected from LOD shader");

        // Perspective far-clip extraction across forward-Z [-1,1] and reverse-Z [0,1]
        float near = 16f, far = 4096f;
        float[] forwardGl = new float[16];
        forwardGl[10] = -(far + near) / (far - near);
        forwardGl[11] = -1.0f;
        forwardGl[14] = -(2.0f * far * near) / (far - near);
        check(Math.abs(ExternalTerrainRenderBridge.extractFarClip(forwardGl, false) - far) < 1.0f,
                "extracts farClip from OpenGL forward-Z matrix");

        float[] reverseZ01 = new float[16];
        reverseZ01[10] = near / (far - near);
        reverseZ01[11] = -1.0f;
        reverseZ01[14] = (far * near) / (far - near);
        check(Math.abs(ExternalTerrainRenderBridge.extractFarClip(reverseZ01, true) - far) < 1.0f,
                "extracts farClip from zero-to-one reverse-Z matrix");

        // Translated view-projection matrix (non-zero t_z -> m15 = -t_z, m14 = A * t_z + B)
        float tz = -125.5f;
        float[] translatedForwardGl = forwardGl.clone();
        translatedForwardGl[14] = forwardGl[10] * tz + forwardGl[14];
        translatedForwardGl[15] = -tz;
        check(Math.abs(ExternalTerrainRenderBridge.extractFarClip(translatedForwardGl, false) - far) < 1.0f,
                "extracts farClip from translated view-projection matrix");

        // Explicit length vs end fog range resolution (block-space & normalized)
        float[] blockLen = ExternalTerrainRenderBridge.resolveFogRange(200f, 800f, false, 2048f, 16f);
        check(blockLen[0] == 200f && blockLen[1] == 1000f,
                "block-space fog length adds to start (200 + 800 = 1000)");
        float[] blockEnd = ExternalTerrainRenderBridge.resolveFogRange(200f, 800f, true, 2048f, 16f);
        check(blockEnd[0] == 200f && blockEnd[1] == 800f,
                "block-space fog end preserves explicit end (800)");
        float[] normLen = ExternalTerrainRenderBridge.resolveFogRange(0.4f, 0.6f, false, 2000f, 16f);
        check(Math.abs(normLen[0] - 800f) < 0.01f && Math.abs(normLen[1] - 2000f) < 0.01f,
                "normalized fog length scales start and start+length by fogScale");
        float[] normEnd = ExternalTerrainRenderBridge.resolveFogRange(0.4f, 0.9f, true, 2000f, 16f);
        check(Math.abs(normEnd[0] - 800f) < 0.01f && Math.abs(normEnd[1] - 1800f) < 0.01f,
                "normalized fog end scales explicit end by fogScale");

        // PipelineState.AssemblyRasterState bitmask isolation (GL_FRONT / GL_FRONT_AND_BACK must not corrupt topology)
        int[] cullModes = {
                VK10.VK_CULL_MODE_NONE,
                VK10.VK_CULL_MODE_FRONT_BIT,
                VK10.VK_CULL_MODE_BACK_BIT,
                VK10.VK_CULL_MODE_FRONT_AND_BACK
        };
        int[] frontFaces = {
                VK10.VK_FRONT_FACE_COUNTER_CLOCKWISE,
                VK10.VK_FRONT_FACE_CLOCKWISE
        };
        for (int cullMode : cullModes) {
            for (int frontFace : frontFaces) {
                int encoded = PipelineState.AssemblyRasterState.encode(
                        cullMode, VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, VK10.VK_POLYGON_MODE_FILL, frontFace);
                check(PipelineState.AssemblyRasterState.decodeTopology(encoded) == VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
                        "AssemblyRasterState preserves triangle topology for cullMode=" + cullMode + " frontFace=" + frontFace);
                check(PipelineState.AssemblyRasterState.decodePolygonMode(encoded) == VK10.VK_POLYGON_MODE_FILL,
                        "AssemblyRasterState preserves fill polygon mode");
                check(PipelineState.AssemblyRasterState.decodeCullMode(encoded) == cullMode,
                        "AssemblyRasterState preserves cullMode=" + cullMode);
                check(PipelineState.AssemblyRasterState.decodeFrontFace(encoded) == frontFace,
                        "AssemblyRasterState preserves frontFace=" + frontFace);
            }
        }

        // Dense vanilla fog threshold and non-dense Overworld far-fog sanity floor
        check(!ExternalTerrainRenderBridge.isDenseVanillaFog(72f, 96f),
                "clear Overworld 6-chunk render distance (96 blocks) does not trigger dense vanilla fog");
        check(!ExternalTerrainRenderBridge.isDenseVanillaFog(48f, 64f),
                "4-chunk Overworld fog (64 blocks) does not trigger dense vanilla fog");
        check(ExternalTerrainRenderBridge.isDenseVanillaFog(0f, 48f),
                "48-block short fog triggers dense vanilla fog");
        check(ExternalTerrainRenderBridge.isDenseVanillaFog(0f, 24f),
                "underwater/blindness short fog triggers dense vanilla fog");
        float[] flooredZero = ExternalTerrainRenderBridge.enforceNonDenseFarFogFloor(0f, 16f);
        check(flooredZero[0] == 0f && flooredZero[1] == 128f,
                "non-dense far fog floor prevents malformed [0..16] near white-out");
        float[] flooredSpan = ExternalTerrainRenderBridge.enforceNonDenseFarFogFloor(200f, 210f);
        check(flooredSpan[0] == 200f && flooredSpan[1] == 232f,
                "non-dense far fog floor enforces at least 32-block span above farStart");

        // uNoiseIntensity percentage normalization and [0..0.25] clamping
        check(Math.abs(ExternalTerrainRenderBridge.normalizeNoiseIntensity(0.05f) - 0.05f) < 1e-6f,
                "0..1 noise intensity preserved");
        check(Math.abs(ExternalTerrainRenderBridge.normalizeNoiseIntensity(5.0f) - 0.05f) < 1e-6f,
                "percentage noise intensity > 1.0 normalized by /100");
        check(Math.abs(ExternalTerrainRenderBridge.normalizeNoiseIntensity(50.0f) - 0.25f) < 1e-6f,
                "large percentage noise intensity clamped to 0.25");
        check(Math.abs(ExternalTerrainRenderBridge.normalizeNoiseIntensity(0.8f) - 0.25f) < 1e-6f,
                "excessive 0..1 noise intensity clamped to 0.25");
        check(ExternalTerrainRenderBridge.normalizeNoiseIntensity(-1.0f) == 0.0f
                        && ExternalTerrainRenderBridge.normalizeNoiseIntensity(Float.NaN) == 0.0f,
                "negative and NaN noise intensity clamped to 0.0");

        // Written-uniform fog capture ignores unwritten LevititeProgramReflection zero defaults
        int prevProgram = GlProgram.currentProgramId();
        int vsh = GlProgram.createShader(GL20.GL_VERTEX_SHADER);
        int fsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int fogProgram = GlProgram.createProgram();
        try {
            ExternalTerrainRenderBridge.clearBuffers();
            GlProgram.shaderSource(vsh, """
                    #version 330 core
                    layout(location = 0) in vec2 aPos;
                    out vec2 vUv;
                    void main() {
                        vUv = aPos;
                        gl_Position = vec4(aPos, 0.0, 1.0);
                    }
                    """);
            GlProgram.compileShader(vsh);
            GlProgram.shaderSource(fsh, """
                    #version 330 core
                    in vec2 vUv;
                    uniform vec4 uFogColor;
                    uniform float uFarFogStart;
                    uniform float uFarFogLength;
                    uniform float uFogScale;
                    out vec4 fragColor;
                    void main() {
                        fragColor = uFogColor;
                    }
                    """);
            GlProgram.compileShader(fsh);
            GlProgram.attachShader(fogProgram, vsh);
            GlProgram.attachShader(fogProgram, fsh);
            GlProgram.linkProgram(fogProgram);
            GlProgram.useProgram(fogProgram);

            check(GlProgram.getFloatUniform("uFarFogStart") != null,
                    "reflected fog shader pre-populates declared uniform storage");
            check(GlProgram.getWrittenFloatUniform("uFarFogStart") == null,
                    "unwritten reflected uniform returns null from getWrittenFloatUniform");
            check(!ExternalTerrainRenderBridge.captureDhFogUniforms(),
                    "captureDhFogUniforms ignores unwritten zero-initialized reflection defaults");
            check(!ExternalTerrainRenderBridge.hasCachedDhFogForTest(),
                    "unwritten reflection defaults do not populate cached DH fog");

            int locStart = GlProgram.getUniformLocation(fogProgram, "uFarFogStart");
            int locLength = GlProgram.getUniformLocation(fogProgram, "uFarFogLength");
            int locScale = GlProgram.getUniformLocation(fogProgram, "uFogScale");
            int locColor = GlProgram.getUniformLocation(fogProgram, "uFogColor");
            GlProgram.uniform1f(locStart, 0.4f);
            GlProgram.uniform1f(locLength, 0.6f);
            GlProgram.uniform1f(locScale, 2000.0f);
            GlProgram.uniform4f(locColor, 0.7f, 0.8f, 0.9f, 1.0f);

            check(GlProgram.getWrittenFloatUniform("uFarFogStart") != null,
                    "explicitly uploaded uniform is visible via getWrittenFloatUniform");
            check(ExternalTerrainRenderBridge.captureDhFogUniforms(),
                    "captureDhFogUniforms accepts explicitly uploaded fog uniforms");
            float[] capturedRange = ExternalTerrainRenderBridge.cachedDhFarRangeForTest();
            check(capturedRange != null
                            && Math.abs(capturedRange[0] - 800.0f) < 0.01f
                            && Math.abs(capturedRange[1] - 2000.0f) < 0.01f,
                    "captured written DH fog uniforms resolve to [800..2000]");
        } finally {
            GlProgram.useProgram(prevProgram);
            GlProgram.deleteProgram(fogProgram);
            GlProgram.deleteShader(vsh);
            GlProgram.deleteShader(fsh);
            ExternalTerrainRenderBridge.clearBuffers();
        }

        // Reflected DH shader with unwritten uWhiteWorld still recognized as DH program without uCameraPos
        int dhVsh = GlProgram.createShader(GL20.GL_VERTEX_SHADER);
        int dhFsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int dhProg = GlProgram.createProgram();
        try {
            GlProgram.shaderSource(dhVsh, """
                    #version 330 core
                    layout(location = 0) in vec3 aPos;
                    uniform mat4 uCombinedMatrix;
                    uniform vec3 uModelOffset;
                    uniform float uWorldYOffset;
                    uniform int uWhiteWorld;
                    out vec4 vColor;
                    void main() {
                        vColor = vec4(1.0);
                        gl_Position = uCombinedMatrix * vec4(aPos + uModelOffset, 1.0);
                    }
                    """);
            GlProgram.compileShader(dhVsh);
            GlProgram.shaderSource(dhFsh, """
                    #version 330 core
                    in vec4 vColor;
                    out vec4 fragColor;
                    void main() {
                        fragColor = vColor;
                    }
                    """);
            GlProgram.compileShader(dhFsh);
            GlProgram.attachShader(dhProg, dhVsh);
            GlProgram.attachShader(dhProg, dhFsh);
            GlProgram.linkProgram(dhProg);
            GlProgram.useProgram(dhProg);

            check(GlProgram.getIntUniform("uWhiteWorld") != null
                            && GlProgram.getWrittenIntUniform("uWhiteWorld") == null,
                    "reflected DH shader declares uWhiteWorld without marking it written");
            check(ExternalTerrainRenderBridge.isDhProgram(),
                    "isDhProgram recognizes reflected DH shader with unwritten uWhiteWorld");
            check(!ExternalTerrainRenderBridge.hasRequiredUniforms(true),
                    "hasRequiredUniforms rejects reflected DH shader before LOD uniforms are written");
            check(!ExternalTerrainRenderBridge.getBooleanUniform("uWhiteWorld"),
                    "unwritten reflected uWhiteWorld evaluates to false");

            int locMat = GlProgram.getUniformLocation(dhProg, "uCombinedMatrix");
            int locOff = GlProgram.getUniformLocation(dhProg, "uModelOffset");
            int locY = GlProgram.getUniformLocation(dhProg, "uWorldYOffset");
            GlProgram.uniformMatrix4fv(locMat, false, forwardGl);
            GlProgram.uniform3f(locOff, 10f, 20f, 30f);
            GlProgram.uniform1f(locY, 64f);

            check(ExternalTerrainRenderBridge.hasRequiredUniforms(true),
                    "reflected DH shader with written uCombinedMatrix/uModelOffset/uWorldYOffset passes without uCameraPos");
            check(!ExternalTerrainRenderBridge.getBooleanUniform("uWhiteWorld"),
                    "uWhiteWorld remains false while unwritten");
        } finally {
            GlProgram.useProgram(prevProgram);
            GlProgram.deleteProgram(dhProg);
            GlProgram.deleteShader(dhVsh);
            GlProgram.deleteShader(dhFsh);
        }

        // Same-attachment FBO no-op guard & dirtyDhColorImage retention across FBO ping-pong swaps
        int dhFbo = GlFramebuffer.genFramebufferId();
        int dhTexA = GlTexture.genTextureId();
        int dhTexB = GlTexture.genTextureId();
        int dhRb = GlRenderbuffer.genId();
        try {
            ExternalTerrainRenderBridge.clearBuffers();
            long beforeFirstAttach = ExternalTerrainRenderBridge.retiredRenderPassCountForTest();
            GlFramebuffer.namedFramebufferTexture(dhFbo, GL30.GL_COLOR_ATTACHMENT0, dhTexA, 0);
            long afterFirstAttach = ExternalTerrainRenderBridge.retiredRenderPassCountForTest();
            check(afterFirstAttach == beforeFirstAttach + 1,
                    "initial FBO color texture attachment runs prepareAttachmentMutation once");

            GlFramebuffer.namedFramebufferTexture(dhFbo, GL30.GL_COLOR_ATTACHMENT0, dhTexA, 0);
            check(ExternalTerrainRenderBridge.retiredRenderPassCountForTest() == afterFirstAttach,
                    "identical namedFramebufferTexture re-bind is a no-op without retiring render pass");

            GlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, dhFbo);
            GlFramebuffer.framebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, dhTexA, 0);
            check(ExternalTerrainRenderBridge.retiredRenderPassCountForTest() == afterFirstAttach,
                    "identical framebufferTexture2D re-bind (DH GLState.close pattern) is a no-op");

            GlFramebuffer.namedFramebufferRenderbuffer(dhFbo, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, dhRb);
            long afterRbAttach = ExternalTerrainRenderBridge.retiredRenderPassCountForTest();
            check(afterRbAttach == afterFirstAttach + 1,
                    "initial FBO depth renderbuffer attachment runs prepareAttachmentMutation once");

            GlFramebuffer.namedFramebufferRenderbuffer(dhFbo, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, dhRb);
            GlFramebuffer.framebufferRenderbuffer(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, dhRb);
            check(ExternalTerrainRenderBridge.retiredRenderPassCountForTest() == afterRbAttach,
                    "identical renderbuffer re-bind is a no-op without retiring render pass");

            GlFramebuffer fbObj = GlFramebuffer.getFramebuffer(dhFbo);
            VulkanImage fakeDhColor = (VulkanImage) VUtil.UNSAFE.allocateInstance(VulkanImage.class);
            VulkanImage unrelatedImage = (VulkanImage) VUtil.UNSAFE.allocateInstance(VulkanImage.class);
            ExternalTerrainRenderBridge.setPendingDhColorForTest(fbObj, fakeDhColor, true);
            check(ExternalTerrainRenderBridge.hasPendingCompositeForTest()
                            && ExternalTerrainRenderBridge.pendingDhColorImageForTest() == fakeDhColor,
                    "pending DH color image recorded for composite");

            // Actual attachment swap retires the FBO pass, but must retain dirtyDhColorImage for composite.
            GlFramebuffer.framebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, dhTexB, 0);
            check(ExternalTerrainRenderBridge.retiredRenderPassCountForTest() == afterRbAttach + 1,
                    "mutating FBO to a different texture retires previous render pass");
            check(ExternalTerrainRenderBridge.hasPendingCompositeForTest()
                            && ExternalTerrainRenderBridge.pendingDhColorImageForTest() == fakeDhColor,
                    "dirtyDhColorImage survives FBO attachment swap / render pass retirement");

            ExternalTerrainRenderBridge.onTextureImageInvalidated(unrelatedImage);
            check(ExternalTerrainRenderBridge.pendingDhColorImageForTest() == fakeDhColor,
                    "invalidating an unrelated VulkanImage does not clear dirtyDhColorImage");

            ExternalTerrainRenderBridge.onTextureImageInvalidated(fakeDhColor);
            check(!ExternalTerrainRenderBridge.hasPendingCompositeForTest()
                            && ExternalTerrainRenderBridge.pendingDhColorImageForTest() == null,
                    "invalidating the tracked dirtyDhColorImage clears pending composite");
        } finally {
            GlFramebuffer.resetBoundFramebuffer();
            GlFramebuffer.deleteFramebuffer(dhFbo);
            GlTexture.glDeleteTextures(dhTexA);
            GlTexture.glDeleteTextures(dhTexB);
            GlRenderbuffer.deleteRenderbuffer(dhRb);
            ExternalTerrainRenderBridge.clearBuffers();
        }

        // DH 3.3.3 GlDhCopyShader (uCopyTexture) & GlDhApplyShader (uSourceColorTexture) apply-pass detection
        int copyVsh = GlProgram.createShader(GL20.GL_VERTEX_SHADER);
        int copyFsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int copyProg = GlProgram.createProgram();
        int applyFsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int applyProg = GlProgram.createProgram();
        int otherFsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int otherProg = GlProgram.createProgram();
        try {
            GlProgram.shaderSource(copyVsh, """
                    #version 330 core
                    layout(location = 0) in vec2 aPos;
                    out vec2 vUv;
                    void main() {
                        vUv = aPos;
                        gl_Position = vec4(aPos, 0.0, 1.0);
                    }
                    """);
            GlProgram.compileShader(copyVsh);

            GlProgram.shaderSource(copyFsh, """
                    #version 330 core
                    in vec2 vUv;
                    uniform sampler2D uCopyTexture;
                    out vec4 fragColor;
                    void main() {
                        fragColor = texture(uCopyTexture, vUv);
                    }
                    """);
            GlProgram.compileShader(copyFsh);
            GlProgram.attachShader(copyProg, copyVsh);
            GlProgram.attachShader(copyProg, copyFsh);
            GlProgram.linkProgram(copyProg);
            GlProgram.useProgram(copyProg);
            check(ExternalTerrainRenderBridge.isApplyPassProgram(),
                    "isApplyPassProgram recognizes DH 3.3.3 GlDhCopyShader (uCopyTexture)");

            GlProgram.shaderSource(applyFsh, """
                    #version 330 core
                    in vec2 vUv;
                    uniform sampler2D uSourceColorTexture;
                    out vec4 fragColor;
                    void main() {
                        fragColor = texture(uSourceColorTexture, vUv);
                    }
                    """);
            GlProgram.compileShader(applyFsh);
            GlProgram.attachShader(applyProg, copyVsh);
            GlProgram.attachShader(applyProg, applyFsh);
            GlProgram.linkProgram(applyProg);
            GlProgram.useProgram(applyProg);
            check(ExternalTerrainRenderBridge.isApplyPassProgram(),
                    "isApplyPassProgram recognizes DH 3.3.3 GlDhApplyShader (uSourceColorTexture)");

            GlProgram.shaderSource(otherFsh, """
                    #version 330 core
                    in vec2 vUv;
                    uniform vec4 uPlainColor;
                    out vec4 fragColor;
                    void main() {
                        fragColor = uPlainColor;
                    }
                    """);
            GlProgram.compileShader(otherFsh);
            GlProgram.attachShader(otherProg, copyVsh);
            GlProgram.attachShader(otherProg, otherFsh);
            GlProgram.linkProgram(otherProg);
            GlProgram.useProgram(otherProg);
            check(!ExternalTerrainRenderBridge.isApplyPassProgram(),
                    "isApplyPassProgram rejects unrelated shader program");
        } finally {
            GlProgram.useProgram(prevProgram);
            GlProgram.deleteProgram(copyProg);
            GlProgram.deleteProgram(applyProg);
            GlProgram.deleteProgram(otherProg);
            GlProgram.deleteShader(copyVsh);
            GlProgram.deleteShader(copyFsh);
            GlProgram.deleteShader(applyFsh);
            GlProgram.deleteShader(otherFsh);
        }

        // DH 3.3.3 fog mix modes (SPHERICAL/IGNORE_HEIGHT disable height fog, MAX enables it) & 1/farClip scale
        check(Math.abs(ExternalTerrainRenderBridge.resolveFogScale(1.0f / 2048.0f, 1024.0f) - 2048.0f) < 0.01f,
                "resolveFogScale inverts DH 3.3.3 reciprocal uFogScale (1/farClip)");
        check(Math.abs(ExternalTerrainRenderBridge.resolveFogScale(2000.0f, 1024.0f) - 2000.0f) < 0.01f,
                "resolveFogScale preserves block-space uFogScale > 16");
        check(Math.abs(ExternalTerrainRenderBridge.resolveVerticalScale(1.0f / 256.0f, 128.0f) - 256.0f) < 0.01f,
                "resolveVerticalScale inverts DH 3.3.3 reciprocal uFogVerticalScale");

        int dhFogVsh = GlProgram.createShader(GL20.GL_VERTEX_SHADER);
        int dhFogFsh = GlProgram.createShader(GL20.GL_FRAGMENT_SHADER);
        int dhFogProg = GlProgram.createProgram();
        try {
            ExternalTerrainRenderBridge.clearBuffers();
            GlProgram.shaderSource(dhFogVsh, """
                    #version 330 core
                    layout(location = 0) in vec2 aPos;
                    void main() { gl_Position = vec4(aPos, 0.0, 1.0); }
                    """);
            GlProgram.compileShader(dhFogVsh);
            GlProgram.shaderSource(dhFogFsh, """
                    #version 330 core
                    uniform vec4 uFogColor;
                    uniform float uFogScale;
                    uniform float uFogVerticalScale;
                    uniform int uFogFalloffType;
                    uniform float uFarFogStart;
                    uniform float uFarFogLength;
                    uniform float uFarFogMin;
                    uniform float uFarFogRange;
                    uniform float uFarFogDensity;
                    uniform int uUseSphericalFog;
                    uniform int uHeightFogEnabled;
                    uniform int uHeightFogMixingMode;
                    uniform int uHeightFogFalloffType;
                    uniform float uHeightFogStart;
                    uniform float uHeightFogLength;
                    uniform float uHeightFogMin;
                    uniform float uHeightFogRange;
                    uniform float uHeightFogBaseHeight;
                    uniform float uHeightFogDensity;
                    uniform int uHeightBasedOnCamera;
                    uniform int uHeightFogAppliesUp;
                    uniform int uHeightFogAppliesDown;
                    uniform float uCameraBlockYPos;
                    out vec4 fragColor;
                    void main() { fragColor = uFogColor; }
                    """);
            GlProgram.compileShader(dhFogFsh);
            GlProgram.attachShader(dhFogProg, dhFogVsh);
            GlProgram.attachShader(dhFogProg, dhFogFsh);
            GlProgram.linkProgram(dhFogProg);
            GlProgram.useProgram(dhFogProg);

            // User default DistantHorizons.toml: SPHERICAL (mixMode=0, heightFogEnabled=0) with non-zero height params uploaded
            GlProgram.uniform4f(GlProgram.getUniformLocation(dhFogProg, "uFogColor"), 0.7f, 0.8f, 1.0f, 1.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFogScale"), 1.0f / 2048.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFogVerticalScale"), 1.0f / 256.0f);
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uFogFalloffType"), 2);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFarFogStart"), 0.4f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFarFogLength"), 0.6f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFarFogMin"), 0.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFarFogRange"), 1.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uFarFogDensity"), 2.5f);
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uUseSphericalFog"), 1);
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uHeightFogEnabled"), 0);
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uHeightFogMixingMode"), 0);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uHeightFogStart"), 0.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uHeightFogLength"), 0.6f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uHeightFogBaseHeight"), 80.0f);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uHeightFogDensity"), 20.0f);

            check(ExternalTerrainRenderBridge.captureDhFogUniforms(),
                    "captures DH 3.3.3 fog uniforms");
            float[] dhFarRange = ExternalTerrainRenderBridge.cachedDhFarRangeForTest();
            check(dhFarRange != null
                            && Math.abs(dhFarRange[0] - 819.2f) < 0.1f
                            && Math.abs(dhFarRange[1] - 2048.0f) < 0.1f,
                    "DH 3.3.3 reciprocal uFogScale resolves [0.4, +0.6] to [819.2..2048.0]");
            check(ExternalTerrainRenderBridge.cachedDhFogFalloffTypeForTest() == 2,
                    "captures EXP^2 far fog falloff type");
            check(Math.abs(ExternalTerrainRenderBridge.cachedDhFarFogDensityForTest() - 2.5f) < 1e-4f,
                    "preserves raw DH far fog density (2.5) without 0..1 clamping");
            check(ExternalTerrainRenderBridge.cachedDhHeightFogMixModeForTest() == 0,
                    "captures SPHERICAL height fog mix mode 0");
            check(!ExternalTerrainRenderBridge.cachedDhHeightFogActiveForTest(),
                    "SPHERICAL mixMode=0 disables height fog even when uHeightFogDensity=20 is uploaded");

            // IGNORE_HEIGHT / CYLINDRICAL (mixMode=1) still disables height fog even if uHeightFogEnabled=1
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uHeightFogEnabled"), 1);
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uHeightFogMixingMode"), 1);
            ExternalTerrainRenderBridge.captureDhFogUniforms();
            check(!ExternalTerrainRenderBridge.cachedDhHeightFogActiveForTest(),
                    "IGNORE_HEIGHT mixMode=1 keeps height fog disabled");

            // MAX (mixMode=2) with uHeightFogEnabled=1 activates height fog
            GlProgram.uniform1i(GlProgram.getUniformLocation(dhFogProg, "uHeightFogMixingMode"), 2);
            GlProgram.uniform1f(GlProgram.getUniformLocation(dhFogProg, "uHeightFogRange"), 1.0f);
            ExternalTerrainRenderBridge.captureDhFogUniforms();
            check(ExternalTerrainRenderBridge.cachedDhHeightFogActiveForTest()
                            && ExternalTerrainRenderBridge.cachedDhHeightFogMixModeForTest() == 2,
                    "MAX mixMode=2 with uHeightFogEnabled=1 activates height fog");
        } finally {
            GlProgram.useProgram(prevProgram);
            GlProgram.deleteProgram(dhFogProg);
            GlProgram.deleteShader(dhFogVsh);
            GlProgram.deleteShader(dhFogFsh);
            ExternalTerrainRenderBridge.clearBuffers();
        }

        // Batched GPU_MEM upload selection (discrete DeviceLocalMemory + UploadManager -> batched upload)
        MemoryType deviceLocalSentinel = (MemoryType) VUtil.UNSAFE.allocateInstance(MemoryTypes.DeviceLocalMemory.class);
        check(ExternalTerrainRenderBridge.shouldUseBatchedGpuUpload(deviceLocalSentinel, true),
                "DeviceLocalMemory with UploadManager uses batched GPU_MEM upload");
        check(!ExternalTerrainRenderBridge.shouldUseBatchedGpuUpload(deviceLocalSentinel, false),
                "DeviceLocalMemory without UploadManager does not attempt null UploadManager");
        check(!ExternalTerrainRenderBridge.shouldUseBatchedGpuUpload(null, true),
                "null GPU_MEM safely falls back to direct HOST_MEM upload");

        // Shader & pipeline JSON contract checks
        String lodVsh = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod/lod.vsh"));
        check(!lodVsh.contains("0.99990") && !lodVsh.contains("0.000095"),
                "lod.vsh has no [0.99990, 0.999995] depth compression");
        check(lodVsh.contains("clipDepthZeroToOne"), "lod.vsh honors clipDepthZeroToOne");
        check(lodVsh.contains("micro & 1u") && lodVsh.contains("micro & 2u")
                        && lodVsh.contains("micro & 16u") && lodVsh.contains("micro & 32u"),
                "lod.vsh applies X and Z micro-offset bits");
        check(!lodVsh.contains("micro & 4u") && !lodVsh.contains("micro & 8u") && !lodVsh.contains("float my"),
                "lod.vsh omits disabled DH 3.3.3 Y micro-offset bits");
        check(lodVsh.contains("localPos.y + worldYOffset"),
                "lod.vsh computes vertexWorldY from localPos.y + worldYOffset");
        check(lodVsh.contains("layout (push_constant)") && lodVsh.contains("ExternalLodModelOffsetAndYOffset"),
                "lod.vsh reads per-section ExternalLodModelOffsetAndYOffset from push constants");
        check(lodVsh.contains("in uvec4 IrisData") && lodVsh.contains("IrisData.z | (IrisData.w << 8u)")
                        && lodVsh.contains("flat out uvec2 vertexNormalAndTile"),
                "lod.vsh unpacks DH 3.3.3 IrisData normal index and 16-bit texture tile ID");

        String lodFsh = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod/lod.fsh"));
        check(lodFsh.contains("ExternalLodFogColor") && lodFsh.contains("ExternalLodFogParams")
                        && lodFsh.contains("ExternalLodFogConfig") && lodFsh.contains("ExternalLodHeightFogConfig"),
                "lod.fsh applies DH 3.3.3 far and height fog contracts");
        check(lodFsh.contains("layout (binding = 2) uniform sampler2D uBlockAtlas")
                        && lodFsh.contains("blockFaceUv") && lodFsh.contains("tileId % 256u")
                        && lodFsh.contains("tileId / 256u"),
                "lod.fsh samples uBlockAtlas using DH 3.3.3 256x16px tile layout");
        check(lodFsh.contains("length(vertexWorldPos.xz)"),
                "lod.fsh uses 2D horizontal distance for uClipDistance clipping");
        check(lodFsh.contains("(!hasBlockAtlas || tileId == 0u)"),
                "lod.fsh disables fake block noise on textured tiles (including water)");
        check(lodFsh.contains("evaluateFogCurve") && lodFsh.contains("mixFogThickness")
                        && lodFsh.contains("heightEnabled && heightMixMode > 1"),
                "lod.fsh implements DH 3.3.3 fog curves and disables height fog for mixMode <= 1");

        String lodJson = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod/external_lod.json"));
        check(!lodJson.contains("\"blend\"") && !lodJson.contains("\"Padding\""),
                "external_lod.json omits dead blend block and obsolete Padding attribute");
        check(lodJson.contains("\"IrisData\"") && lodJson.contains("\"uBlockAtlas\"")
                        && lodJson.contains("\"PushConstants\"")
                        && lodJson.contains("\"ExternalLodModelOffsetAndYOffset\"")
                        && lodJson.contains("\"ExternalLodFogConfig\"")
                        && lodJson.contains("\"ExternalLodHeightFogConfig\""),
                "external_lod.json declares IrisData, uBlockAtlas, PushConstants, and DH 3.3.3 fog UBO fields");

        String compVsh = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod_composite/composite.vsh"));
        String compGlVsh = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod_composite/composite_gl.vsh"));
        String compFsh = Files.readString(Path.of("common/src/main/resources/assets/vulkanmod/shaders/basic/external_lod_composite/composite.fsh"));
        check(compVsh.contains("1.0, 1.0)") && compGlVsh.contains("1.0, 1.0)"),
                "composite vertex shaders place fullscreen triangle at z=1.0 for GL_EQUAL masking");
        check(compFsh.contains("ExternalLodColor"), "composite fragment shader samples ExternalLodColor");

        System.out.println("DistantHorizonsDrawPathSmokeTest: " + checks + " checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
