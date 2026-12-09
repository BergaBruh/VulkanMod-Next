package net.vulkanmod.compat.opengl;

import net.vulkanmod.compat.external.ExternalRenderPathSupport;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.compat.gl.TextureUnitLimits;
import net.vulkanmod.gl.GlBuffer;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.gl.GlVertexArray;
import net.vulkanmod.mixin.MixinPlugin;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class DhGlCompatPerfSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        testGlVertexArrayDirtyTrackingAndSlots();
        testGlVertexArrayFastTableAndInvalidFormatRejection();
        testGlBufferBindCachingAndConcurrency();
        testGlBufferExternalLodUploadAttachmentAndHighIds();
        testGlProgramUniformCachingAndInvalidation();
        testGlProgramScalarFastPathsAndReflectionParity();
        testGlDirectDispatchParity();
        testGlFramebufferAndTextureFastPaths();
        testGlTrampolinesTypedDispatchAndNativeAbi();
        testGlDrawOptionsAndExternalRenderPathCaching();
        testDhMixinGatingWhenDhAbsent();

        System.out.println("DhGlCompatPerfSmokeTest: " + checks + " checks passed");
    }

    private static void testGlVertexArrayDirtyTrackingAndSlots() throws Exception {
        int prevVao = GlVertexArray.boundId();
        int vao = GlVertexArray.genVertexArray();
        int vbo1 = GlBuffer.glGenBuffers();
        int vbo2 = GlBuffer.glGenBuffers();
        int ebo0 = GlBuffer.glGenBuffers();
        try {
            // Give VAO 0 an element buffer so we can verify deleteVertexArray restores VAO 0's cached state.
            GlVertexArray.bindVertexArray(0);
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, ebo0);
            check(GlVertexArray.elementBuffer() != null && GlVertexArray.elementBuffer().getId() == ebo0,
                    "VAO 0 records element buffer binding");

            GlVertexArray.bindVertexArray(vao);
            check(GlVertexArray.boundId() == vao, "bound VAO ID tracks bindVertexArray");
            check(GlVertexArray.elementBuffer() == null, "fresh VAO has no element buffer");

            // Redundant bind of same VAO is a safe no-op.
            GlVertexArray.bindVertexArray(vao);
            check(GlVertexArray.boundId() == vao, "redundant bindVertexArray keeps bound VAO");

            // Configure valid 16-byte DH packed LOD layout on attributes 0, 1, 2.
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo1);
            GlVertexArray.enableVertexAttribArray(0);
            GlVertexArray.enableVertexAttribArray(1);
            GlVertexArray.enableVertexAttribArray(2);
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            GlVertexArray.vertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, 16, 8L);
            GlVertexArray.vertexAttribIPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, 16, 12L);

            check(isBoundExternalLodLayoutDirty(), "initial attribute setup marks LOD layout dirty");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L), "16-byte DH packed layout validates");
            check(!isBoundExternalLodLayoutDirty(), "layout validation clears externalLodLayoutDirty");
            check(GlVertexArray.resolveExternalLodVertexBuffer(null).getId() == vbo1,
                    "resolveExternalLodVertexBuffer returns slot 0 VBO");

            // Buffer-only rebind + identical pointer/enable/divisor calls MUST NOT dirty the layout!
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo2);
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            GlVertexArray.vertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, 16, 8L);
            GlVertexArray.vertexAttribIPointer(2, 4, GL11C.GL_UNSIGNED_BYTE, 16, 12L);
            GlVertexArray.enableVertexAttribArray(0);
            GlVertexArray.enableVertexAttribArray(1);
            GlVertexArray.enableVertexAttribArray(2);
            GlVertexArray.vertexAttribDivisor(0, 0);
            GlVertexArray.vertexAttribDivisor(1, 0);
            GlVertexArray.vertexAttribDivisor(2, 0);
            GlVertexArray.disableVertexAttribArray(15); // already disabled -> no-op

            check(!isBoundExternalLodLayoutDirty(),
                    "buffer-only pointer update and redundant enable/disable/divisor do not dirty LOD layout");
            check(GlVertexArray.resolveExternalLodVertexBuffer(null).getId() == vbo2,
                    "buffer-only pointer update still updates slot 0 buffer binding");
            check(GlVertexArray.getVertexAttribi(0, GL20C.GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING) == vbo2,
                    "getVertexAttribi reports updated buffer binding");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L),
                    "cached valid LOD layout remains valid after buffer-only change");

            // Stride change MUST dirty and reject incompatible 14-byte layout.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 14, 0L);
            check(isBoundExternalLodLayoutDirty(), "stride change marks LOD layout dirty");
            check(!GlVertexArray.isCompatibleExternalLodLayout(64L), "14-byte stride rejected after dirty recompute");
            check(!isBoundExternalLodLayoutDirty(), "recompute clears dirty flag after rejection");

            // Restore valid stride -> dirty & valid again.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            check(isBoundExternalLodLayoutDirty(), "restoring stride marks LOD layout dirty");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L), "restored 16-byte stride accepted");

            // Type change on slot 0 to GL_FLOAT MUST dirty and reject.
            GlVertexArray.vertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, 16, 0L);
            check(isBoundExternalLodLayoutDirty(), "type change marks LOD layout dirty");
            check(!GlVertexArray.isCompatibleExternalLodLayout(64L), "GL_FLOAT position attribute rejected");

            // Restore slot 0 integer attribute.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            check(GlVertexArray.isCompatibleExternalLodLayout(64L), "restored integer position attribute accepted");

            // Non-zero offset on slot 0 MUST dirty and reject.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 4L);
            check(isBoundExternalLodLayoutDirty(), "offset change marks LOD layout dirty");
            check(!GlVertexArray.isCompatibleExternalLodLayout(64L), "non-zero slot 0 offset rejected");

            // Restore offset 0.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            check(GlVertexArray.isCompatibleExternalLodLayout(64L), "restored offset 0 accepted");

            // Divisor change on enabled slot 1 MUST dirty and reject.
            GlVertexArray.vertexAttribDivisor(1, 1);
            check(isBoundExternalLodLayoutDirty(), "divisor change marks LOD layout dirty");
            check(!GlVertexArray.isCompatibleExternalLodLayout(64L), "instanced divisor != 0 rejected");
            check(GlVertexArray.getVertexAttribDivisor(1) == 1, "divisor query returns 1");

            // Restore divisor 0.
            GlVertexArray.vertexAttribDivisor(1, 0);
            check(isBoundExternalLodLayoutDirty(), "restoring divisor 0 marks LOD layout dirty");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L), "restored divisor 0 accepted");

            // Disable slot 0 -> lowest enabled attribute becomes slot 1; enabledMask tracks properly.
            GlVertexArray.disableVertexAttribArray(0);
            check(isBoundExternalLodLayoutDirty(), "disabling enabled attribute marks LOD layout dirty");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L),
                    "remaining enabled slots 1 and 2 remain compatible after disabling slot 0");
            check(!isBoundExternalLodLayoutDirty(), "recompute clears dirty flag");

            // Mutating a disabled slot does not dirty layout until that slot is re-enabled.
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 14, 0L);
            check(!isBoundExternalLodLayoutDirty(), "pointer change on disabled slot does not dirty layout");
            GlVertexArray.enableVertexAttribArray(0);
            check(isBoundExternalLodLayoutDirty(), "re-enabling modified slot marks layout dirty");
            check(!GlVertexArray.isCompatibleExternalLodLayout(64L),
                    "re-enabled slot with 14-byte stride is rejected");
            GlVertexArray.disableVertexAttribArray(0);
            check(GlVertexArray.attributes().size() == 2
                            && GlVertexArray.attributes().get(0).location() == 1
                            && GlVertexArray.attributes().get(1).location() == 2,
                    "attributes() returns remaining enabled slots in ascending order");
            check(GlVertexArray.resolveExternalLodVertexBuffer(null).getId() == vbo2,
                    "resolveExternalLodVertexBuffer falls back to lowest enabled attribute (slot 1)");

            // Out-of-bounds indices are safely ignored.
            GlVertexArray.enableVertexAttribArray(-1);
            GlVertexArray.enableVertexAttribArray(16);
            GlVertexArray.disableVertexAttribArray(16);
            check(GlVertexArray.attributes().size() == 2, "out-of-bounds attribute indices ignored");

            // Deleting bound VAO restores VAO 0 AND VAO 0's cached ArrayState.
            GlVertexArray.deleteVertexArray(vao);
            check(GlVertexArray.boundId() == 0, "deleting bound VAO resets boundId to 0");
            check(GlVertexArray.elementBuffer() != null && GlVertexArray.elementBuffer().getId() == ebo0,
                    "deleting bound VAO restores VAO 0 element buffer state");

            // Deleting buffer clears elementBuffer reference on VAO 0.
            GlBuffer.glDeleteBuffers(ebo0);
            check(GlVertexArray.elementBuffer() == null, "deleting buffer clears VAO elementBuffer reference");
        } finally {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, 0);
            GlVertexArray.deleteVertexArray(vao);
            GlBuffer.glDeleteBuffers(vbo1);
            GlBuffer.glDeleteBuffers(vbo2);
            GlBuffer.glDeleteBuffers(ebo0);
            GlVertexArray.bindVertexArray(prevVao);
        }
    }

    private static void testGlBufferBindCachingAndConcurrency() throws Exception {
        int b1 = GlBuffer.glGenBuffers();
        int b2 = GlBuffer.glGenBuffers();
        int ebo1 = GlBuffer.glGenBuffers();
        int ebo2 = GlBuffer.glGenBuffers();
        int implicitId = 987654;
        try {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, b1);
            GlBuffer firstRef = GlBuffer.getArrayBufferBound();
            check(firstRef != null && firstRef.getId() == b1, "initial GL_ARRAY_BUFFER bind succeeds");

            // Same-ID fast path keeps identical GlBuffer instance.
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, b1);
            check(GlBuffer.getArrayBufferBound() == firstRef, "same-ID bind hits fast path with identical instance");

            // Different-ID fast cache hit switches cleanly.
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, b2);
            check(GlBuffer.getArrayBufferBound() != null && GlBuffer.getArrayBufferBound().getId() == b2,
                    "different-ID bind updates bound array buffer");

            // Unbind 0 and redundant unbind 0.
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            check(GlBuffer.getArrayBufferBound() == null, "bind 0 clears GL_ARRAY_BUFFER");
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            check(GlBuffer.getArrayBufferBound() == null, "redundant bind 0 stays null");

            // Element array buffer fast paths.
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, ebo1);
            GlBuffer ebo1Ref = GlBuffer.getElementArrayBufferBound();
            check(ebo1Ref != null && ebo1Ref.getId() == ebo1, "GL_ELEMENT_ARRAY_BUFFER bind succeeds");
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, ebo1);
            check(GlBuffer.getElementArrayBufferBound() == ebo1Ref, "same-ID EBO bind keeps instance");
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, ebo2);
            check(GlBuffer.getElementArrayBufferBound() != null && GlBuffer.getElementArrayBufferBound().getId() == ebo2,
                    "different-ID EBO bind updates bound EBO");
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, 0);
            check(GlBuffer.getElementArrayBufferBound() == null, "EBO bind 0 clears binding");

            // Copy read/write and non-standard target (GL_UNIFORM_BUFFER = 0x8A11) bind/unbind.
            GlBuffer.glBindBuffer(GL32.GL_COPY_READ_BUFFER, b1);
            GlBuffer.glBindBuffer(GL32.GL_COPY_WRITE_BUFFER, b2);
            GlBuffer.glBindBuffer(0x8A11, b1);
            check(GlBuffer.getBoundId(0x8F36) == b1 && GlBuffer.getBoundId(0x8F37) == b2,
                    "GL_COPY_READ_BUFFER and GL_COPY_WRITE_BUFFER bindings tracked");
            GlBuffer.glBindBuffer(GL32.GL_COPY_READ_BUFFER, 0);
            GlBuffer.glBindBuffer(GL32.GL_COPY_WRITE_BUFFER, 0);
            GlBuffer.glBindBuffer(0x8A11, 0);
            check(GlBuffer.getBoundId(0x8F36) == 0 && GlBuffer.getBoundId(0x8F37) == 0,
                    "copy buffer targets unbind cleanly");

            // Implicit bind of ungenerated buffer ID > 0.
            GlBuffer.glBindBuffer(GL32.GL_PIXEL_UNPACK_BUFFER, implicitId);
            check(GlBuffer.glIsBuffer(implicitId), "implicit bind registers buffer ID");
            check(GlBuffer.getPixelUnpackBufferBound() != null
                            && GlBuffer.getPixelUnpackBufferBound().getId() == implicitId,
                    "implicit bind populates target binding");
            GlBuffer implicitRef = GlBuffer.getById(implicitId);
            check(implicitRef != null && implicitRef.getId() == implicitId, "getById resolves implicitly created buffer");

            // Deleting bound buffer unbinds, evicts from cache, and re-binding creates a fresh instance.
            GlBuffer.glDeleteBuffers(implicitId);
            check(GlBuffer.getPixelUnpackBufferBound() == null, "deleting bound buffer clears binding");
            check(!GlBuffer.glIsBuffer(implicitId) && GlBuffer.getById(implicitId) == null,
                    "deleting buffer evicts from map and fast cache");
            GlBuffer.glBindBuffer(GL32.GL_PIXEL_UNPACK_BUFFER, implicitId);
            GlBuffer recreatedRef = GlBuffer.getPixelUnpackBufferBound();
            check(recreatedRef != null && recreatedRef != implicitRef && recreatedRef.getId() == implicitId,
                    "re-binding deleted ID allocates fresh GlBuffer rather than stale cached object");
            GlBuffer.glDeleteBuffers(implicitId);

            // Off-thread buffer creation + concurrent bind/delete race stress test.
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Integer> offThreadGen = pool.submit(GlBuffer::glGenBuffers);
                int remoteId = offThreadGen.get();
                GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, remoteId);
                check(GlBuffer.getArrayBufferBound() != null && GlBuffer.getArrayBufferBound().getId() == remoteId,
                        "buffer created on worker thread is immediately visible to render-thread bind");
                check(GlBuffer.getById(remoteId) == GlBuffer.getArrayBufferBound(),
                        "getById matches off-thread created buffer");
                GlBuffer.glDeleteBuffers(remoteId);
                check(GlBuffer.getArrayBufferBound() == null, "deleting off-thread buffer clears bound target");

                AtomicBoolean running = new AtomicBoolean(true);
                List<Integer> createdIds = new ArrayList<>();
                AtomicInteger latestId = new AtomicInteger(0);
                Callable<Void> churnWorker = () -> {
                    for (int i = 0; i < 400; i++) {
                        int id = GlBuffer.glGenBuffers();
                        latestId.set(id);
                        synchronized (createdIds) {
                            createdIds.add(id);
                        }
                        if ((i & 1) == 0) {
                            GlBuffer.glDeleteBuffers(id);
                        }
                    }
                    running.set(false);
                    return null;
                };
                Future<Void> workerFuture = pool.submit(churnWorker);
                while (running.get()) {
                    int id = latestId.get();
                    if (id > 0) {
                        GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, id);
                        GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, id);
                        GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
                    }
                }
                workerFuture.get();
                GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
                synchronized (createdIds) {
                    for (int id : createdIds) {
                        GlBuffer.glDeleteBuffers(id);
                    }
                }
                check(GlBuffer.getArrayBufferBound() == null,
                        "concurrent off-thread create/delete with render-thread bind leaves no stale binding");
            } finally {
                pool.shutdownNow();
            }
        } finally {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GlBuffer.glBindBuffer(GL32.GL_ELEMENT_ARRAY_BUFFER, 0);
            GlBuffer.glBindBuffer(GL32.GL_PIXEL_UNPACK_BUFFER, 0);
            GlBuffer.glDeleteBuffers(b1);
            GlBuffer.glDeleteBuffers(b2);
            GlBuffer.glDeleteBuffers(ebo1);
            GlBuffer.glDeleteBuffers(ebo2);
            GlBuffer.glDeleteBuffers(implicitId);
        }
    }

    private static void testGlProgramUniformCachingAndInvalidation() throws Exception {
        int prevProg = GlProgram.currentProgramId();
        int unreflectedProg = GlProgram.createProgram();
        int otherProg = GlProgram.createProgram();
        int reflectedProg = GlProgram.createProgram();
        int vsh = GlProgram.createShader(GL20C.GL_VERTEX_SHADER);
        int copyVsh = GlProgram.createShader(GL20C.GL_VERTEX_SHADER);
        int dhFsh = GlProgram.createShader(GL20C.GL_FRAGMENT_SHADER);
        int copyFsh = GlProgram.createShader(GL20C.GL_FRAGMENT_SHADER);
        try {
            // 1. Unreflected program uniform write caching, storage revision, and cross-program guard.
            GlProgram.useProgram(unreflectedProg);
            int locMat = GlProgram.getUniformLocation(unreflectedProg, "uCombinedMatrix");
            int locOffset = GlProgram.getUniformLocation(unreflectedProg, "uModelOffset");
            int locY = GlProgram.getUniformLocation(unreflectedProg, "uWorldYOffset");
            int locWhite = GlProgram.getUniformLocation(unreflectedProg, "uWhiteWorld");
            int otherLocOffset = GlProgram.getUniformLocation(otherProg, "uModelOffset");

            float[] mat = new float[16];
            mat[0] = mat[5] = mat[10] = mat[15] = 1.0f;
            GlProgram.uniformMatrix4fv(locMat, false, mat);
            GlProgram.uniform3f(locOffset, 1.0f, 2.0f, 3.0f);
            GlProgram.uniform1f(locY, 64.0f);
            GlProgram.uniform1i(locWhite, 0);

            // Writing another program's uniform location must be ignored.
            GlProgram.uniform3f(otherLocOffset, 99.0f, 99.0f, 99.0f);

            GlProgram.UniformSlot matSlot = GlProgram.resolveCurrentUniformSlot("uCombinedMatrix");
            GlProgram.UniformSlot offsetSlot = GlProgram.resolveCurrentUniformSlot("uModelOffset");
            GlProgram.UniformSlot ySlot = GlProgram.resolveCurrentUniformSlot("uWorldYOffset");
            check(matSlot != null && offsetSlot != null && ySlot != null,
                    "resolveCurrentUniformSlot resolves written unreflected uniforms");
            long v1 = offsetSlot.writeVersion();
            int revBefore = GlProgram.currentProgramStorageRevision();

            // Repeated uniform3f updates in-place without changing storageRevision.
            GlProgram.uniform3f(locOffset, 10.0f, 20.0f, 30.0f);
            check(GlProgram.currentProgramStorageRevision() == revBefore,
                    "in-place uniform3f reuses cached UniformValue without bumping storageRevision");
            check(offsetSlot.writeVersion() == v1 + 1, "in-place uniform write increments writeVersion");
            float[] offValues = offsetSlot.writtenFloats();
            check(offValues != null && offValues[0] == 10.0f && offValues[1] == 20.0f && offValues[2] == 30.0f,
                    "cached UniformSlot reflects updated uniform3f values directly");
            check(invokeBridgeBoolean("isDhProgram"),
                    "ExternalTerrainRenderBridge detects unreflected DH program via cache");
            check(invokeBridgeHasRequiredUniforms(true),
                    "ExternalTerrainRenderBridge sees required LOD uniforms via cached UniformSlots");

            // Widening unreflected uniform storage (3f -> 4f) bumps storageRevision so caches refresh.
            GlProgram.uniform4f(locOffset, 4.0f, 5.0f, 6.0f, 7.0f);
            check(GlProgram.currentProgramStorageRevision() != revBefore,
                    "widening unreflected UniformValue bumps storageRevision");
            GlProgram.UniformSlot widenedSlot = GlProgram.resolveCurrentUniformSlot("uModelOffset");
            check(widenedSlot != null && widenedSlot.writtenFloats().length == 4 && widenedSlot.writtenFloats()[3] == 7.0f,
                    "re-resolved UniformSlot sees widened 4-float storage");

            // 2. Reflected program + re-link invalidation + delete invalidation.
            GlProgram.shaderSource(vsh, """
                    #version 330 core
                    layout(location = 0) in vec3 aPos;
                    uniform mat4 uCombinedMatrix;
                    uniform vec3 uModelOffset;
                    uniform float uWorldYOffset;
                    uniform int uWhiteWorld;
                    out vec2 vUv;
                    void main() {
                        vUv = aPos.xy;
                        gl_Position = uCombinedMatrix * vec4(aPos + uModelOffset, 1.0);
                    }
                    """);
            GlProgram.compileShader(vsh);
            GlProgram.shaderSource(dhFsh, """
                    #version 330 core
                    in vec2 vUv;
                    out vec4 fragColor;
                    void main() {
                        fragColor = vec4(vUv, 0.0, 1.0);
                    }
                    """);
            GlProgram.compileShader(dhFsh);
            GlProgram.attachShader(reflectedProg, vsh);
            GlProgram.attachShader(reflectedProg, dhFsh);
            GlProgram.linkProgram(reflectedProg);
            GlProgram.useProgram(reflectedProg);

            long gen1 = GlProgram.linkGeneration(reflectedProg);
            long token1 = GlProgram.currentProgramStateToken();
            check(gen1 == 1L && token1 != 0L, "linked reflected program has generation 1 and non-zero state token");
            check(invokeBridgeBoolean("isDhProgram"), "reflected DH program recognized");
            check(!invokeBridgeHasRequiredUniforms(true),
                    "unwritten reflected uniforms report missing until uploaded");

            int refMatLoc = GlProgram.getUniformLocation(reflectedProg, "uCombinedMatrix");
            int refOffLoc = GlProgram.getUniformLocation(reflectedProg, "uModelOffset");
            int refYLoc = GlProgram.getUniformLocation(reflectedProg, "uWorldYOffset");
            GlProgram.uniformMatrix4fv(refMatLoc, false, mat);
            GlProgram.uniform3f(refOffLoc, 1.5f, 2.5f, 3.5f);
            GlProgram.uniform1f(refYLoc, -64.0f);
            check(invokeBridgeHasRequiredUniforms(true),
                    "uploading reflected LOD uniforms makes cached slots report written immediately");

            // Re-link the SAME program ID with an apply-pass shader (no uWhiteWorld, adds uCopyTexture).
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
            GlProgram.detachShader(reflectedProg, vsh);
            GlProgram.detachShader(reflectedProg, dhFsh);
            GlProgram.attachShader(reflectedProg, copyVsh);
            GlProgram.attachShader(reflectedProg, copyFsh);
            GlProgram.linkProgram(reflectedProg);

            check(GlProgram.linkGeneration(reflectedProg) == gen1 + 1L,
                    "re-linking increments program linkGeneration");
            check(GlProgram.currentProgramStateToken() != token1,
                    "re-linking invalidates program stateToken");
            // Old uniform location must be rejected after re-link.
            GlProgram.uniform3f(refOffLoc, 9.0f, 9.0f, 9.0f);
            check(GlProgram.getWrittenFloatUniform("uModelOffset") == null,
                    "stale uniform location from previous link generation is ignored");
            check(!invokeBridgeBoolean("isDhProgram") && invokeBridgeBoolean("isApplyPassProgram"),
                    "ExternalTerrainRenderBridge cache invalidates on in-place program re-link");
            check(!invokeBridgeHasRequiredUniforms(true),
                    "cached required uniforms cleared after re-link");

            // Deleting active program resets active program and invalidates bridge cache.
            GlProgram.deleteProgram(reflectedProg);
            check(GlProgram.currentProgramId() == 0 && GlProgram.currentProgramStateToken() == 0L,
                    "deleting active program clears currentProgram and stateToken");
            check(!invokeBridgeBoolean("isApplyPassProgram") && !invokeBridgeBoolean("isDhProgram"),
                    "ExternalTerrainRenderBridge cache clears when active program is deleted");

            // Dynamic growth of GlProgram.uniformLocationTable beyond initial 256 capacity.
            int bigProg = GlProgram.createProgram();
            try {
                GlProgram.useProgram(bigProg);
                int lastLoc = -1;
                for (int i = 0; i < 300; i++) {
                    lastLoc = GlProgram.getUniformLocation(bigProg, "uTestSlot_" + i);
                }
                GlProgram.uniform1f(lastLoc, 123.5f);
                float[] readBack = GlProgram.getWrittenFloatUniform("uTestSlot_299");
                check(lastLoc >= 300 && readBack != null && readBack[0] == 123.5f,
                        "uniformLocationTable grows beyond 256 slots and serves writes accurately");
            } finally {
                GlProgram.deleteProgram(bigProg);
            }
        } finally {
            GlProgram.useProgram(prevProg);
            GlProgram.deleteProgram(unreflectedProg);
            GlProgram.deleteProgram(otherProg);
            GlProgram.deleteProgram(reflectedProg);
            GlProgram.deleteShader(vsh);
            GlProgram.deleteShader(copyVsh);
            GlProgram.deleteShader(dhFsh);
            GlProgram.deleteShader(copyFsh);
            ExternalTerrainRenderBridge.clearBuffers();
        }
    }

    private static void testGlTrampolinesTypedDispatchAndNativeAbi() throws Exception {
        // 1. Direct typed GlTrampolines dispatch via native LWJGL JNI -> libffi closure on Windows x64.
        AtomicInteger capI0 = new AtomicInteger();
        AtomicInteger capI1 = new AtomicInteger();
        AtomicInteger capI2 = new AtomicInteger();
        AtomicInteger capI3 = new AtomicInteger();
        AtomicBoolean capBool = new AtomicBoolean();
        AtomicLong capPtr = new AtomicLong();
        float[] capF = new float[4];

        long fnVoidI = GlTrampolines.createVoidI("testVoidI", capI0::set);
        JNI.callV(42, fnVoidI);
        check(capI0.get() == 42, "GlTrampolines.createVoidI passes int arg across libffi ABI");

        long fnVoidII = GlTrampolines.createVoidII("testVoidII", (a0, a1) -> {
            capI0.set(a0);
            capI1.set(a1);
        });
        JNI.callV(0x8892, 777, fnVoidII);
        check(capI0.get() == 0x8892 && capI1.get() == 777,
                "GlTrampolines.createVoidII passes (int, int) across libffi ABI");

        long fnVoidIII = GlTrampolines.createVoidIII("testVoidIII", (a0, a1, a2) -> {
            capI0.set(a0);
            capI1.set(a1);
            capI2.set(a2);
        });
        JNI.callV(4, 10, 36, fnVoidIII);
        check(capI0.get() == 4 && capI1.get() == 10 && capI2.get() == 36,
                "GlTrampolines.createVoidIII passes (int, int, int) across libffi ABI");

        long fnVoidIF = GlTrampolines.createVoidIF("testVoidIF", (a0, a1) -> {
            capI0.set(a0);
            capF[0] = a1;
        });
        JNI.callV(9, -64.25f, fnVoidIF);
        check(capI0.get() == 9 && capF[0] == -64.25f,
                "GlTrampolines.createVoidIF passes (int, float) across libffi ABI");

        long fnVoidIFF = GlTrampolines.createVoidIFF("testVoidIFF", (a0, f0, f1) -> {
            capI0.set(a0);
            capF[0] = f0;
            capF[1] = f1;
        });
        JNI.callV(10, 0.5f, -1.5f, fnVoidIFF);
        check(capI0.get() == 10 && capF[0] == 0.5f && capF[1] == -1.5f,
                "GlTrampolines.createVoidIFF passes (int, float, float) across libffi ABI");

        long fnVoidIFFF = GlTrampolines.createVoidIFFF("testVoidIFFF", (a0, f0, f1, f2) -> {
            capI0.set(a0);
            capF[0] = f0;
            capF[1] = f1;
            capF[2] = f2;
        });
        JNI.callV(12, 1.25f, -2.5f, 3.75f, fnVoidIFFF);
        check(capI0.get() == 12 && capF[0] == 1.25f && capF[1] == -2.5f && capF[2] == 3.75f,
                "GlTrampolines.createVoidIFFF passes (int, float, float, float) across libffi ABI");

        long fnVoidIFFFF = GlTrampolines.createVoidIFFFF("testVoidIFFFF", (a0, f0, f1, f2, f3) -> {
            capI0.set(a0);
            capF[0] = f0;
            capF[1] = f1;
            capF[2] = f2;
            capF[3] = f3;
        });
        JNI.callV(13, 0.1f, 0.2f, 0.3f, 0.4f, fnVoidIFFFF);
        check(capI0.get() == 13 && capF[0] == 0.1f && capF[1] == 0.2f && capF[2] == 0.3f && capF[3] == 0.4f,
                "GlTrampolines.createVoidIFFFF passes (int, float, float, float, float) across libffi ABI");

        long fnVoidIIBP = GlTrampolines.createVoidIIBP("testVoidIIBP", (a0, a1, b, p) -> {
            capI0.set(a0);
            capI1.set(a1);
            capBool.set(b);
            capPtr.set(p);
        });
        JNI.callPV(5, 1, true, 0xCAFEBABEL, fnVoidIIBP);
        check(capI0.get() == 5 && capI1.get() == 1 && capBool.get() && capPtr.get() == 0xCAFEBABEL,
                "GlTrampolines.createVoidIIBP passes (int, int, bool, ptr) across libffi ABI");

        long fnIntVoid = GlTrampolines.createIntVoid("testIntVoid", () -> 1337);
        check(JNI.callI(fnIntVoid) == 1337, "GlTrampolines.createIntVoid returns int across libffi ABI");

        // Verify boolean return ABI (retB -> APIUtil.apiClosureRet) via glIsList.
        long fnIsList = GlFunctionRegistry.address("glIsList");
        check(!JNI.invokeZ(99999, fnIsList), "retB writes clean 0 boolean across libffi ABI");

        // Verify createNoop rejects non-void return shapes.
        boolean rejectedNonVoidNoop = false;
        try {
            GlTrampolines.createNoop("badNoop", "I:i");
        } catch (IllegalArgumentException expected) {
            rejectedNonVoidNoop = true;
        }
        check(rejectedNonVoidNoop, "createNoop rejects non-void return shapes");

        long fnVoidIIIP = GlTrampolines.createVoidIIIP("testVoidIIIP", (a0, a1, a2, p) -> {
            capI0.set(a0);
            capI1.set(a1);
            capI2.set(a2);
            capPtr.set(p);
        });
        JNI.callPV(4, 36, 0x1405, 0x12345678L, fnVoidIIIP);
        check(capI0.get() == 4 && capI1.get() == 36 && capI2.get() == 0x1405 && capPtr.get() == 0x12345678L,
                "GlTrampolines.createVoidIIIP passes (int, int, int, ptr) across libffi ABI");

        long fnVoidIIIIP = GlTrampolines.createVoidIIIIP("testVoidIIIIP", (a0, a1, a2, a3, p) -> {
            capI0.set(a0);
            capI1.set(a1);
            capI2.set(a2);
            capI3.set(a3);
            capPtr.set(p);
        });
        JNI.callPV(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 8L, fnVoidIIIIP);
        check(capI0.get() == 0 && capI1.get() == 4 && capI2.get() == GL11C.GL_UNSIGNED_SHORT
                        && capI3.get() == 16 && capPtr.get() == 8L,
                "GlTrampolines.createVoidIIIIP passes (int, int, int, int, ptr) across libffi ABI");

        long fnVoidIIIBIP = GlTrampolines.createVoidIIIBIP("testVoidIIIBIP", (a0, a1, a2, norm, stride, p) -> {
            capI0.set(a0);
            capI1.set(a1);
            capI2.set(a2);
            capBool.set(norm);
            capI3.set(stride);
            capPtr.set(p);
        });
        JNI.callPV(1, 4, GL11C.GL_UNSIGNED_BYTE, true, 16, 12L, fnVoidIIIBIP);
        check(capI0.get() == 1 && capI1.get() == 4 && capI2.get() == GL11C.GL_UNSIGNED_BYTE
                        && capBool.get() && capI3.get() == 16 && capPtr.get() == 12L,
                "GlTrampolines.createVoidIIIBIP passes (int, int, int, bool, int, ptr) across libffi ABI");

        long fnIntI = GlTrampolines.createIntI("testIntI", x -> x * 3 + 1);
        check(JNI.callI(14, fnIntI) == 43, "GlTrampolines.createIntI returns int across libffi ABI");

        long fnFaultInt = GlTrampolines.createIntI("testFaultInt", x -> {
            throw new IllegalStateException("expected smoke-test fault");
        });
        check(JNI.callI(1, fnFaultInt) == 0,
                "faulting IntI trampoline catches Throwable and returns default 0");
        check(GlTrampolines.faultedFunctionsSnapshot().contains("testFaultInt"),
                "faulting trampoline records faulted function name");

        // Shared NoopTrampoline deduplication by shape.
        long noopA = GlFunctionRegistry.address("glDrawElementsInstanced");
        long noopB = GlFunctionRegistry.address("glDrawElementsInstancedARB");
        check(noopA != 0L && noopA == noopB,
                "noop functions with identical void shape share a single zero-overhead NoopTrampoline");

        // 2. End-to-end real LWJGL GLCapabilities -> EmulatedGlFunctionProvider -> direct monomorphic trampolines.
        GlCapabilitiesFallback.install();
        int prevProg = GlProgram.currentProgramId();
        int prevVao = GlVertexArray.boundId();
        int vao = GL30C.glGenVertexArrays();
        int vbo = GL15C.glGenBuffers();
        int prog = GL20C.glCreateProgram();
        try {
            check(GL11C.glGetError() == 0, "direct glGetError trampoline returns 0 through LWJGL GL11C");
            GL30C.glBindVertexArray(vao);
            GL15C.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
            GL20C.glEnableVertexAttribArray(0);
            GL30C.glVertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);
            GL20C.glEnableVertexAttribArray(1);
            GL20C.glVertexAttribPointer(1, 4, GL11C.GL_UNSIGNED_BYTE, true, 16, 8L);
            GL33C.glVertexAttribDivisor(1, 0);

            check(GlVertexArray.boundId() == vao, "direct glBindVertexArray trampoline updates GlVertexArray");
            check(GlBuffer.getArrayBufferBound() != null && GlBuffer.getArrayBufferBound().getId() == vbo,
                    "direct glBindBuffer trampoline updates GlBuffer");
            check(GlVertexArray.isCompatibleExternalLodLayout(64L),
                    "direct vertex attrib trampolines configure valid 16-byte DH layout");
            check(GlVertexArray.getVertexAttribi(1, GL20C.GL_VERTEX_ATTRIB_ARRAY_NORMALIZED) == 1
                            && GlVertexArray.getVertexAttribPointer(1, GL20C.GL_VERTEX_ATTRIB_ARRAY_POINTER) == 8L,
                    "direct glVertexAttribPointer trampoline preserves normalized boolean and pointer offset");

            GL20C.glUseProgram(prog);
            int locOff = GL20C.glGetUniformLocation(prog, "uModelOffset");
            int locY = GL20C.glGetUniformLocation(prog, "uWorldYOffset");
            int locMat = GL20C.glGetUniformLocation(prog, "uCombinedMatrix");
            GL20C.glUniform3f(locOff, 11.5f, 22.5f, 33.5f);
            GL20C.glUniform1f(locY, 128.0f);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.floats(
                        1, 0, 0, 0,
                        0, 1, 0, 0,
                        0, 0, 1, 0,
                        0, 0, 0, 1);
                GL20C.glUniformMatrix4fv(locMat, false, matBuf);
            }
            float[] off = GlProgram.getWrittenFloatUniform("uModelOffset");
            float[] y = GlProgram.getWrittenFloatUniform("uWorldYOffset");
            float[] mat = GlProgram.getWrittenFloatUniform("uCombinedMatrix");
            check(off != null && off[0] == 11.5f && off[1] == 22.5f && off[2] == 33.5f,
                    "direct glUniform3f trampoline updates GlProgram uniform");
            check(y != null && y[0] == 128.0f,
                    "direct glUniform1f trampoline updates GlProgram uniform");
            check(mat != null && mat.length == 16 && mat[0] == 1.0f && mat[15] == 1.0f,
                    "direct glUniformMatrix4fv trampoline updates GlProgram matrix uniform");

            // Instanced draw no-op trampoline executes cleanly across native ABI.
            GL31C.glDrawElementsInstanced(GL11C.GL_TRIANGLES, 36, GL11C.GL_UNSIGNED_INT, 0L, 64);
            check(GL11C.glGetError() == 0, "glDrawElementsInstanced NoopTrampoline executes cleanly");

            // Exercise newly converted direct monomorphic trampolines via LWJGL GL*C.
            check(GL15C.glIsBuffer(vbo) && !GL15C.glIsBuffer(987654321),
                    "direct glIsBuffer trampoline returns accurate boolean across native ABI");
            check(GL20C.glIsProgram(prog) && !GL20C.glIsProgram(987654321),
                    "direct glIsProgram trampoline returns accurate boolean across native ABI");
            check(GL30C.glIsVertexArray(vao) && !GL30C.glIsVertexArray(987654321),
                    "direct glIsVertexArray trampoline returns accurate boolean across native ABI");
            check(GL30C.glIsFramebuffer(0) && !GL30C.glIsFramebuffer(987654321),
                    "direct glIsFramebuffer trampoline returns accurate boolean across native ABI");
            check(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == prog,
                    "direct glGetIntegerv single-component fast path returns active program");
            check(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == vao,
                    "direct glGetIntegerv single-component fast path returns active VAO");
            int locI2 = GL20C.glGetUniformLocation(prog, "uTestI2");
            int locI3 = GL20C.glGetUniformLocation(prog, "uTestI3");
            int locI4 = GL20C.glGetUniformLocation(prog, "uTestI4");
            GL20C.glUniform2i(locI2, 3, -4);
            GL20C.glUniform3i(locI3, 5, 6, 7);
            GL20C.glUniform4i(locI4, 8, 9, 10, 11);
            int[] ri2 = GlProgram.getWrittenIntUniform("uTestI2");
            int[] ri3 = GlProgram.getWrittenIntUniform("uTestI3");
            int[] ri4 = GlProgram.getWrittenIntUniform("uTestI4");
            check(ri2 != null && ri2[0] == 3 && ri2[1] == -4,
                    "direct glUniform2i trampoline writes int vec2");
            check(ri3 != null && ri3[0] == 5 && ri3[1] == 6 && ri3[2] == 7,
                    "direct glUniform3i trampoline writes int vec3");
            check(ri4 != null && ri4[0] == 8 && ri4[1] == 9 && ri4[2] == 10 && ri4[3] == 11,
                    "direct glUniform4i trampoline writes int vec4");
        } finally {
            GL20C.glUseProgram(prevProg);
            GL20C.glDeleteProgram(prog);
            GL15C.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GL15C.glDeleteBuffers(vbo);
            GL30C.glBindVertexArray(prevVao);
            GL30C.glDeleteVertexArrays(vao);
        }
    }

    private static void testGlVertexArrayFastTableAndInvalidFormatRejection() {
        int prevVao = GlVertexArray.boundId();
        int highVao = 320;
        int vbo = GlBuffer.glGenBuffers();
        try {
            GlVertexArray.bindVertexArray(highVao);
            check(GlVertexArray.boundId() == highVao && GlVertexArray.isVertexArray(highVao),
                    "high VAO ID >= 256 falls back cleanly to map storage");
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
            GlVertexArray.enableVertexAttribArray(0);
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_UNSIGNED_SHORT, 16, 0L);

            // Invalid formats MUST still be rejected even after a valid attribute exists on slot 0.
            GlVertexArray.vertexAttribPointer(0, 5, GL11C.GL_FLOAT, false, 16, 0L);
            GlVertexArray.vertexAttribIPointer(0, 4, GL11C.GL_FLOAT, 16, 0L);
            GlVertexArray.vertexAttribPointer(0, 4, GL11C.GL_FLOAT, false, -4, 0L);
            check(GlVertexArray.getVertexAttribi(0, GL20C.GL_VERTEX_ATTRIB_ARRAY_SIZE) == 4
                            && GlVertexArray.getVertexAttribi(0, GL20C.GL_VERTEX_ATTRIB_ARRAY_TYPE) == GL11C.GL_UNSIGNED_SHORT
                            && GlVertexArray.getVertexAttribi(0, GL20C.GL_VERTEX_ATTRIB_ARRAY_STRIDE) == 16,
                    "definePointer fast path does not bypass invalid format rejection");

            GlVertexArray.vertexArrayVertexAttribDivisor(highVao, 0, 2);
            check(GlVertexArray.getVertexAttribDivisor(0) == 2,
                    "vertexArrayVertexAttribDivisor works for high VAO ID >= 256");
            GlVertexArray.deleteVertexArray(highVao);
            check(!GlVertexArray.isVertexArray(highVao) && GlVertexArray.boundId() == 0,
                    "deleting high VAO clears map entry and restores VAO 0");
        } finally {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GlBuffer.glDeleteBuffers(vbo);
            GlVertexArray.deleteVertexArray(highVao);
            GlVertexArray.bindVertexArray(prevVao);
        }
    }

    private static void testGlBufferExternalLodUploadAttachmentAndHighIds() {
        int idLow = GlBuffer.glGenBuffers();
        int idHigh = idLow + (1 << 16); // deliberately collides with idLow modulo FAST_CACHE_SIZE (65536)
        try {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, idLow);
            GlBuffer low = GlBuffer.getArrayBufferBound();
            Object marker = new Object();
            low.setExternalLodVertexUpload(marker);
            check(low.getExternalLodVertexUpload() == marker,
                    "GlBuffer stores and returns externalLodVertexUpload attachment");

            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, idHigh);
            GlBuffer high = GlBuffer.getArrayBufferBound();
            check(high != null && high != low && high.getId() == idHigh,
                    "colliding buffer ID modulo 65536 binds distinct GlBuffer cleanly");
            check(GlBuffer.getById(idLow) == low && GlBuffer.getById(idHigh) == high,
                    "getById resolves both colliding IDs accurately");

            GlBuffer.glDeleteBuffers(idLow);
            check(low.getExternalLodVertexUpload() == null,
                    "glDeleteBuffers clears externalLodVertexUpload reference on deleted GlBuffer");
        } finally {
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GlBuffer.glDeleteBuffers(idLow);
            GlBuffer.glDeleteBuffers(idHigh);
        }
    }

    private static void testGlProgramScalarFastPathsAndReflectionParity() {
        int prevProg = GlProgram.currentProgramId();
        int unrefProg = GlProgram.createProgram();
        int refProg = GlProgram.createProgram();
        int vsh = GlProgram.createShader(GL20C.GL_VERTEX_SHADER);
        int fsh = GlProgram.createShader(GL20C.GL_FRAGMENT_SHADER);
        try {
            // 1. Unreflected scalar fast paths, shrinking components (4f -> 3f), and int -> float switch.
            GlProgram.useProgram(unrefProg);
            int locF1 = GlProgram.getUniformLocation(unrefProg, "uF1");
            int locF2 = GlProgram.getUniformLocation(unrefProg, "uF2");
            int locF3 = GlProgram.getUniformLocation(unrefProg, "uF3");
            int locF4 = GlProgram.getUniformLocation(unrefProg, "uF4");
            int locI1 = GlProgram.getUniformLocation(unrefProg, "uI1");
            int locI2 = GlProgram.getUniformLocation(unrefProg, "uI2");
            int locI3 = GlProgram.getUniformLocation(unrefProg, "uI3");
            int locI4 = GlProgram.getUniformLocation(unrefProg, "uI4");

            GlProgram.uniform1f(locF1, 1.0f);
            GlProgram.uniform1f(locF1, 2.5f);
            GlProgram.uniform2f(locF2, 1.0f, 2.0f);
            GlProgram.uniform2f(locF2, 3.0f, 4.0f);
            GlProgram.uniform3f(locF3, 1.0f, 2.0f, 3.0f);
            GlProgram.uniform3f(locF3, 4.0f, 5.0f, 6.0f);
            GlProgram.uniform4f(locF4, 1.0f, 2.0f, 3.0f, 4.0f);
            GlProgram.uniform4f(locF4, 5.0f, 6.0f, 7.0f, 8.0f);
            GlProgram.uniform1i(locI1, 11);
            GlProgram.uniform1i(locI1, 12);
            GlProgram.uniform2i(locI2, 1, 2);
            GlProgram.uniform2i(locI2, 3, 4);
            GlProgram.uniform3i(locI3, 1, 2, 3);
            GlProgram.uniform3i(locI3, 4, 5, 6);
            GlProgram.uniform4i(locI4, 1, 2, 3, 4);
            GlProgram.uniform4i(locI4, 5, 6, 7, 8);

            check(GlProgram.getWrittenFloatUniform("uF1")[0] == 2.5f, "unreflected uniform1f fast path updates value");
            check(GlProgram.getWrittenFloatUniform("uF2")[1] == 4.0f, "unreflected uniform2f fast path updates value");
            check(GlProgram.getWrittenFloatUniform("uF3")[2] == 6.0f, "unreflected uniform3f fast path updates value");
            check(GlProgram.getWrittenFloatUniform("uF4")[3] == 8.0f, "unreflected uniform4f fast path updates value");
            check(GlProgram.getWrittenIntUniform("uI1")[0] == 12, "unreflected uniform1i fast path updates value");
            check(GlProgram.getWrittenIntUniform("uI2")[1] == 4, "unreflected uniform2i fast path updates value");
            check(GlProgram.getWrittenIntUniform("uI3")[2] == 6, "unreflected uniform3i fast path updates value");
            check(GlProgram.getWrittenIntUniform("uI4")[3] == 8, "unreflected uniform4i fast path updates value");

            // Switching int uniform slot to float uniform must reallocate without keeping stale int storage.
            int revBefore = GlProgram.currentProgramStorageRevision();
            GlProgram.uniform3f(locI3, 7.5f, 8.5f, 9.5f);
            check(GlProgram.currentProgramStorageRevision() != revBefore
                            && GlProgram.getWrittenIntUniform("uI3") == null
                            && GlProgram.getWrittenFloatUniform("uI3")[2] == 9.5f,
                    "switching unreflected int uniform to float clears int backing and bumps storageRevision");

            // 2. Reflected scalar fast paths + sampler2D bounds + mismatch rejection.
            GlProgram.shaderSource(vsh, """
                    #version 330 core
                    layout(location = 0) in vec3 aPos;
                    uniform float uScalar;
                    uniform vec2 uVec2;
                    uniform vec3 uVec3;
                    uniform vec4 uVec4;
                    uniform int uInt1;
                    void main() {
                        gl_Position = vec4(aPos + uVec3, uScalar);
                    }
                    """);
            GlProgram.compileShader(vsh);
            GlProgram.shaderSource(fsh, """
                    #version 330 core
                    uniform sampler2D uTex;
                    out vec4 fragColor;
                    void main() {
                        fragColor = texture(uTex, vec2(0.0));
                    }
                    """);
            GlProgram.compileShader(fsh);
            GlProgram.attachShader(refProg, vsh);
            GlProgram.attachShader(refProg, fsh);
            GlProgram.linkProgram(refProg);
            GlProgram.useProgram(refProg);
            check(GlProgram.getProgrami(refProg, GL20C.GL_ACTIVE_UNIFORMS) == 6,
                    "reflected test program reflects all 6 uniforms");

            int rF1 = GlProgram.getUniformLocation(refProg, "uScalar");
            int rF2 = GlProgram.getUniformLocation(refProg, "uVec2");
            int rF3 = GlProgram.getUniformLocation(refProg, "uVec3");
            int rF4 = GlProgram.getUniformLocation(refProg, "uVec4");
            int rI1 = GlProgram.getUniformLocation(refProg, "uInt1");
            int rTex = GlProgram.getUniformLocation(refProg, "uTex");

            GlProgram.uniform1f(rF1, 3.25f);
            GlProgram.uniform2f(rF2, 1.5f, 2.5f);
            GlProgram.uniform3f(rF3, 7.0f, 8.0f, 9.0f);
            GlProgram.uniform4f(rF4, 1.0f, 2.0f, 3.0f, 4.0f);
            GlProgram.uniform1i(rI1, 42);
            GlProgram.uniform1i(rTex, 2);
            // Out-of-bounds sampler unit must be ignored (keep previous value 2).
            GlProgram.uniform1i(rTex, -1);
            GlProgram.uniform1i(rTex, TextureUnitLimits.COMBINED);
            // Mismatched type (uniform3f on vec4) must be ignored.
            GlProgram.uniform3f(rF4, 99.0f, 99.0f, 99.0f);

            check(GlProgram.getUniformf(refProg, rF1) == 3.25f, "reflected uniform1f fast path works");
            check(GlProgram.getWrittenFloatUniform("uVec2")[1] == 2.5f, "reflected uniform2f fast path works");
            check(GlProgram.getWrittenFloatUniform("uVec3")[2] == 9.0f, "reflected uniform3f fast path works");
            check(GlProgram.getWrittenFloatUniform("uVec4")[0] == 1.0f
                            && GlProgram.getWrittenFloatUniform("uVec4")[3] == 4.0f,
                    "reflected uniform4f fast path works and rejects uniform3f type mismatch");
            check(GlProgram.getUniformi(refProg, rI1) == 42, "reflected uniform1i fast path works");
            check(GlProgram.getUniformi(refProg, rTex) == 2,
                    "reflected sampler2D fast path accepts valid unit and ignores out-of-range units");
        } finally {
            GlProgram.useProgram(prevProg);
            GlProgram.deleteProgram(unrefProg);
            GlProgram.deleteProgram(refProg);
            GlProgram.deleteShader(vsh);
            GlProgram.deleteShader(fsh);
        }
    }

    private static void testGlDirectDispatchParity() {
        int prevProg = GlProgram.currentProgramId();
        int prevVao = GlVertexArray.boundId();
        int prog = GlProgram.createProgram();
        int vao = GlVertexArray.genVertexArray();
        int vbo = GlBuffer.glGenBuffers();
        int[] texArr = new int[1];
        GlDirectDispatch.glGenTextures(texArr);
        int tex = texArr[0];
        try {
            GlDirectDispatch.glViewport(10, 20, 1280, 720);
            int[] vp = new int[4];
            GlDirectDispatch.glGetIntegerv(GL11C.GL_VIEWPORT, vp);
            check(vp[0] == 10 && vp[1] == 20 && vp[2] == 1280 && vp[3] == 720,
                    "GlDirectDispatch.glViewport / glGetIntegerv(GL_VIEWPORT) round-trips");
            float[] vpf = new float[4];
            GlDirectDispatch.glGetFloatv(GL11C.GL_VIEWPORT, vpf);
            check(vpf[2] == 1280.0f && vpf[3] == 720.0f,
                    "GlDirectDispatch.glGetFloatv(GL_VIEWPORT) matches viewport");

            GlProgram.useProgram(prog);
            GlVertexArray.bindVertexArray(vao);
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, vbo);
            check(GlDirectDispatch.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == prog,
                    "GlDirectDispatch.glGetInteger returns current program");
            check(GlDirectDispatch.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == vao,
                    "GlDirectDispatch.glGetInteger returns bound VAO");
            check(GlDirectDispatch.glIsBuffer(vbo) && GlDirectDispatch.glIsProgram(prog)
                            && GlDirectDispatch.glIsVertexArray(vao) && GlDirectDispatch.glIsFramebuffer(0)
                            && GlDirectDispatch.glIsTexture(tex),
                    "GlDirectDispatch.glIs* queries reflect live GL objects");

            String version = GlDirectDispatch.glGetString(GL11C.GL_VERSION);
            check(version != null && version.contains("VulkanMod"),
                    "GlDirectDispatch.glGetString(GL_VERSION) returns VulkanMod GL version string");

            // Uniform vector helpers (float[] and FloatBuffer).
            int loc3 = GlProgram.getUniformLocation(prog, "uDir3");
            int loc4 = GlProgram.getUniformLocation(prog, "uDir4");
            GlDirectDispatch.glUniform3fv(loc3, new float[]{1.5f, 2.5f, 3.5f});
            GlDirectDispatch.glUniform4fv(loc4, new float[]{4.5f, 5.5f, 6.5f, 7.5f});
            float[] v3 = GlProgram.getWrittenFloatUniform("uDir3");
            float[] v4 = GlProgram.getWrittenFloatUniform("uDir4");
            check(v3 != null && v3[0] == 1.5f && v3[2] == 3.5f,
                    "GlDirectDispatch.glUniform3fv(float[]) writes vec3");
            check(v4 != null && v4[0] == 4.5f && v4[3] == 7.5f,
                    "GlDirectDispatch.glUniform4fv(float[]) writes vec4");

            // nglBufferData + nglMapBuffer round-trip.
            ByteBuffer src = MemoryUtil.memAlloc(16);
            try {
                src.putInt(0, 0x11223344);
                src.putInt(4, 0x55667788);
                GlDirectDispatch.nglBufferData(GL32.GL_ARRAY_BUFFER, 16L, MemoryUtil.memAddress(src), GL15C.GL_STATIC_DRAW);
                long mappedAddr = GlDirectDispatch.nglMapBuffer(GL32.GL_ARRAY_BUFFER, GL15C.GL_READ_ONLY);
                check(mappedAddr != 0L && MemoryUtil.memGetInt(mappedAddr) == 0x11223344
                                && MemoryUtil.memGetInt(mappedAddr + 4L) == 0x55667788,
                        "GlDirectDispatch.nglBufferData + nglMapBuffer copies buffer data accurately");
                GlBuffer.glUnmapBuffer(GL32.GL_ARRAY_BUFFER);
            } finally {
                MemoryUtil.memFree(src);
            }

            // glGetSynci contract.
            check(GlDirectDispatch.glGetSynci(1L, GL32C.GL_SYNC_STATUS, null) == GL32C.GL_SIGNALED,
                    "GlDirectDispatch.glGetSynci reports GL_SIGNALED for sync status");
            IntBuffer lenOut = IntBuffer.allocate(1);
            check(GlDirectDispatch.glGetSynci(1L, GL32C.GL_OBJECT_TYPE, lenOut) == GL32C.GL_SYNC_FENCE && lenOut.get(0) == 1,
                    "GlDirectDispatch.glGetSynci reports GL_SYNC_FENCE and writes length=1");

            // glEnable / glDisable + glGetBoolean (using capabilities that don't require MC GlStateManager clinit).
            boolean prevStencil = GlDirectDispatch.glGetBoolean(GL11C.GL_STENCIL_TEST);
            boolean prevCull = GlDirectDispatch.glGetBoolean(GL11C.GL_CULL_FACE);
            GlDirectDispatch.glEnable(GL11C.GL_STENCIL_TEST);
            check(GlDirectDispatch.glGetBoolean(GL11C.GL_STENCIL_TEST), "GlDirectDispatch.glEnable(GL_STENCIL_TEST) sets stencil test enabled");
            GlDirectDispatch.glDisable(GL11C.GL_STENCIL_TEST);
            check(!GlDirectDispatch.glGetBoolean(GL11C.GL_STENCIL_TEST), "GlDirectDispatch.glDisable(GL_STENCIL_TEST) clears stencil test enabled");
            GlDirectDispatch.glEnable(GL11C.GL_CULL_FACE);
            check(GlDirectDispatch.glGetBoolean(GL11C.GL_CULL_FACE), "GlDirectDispatch.glEnable(GL_CULL_FACE) sets cull face enabled");
            GlDirectDispatch.glDisable(GL11C.GL_CULL_FACE);
            check(!GlDirectDispatch.glGetBoolean(GL11C.GL_CULL_FACE), "GlDirectDispatch.glDisable(GL_CULL_FACE) clears cull face enabled");
            if (prevStencil) GlDirectDispatch.glEnable(GL11C.GL_STENCIL_TEST);
            if (prevCull) GlDirectDispatch.glEnable(GL11C.GL_CULL_FACE);

            GlDirectDispatch.glDeleteTextures(texArr);
            check(!GlDirectDispatch.glIsTexture(tex), "GlDirectDispatch.glDeleteTextures deletes texture");
        } finally {
            GlProgram.useProgram(prevProg);
            GlProgram.deleteProgram(prog);
            GlBuffer.glBindBuffer(GL32.GL_ARRAY_BUFFER, 0);
            GlBuffer.glDeleteBuffers(vbo);
            GlVertexArray.bindVertexArray(prevVao);
            GlVertexArray.deleteVertexArray(vao);
        }
    }

    private static void testGlFramebufferAndTextureFastPaths() throws Exception {
        int fbo = GlFramebuffer.genFramebufferId();
        int tex = GlTexture.genTextureId();
        int prevActiveTex = GlTexture.getActiveTexture();
        try {
            GlFramebuffer.bindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
            check(GlFramebuffer.getBoundId() == fbo && GlFramebuffer.getBoundReadId() == fbo,
                    "GlFramebuffer.bindFramebuffer(GL_FRAMEBUFFER, id) binds both draw and read targets");
            // Redundant bind hits fast lookup without mutating bindings.
            GlFramebuffer.bindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
            check(GlFramebuffer.getBoundId() == fbo && GlFramebuffer.getBoundReadId() == fbo,
                    "redundant GlFramebuffer.bindFramebuffer keeps draw and read bindings");

            // Verify GlFramebuffer.resetBoundFramebuffer() invokes ExternalTerrainRenderBridge.onRenderPassEnded().
            Field blendValidField = ExternalTerrainRenderBridge.class.getDeclaredField("passBlendConstantsValid");
            blendValidField.setAccessible(true);
            blendValidField.setBoolean(null, true);
            GlFramebuffer.resetBoundFramebuffer();
            check(GlFramebuffer.getBoundId() == 0 && GlFramebuffer.getBoundReadId() == 0,
                    "GlFramebuffer.resetBoundFramebuffer clears draw and read bindings");
            check(!blendValidField.getBoolean(null),
                    "GlFramebuffer.resetBoundFramebuffer invalidates ExternalTerrainRenderBridge pass pipeline cache");

            // GlTexture redundant activeTexture + bindTexture fast paths.
            GlTexture.activeTexture(GL13C.GL_TEXTURE0);
            GlTexture.activeTexture(GL13C.GL_TEXTURE0);
            check(GlTexture.getActiveTexture() == GL13C.GL_TEXTURE0,
                    "redundant GlTexture.activeTexture keeps active texture unit");
            GlTexture.bindTexture(tex);
            GlTexture.bindTexture(tex);
            check(GlTexture.getBoundTextureId(GL11C.GL_TEXTURE_2D) == tex,
                    "redundant GlTexture.bindTexture preserves bound texture ID");
            GlTexture.activeTexture(GL13C.GL_TEXTURE1);
            check(GlTexture.getActiveTexture() == GL13C.GL_TEXTURE1
                            && GlTexture.getBoundTextureId(GL11C.GL_TEXTURE_2D) == 0,
                    "switching activeTexture updates active unit and per-unit binding");
            GlTexture.activeTexture(GL13C.GL_TEXTURE0);
            check(GlTexture.getBoundTextureId(GL11C.GL_TEXTURE_2D) == tex,
                    "switching back restores previous unit's bound texture");
            GlTexture.bindTexture(0);
            check(GlTexture.getBoundTextureId(GL11C.GL_TEXTURE_2D) == 0,
                    "GlTexture.bindTexture(0) clears bound texture ID");
        } finally {
            GlFramebuffer.bindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GlFramebuffer.deleteFramebuffer(fbo);
            GlTexture.activeTexture(prevActiveTex);
            GlTexture.glDeleteTextures(tex);
        }
    }

    private static void testGlDrawOptionsAndExternalRenderPathCaching() {
        check(GlDrawOptions.shouldPreserveLegacyBridge(),
                "GlDrawOptions.shouldPreserveLegacyBridge defaults to true");
        check(!GlDrawOptions.debugDrawContracts(),
                "GlDrawOptions.debugDrawContracts defaults to false");
        check(ExternalRenderPathSupport.shouldDrawExternalLodBridge(),
                "ExternalRenderPathSupport.shouldDrawExternalLodBridge defaults to true");
        check(!ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer(),
                "ExternalRenderPathSupport.shouldDrawExternalLodBridgeDirectlyToMainFramebuffer defaults to false");
    }

    private static void testDhMixinGatingWhenDhAbsent() {
        MixinPlugin plugin = new MixinPlugin();
        check(!plugin.shouldApplyMixin("com.seibel.distanthorizons.lwjgl.lwjgl3.LWJGL3Service",
                        "net.vulkanmod.mixin.compatibility.dh.DhLwjgl3ServiceMixin"),
                "MixinPlugin gates off DhLwjgl3ServiceMixin when Distant Horizons is absent");
        check(!plugin.shouldApplyMixin("com.seibel.distanthorizons.common.render.openGl.glObject.GLState",
                        "net.vulkanmod.mixin.compatibility.dh.DhGlStateMixin"),
                "MixinPlugin gates off DhGlStateMixin when Distant Horizons is absent");
    }

    private static boolean isBoundExternalLodLayoutDirty() throws Exception {
        Field boundStateField = GlVertexArray.class.getDeclaredField("boundState");
        boundStateField.setAccessible(true);
        Object state = boundStateField.get(null);
        if (state == null) {
            return false;
        }
        Field dirtyField = state.getClass().getDeclaredField("externalLodLayoutDirty");
        dirtyField.setAccessible(true);
        return dirtyField.getBoolean(state);
    }

    private static boolean invokeBridgeBoolean(String methodName) throws Exception {
        Method method = ExternalTerrainRenderBridge.class.getDeclaredMethod(methodName);
        method.setAccessible(true);
        return (boolean) method.invoke(null);
    }

    private static boolean invokeBridgeHasRequiredUniforms(boolean dhProgram) throws Exception {
        Method method = ExternalTerrainRenderBridge.class.getDeclaredMethod("hasRequiredUniforms", boolean.class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, dhProgram);
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        checks++;
    }
}
