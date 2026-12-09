package net.vulkanmod.mixin.compatibility.dh;

import net.vulkanmod.compat.gl.GlCapabilityState;
import net.vulkanmod.compat.gl.GlPixelStore;
import net.vulkanmod.compat.opengl.GlDirectDispatch;
import net.vulkanmod.compat.opengl.GlDrawContract;
import net.vulkanmod.gl.GlBuffer;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.gl.GlQuery;
import net.vulkanmod.gl.GlSampler;
import net.vulkanmod.gl.GlSync;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.gl.GlVertexArray;
import net.vulkanmod.vulkan.VRenderSystem;
import org.lwjgl.opengl.GL15;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Routes Distant Horizons' {@code LWJGL3Service} OpenGL calls directly to VulkanMod's
 * Java-side GL emulation layer, eliminating JNI + libffi closure round-trips on NeoForge
 * (where {@code org.lwjgl.opengl.*} lives in {@code MC-BOOTSTRAP}) and extra indirection on Fabric.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.lwjgl.lwjgl3.LWJGL3Service", remap = false)
public abstract class DhLwjgl3ServiceMixin {

    // --- Buffers ---

    @Redirect(
            method = "glGenBuffers()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glGenBuffers()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGenBuffers() {
        return GlBuffer.glGenBuffers();
    }

    @Redirect(
            method = "glDeleteBuffers(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glDeleteBuffers(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteBuffers(int buffer) {
        GlBuffer.glDeleteBuffers(buffer);
    }

    @Redirect(
            method = "glBindBuffer(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glBindBuffer(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindBuffer(int target, int buffer) {
        GlBuffer.glBindBuffer(target, buffer);
    }

    @Redirect(
            method = "glBufferData(IJI)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glBufferData(IJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferDataSize(int target, long size, int usage) {
        GlBuffer.glBufferData(target, size, usage);
    }

    @Redirect(
            method = "glBufferData(ILjava/nio/ByteBuffer;I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glBufferData(ILjava/nio/ByteBuffer;I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferDataBytes(int target, ByteBuffer data, int usage) {
        GlBuffer.glBufferData(target, data, usage);
    }

    @Redirect(
            method = "glBufferData(IJJI)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;nglBufferData(IJJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$nglBufferData(int target, long size, long data, int usage) {
        GlDirectDispatch.nglBufferData(target, size, data, usage);
    }

    @Redirect(
            method = "glBufferData(I[II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glBufferData(I[II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferDataInts(int target, int[] data, int usage) {
        GlBuffer.glBufferData(target, data, usage);
    }

    @Redirect(
            method = "glBufferData(I[FI)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glBufferData(I[FI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferDataFloats(int target, float[] data, int usage) {
        GlBuffer.glBufferData(target, data, usage);
    }

    @Redirect(
            method = "glBufferStorage(IJI)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL44C;glBufferStorage(IJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferStorageSize(int target, long size, int flags) {
        GlBuffer.glBufferData(target, size, GL15.GL_STATIC_DRAW);
    }

    @Redirect(
            method = "glBufferStorage(ILjava/nio/ByteBuffer;I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL44C;glBufferStorage(ILjava/nio/ByteBuffer;I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferStorageBytes(int target, ByteBuffer data, int flags) {
        GlBuffer.glBufferStorage(target, data, flags);
    }

    @Redirect(
            method = "glBufferSubData(IJLjava/nio/ByteBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15;glBufferSubData(IJLjava/nio/ByteBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBufferSubData(int target, long offset, ByteBuffer data) {
        GlBuffer.glBufferSubData(target, offset, data);
    }

    @Redirect(
            method = "glMapBufferRange(IJJI)Ljava/nio/ByteBuffer;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glMapBufferRange(IJJI)Ljava/nio/ByteBuffer;"),
            remap = false,
            require = 0)
    private ByteBuffer vulkanmod$glMapBufferRange(int target, long offset, long length, int access) {
        return GlBuffer.glMapBufferRange(target, offset, length, access);
    }

    @Redirect(
            method = "nglMapBuffer(II)J",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;nglMapBuffer(II)J"),
            remap = false,
            require = 0)
    private long vulkanmod$nglMapBuffer(int target, int access) {
        return GlDirectDispatch.nglMapBuffer(target, access);
    }

    @Redirect(
            method = "glMapBuffer(II)Ljava/nio/ByteBuffer;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glMapBuffer(IILjava/nio/ByteBuffer;)Ljava/nio/ByteBuffer;"),
            remap = false,
            require = 0)
    private ByteBuffer vulkanmod$glMapBuffer(int target, int access, ByteBuffer oldBuffer) {
        return GlBuffer.glMapBuffer(target, access);
    }

    @Redirect(
            method = "glUnmapBuffer(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glUnmapBuffer(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glUnmapBuffer(int target) {
        return GlBuffer.glUnmapBuffer(target);
    }

    @Redirect(
            method = "glFlushMappedBufferRange(IJJ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glFlushMappedBufferRange(IJJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glFlushMappedBufferRange(int target, long offset, long length) {
        GlBuffer.flushMappedBufferRange(target, offset, length);
    }

    @Redirect(
            method = "glCopyBufferSubData(IIJJJ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL31C;glCopyBufferSubData(IIJJJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glCopyBufferSubData(int readTarget, int writeTarget, long readOffset, long writeOffset, long size) {
        GlBuffer.glCopyBufferSubData(readTarget, writeTarget, readOffset, writeOffset, size);
    }

    @Redirect(
            method = "glBindBufferBase(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glBindBufferBase(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindBufferBase(int target, int index, int buffer) {
        GlBuffer.glBindBuffer(target, buffer);
    }

    @Redirect(
            method = "glBindVertexBuffer(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL43C;glBindVertexBuffer(IIJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindVertexBuffer(int bindingindex, int buffer, long offset, int stride) {
    }

    // --- Vertex Arrays & Vertex Attributes ---

    @Redirect(
            method = "glGenVertexArrays()I",
            at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/lwjgl/lwjgl3/LWJGL3Service$VAOMode;gen()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGenVertexArrays(@Coerce Object vaoMode) {
        return GlVertexArray.genVertexArray();
    }

    @Redirect(
            method = "glDeleteVertexArrays(I)V",
            at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/lwjgl/lwjgl3/LWJGL3Service$VAOMode;delete(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteVertexArrays(@Coerce Object vaoMode, int array) {
        GlVertexArray.deleteVertexArray(array);
    }

    @Redirect(
            method = "glBindVertexArray(I)V",
            at = @At(value = "INVOKE", target = "Lcom/seibel/distanthorizons/lwjgl/lwjgl3/LWJGL3Service$VAOMode;bind(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindVertexArray(@Coerce Object vaoMode, int array) {
        GlVertexArray.bindVertexArray(array);
    }

    @Redirect(
            method = "glVertexAttribPointer(IIIZIJ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glVertexAttribPointer(IIIZIJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long pointer) {
        GlVertexArray.vertexAttribPointer(index, size, type, normalized, stride, pointer);
    }

    @Redirect(
            method = "glVertexAttribIPointer(IIIIJ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glVertexAttribIPointer(IIIIJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glVertexAttribIPointer(int index, int size, int type, int stride, long pointer) {
        GlVertexArray.vertexAttribIPointer(index, size, type, stride, pointer);
    }

    @Redirect(
            method = "glEnableVertexAttribArray(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glEnableVertexAttribArray(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glEnableVertexAttribArray(int index) {
        GlVertexArray.enableVertexAttribArray(index);
    }

    @Redirect(
            method = "glDisableVertexAttribArray(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glDisableVertexAttribArray(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDisableVertexAttribArray(int index) {
        GlVertexArray.disableVertexAttribArray(index);
    }

    @Redirect(
            method = "glVertexAttribDivisor(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glVertexAttribDivisor(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glVertexAttribDivisor(int index, int divisor) {
        GlVertexArray.vertexAttribDivisor(index, divisor);
    }

    // --- Shaders, Programs & Uniforms ---

    @Redirect(
            method = "glCreateShader(I)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glCreateShader(I)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glCreateShader(int type) {
        return GlProgram.createShader(type);
    }

    @Redirect(
            method = "glShaderSource(ILjava/lang/CharSequence;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glShaderSource(ILjava/lang/CharSequence;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glShaderSource(int shader, CharSequence string) {
        GlProgram.shaderSource(shader, string);
    }

    @Redirect(
            method = "glCompileShader(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glCompileShader(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glCompileShader(int shader) {
        GlProgram.compileShader(shader);
    }

    @Redirect(
            method = "glGetShaderInfoLog(II)Ljava/lang/String;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetShaderInfoLog(I)Ljava/lang/String;"),
            remap = false,
            require = 0)
    private String vulkanmod$glGetShaderInfoLog(int shader) {
        return GlProgram.getShaderInfoLog(shader);
    }

    @Redirect(
            method = "glGetShaderi(II)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetShaderi(II)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetShaderi(int shader, int pname) {
        return GlProgram.getShaderi(shader, pname);
    }

    @Redirect(
            method = "glDeleteShader(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glDeleteShader(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteShader(int shader) {
        GlProgram.deleteShader(shader);
    }

    @Redirect(
            method = "glCreateProgram()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glCreateProgram()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glCreateProgram() {
        return GlProgram.createProgram();
    }

    @Redirect(
            method = "glAttachShader(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glAttachShader(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glAttachShader(int program, int shader) {
        GlProgram.attachShader(program, shader);
    }

    @Redirect(
            method = "glLinkProgram(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glLinkProgram(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glLinkProgram(int program) {
        GlProgram.linkProgram(program);
    }

    @Redirect(
            method = "glGetProgramInfoLog(II)Ljava/lang/String;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetProgramInfoLog(I)Ljava/lang/String;"),
            remap = false,
            require = 0)
    private String vulkanmod$glGetProgramInfoLog(int program) {
        return GlProgram.getProgramInfoLog(program);
    }

    @Redirect(
            method = "glGetProgrami(II)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetProgrami(II)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetProgrami(int program, int pname) {
        return GlProgram.getProgrami(program, pname);
    }

    @Redirect(
            method = "glUseProgram(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUseProgram(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUseProgram(int program) {
        GlProgram.useProgram(program);
    }

    @Redirect(
            method = "glDeleteProgram(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glDeleteProgram(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteProgram(int program) {
        GlProgram.deleteProgram(program);
    }

    @Redirect(
            method = "glBindAttribLocation(IILjava/lang/CharSequence;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glBindAttribLocation(IILjava/lang/CharSequence;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindAttribLocation(int program, int index, CharSequence name) {
        GlProgram.bindAttribLocation(program, index, name);
    }

    @Redirect(
            method = "glBindFragDataLocation(IILjava/lang/CharSequence;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glBindFragDataLocation(IILjava/lang/CharSequence;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindFragDataLocation(int program, int colorNumber, CharSequence name) {
    }

    @Redirect(
            method = "glGetUniformLocation(ILjava/lang/CharSequence;)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetUniformLocation(ILjava/lang/CharSequence;)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetUniformLocation(int program, CharSequence name) {
        return GlProgram.getUniformLocation(program, name);
    }

    @Redirect(
            method = "glGetAttribLocation(ILjava/lang/CharSequence;)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glGetAttribLocation(ILjava/lang/CharSequence;)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetAttribLocation(int program, CharSequence name) {
        return GlProgram.getAttribLocation(program, name);
    }

    @Redirect(
            method = "glGetUniformBlockIndex(ILjava/lang/CharSequence;)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL31C;glGetUniformBlockIndex(ILjava/lang/CharSequence;)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetUniformBlockIndex(int program, CharSequence uniformBlockName) {
        return -1;
    }

    @Redirect(
            method = "glUniformBlockBinding(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL31C;glUniformBlockBinding(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniformBlockBinding(int program, int uniformBlockIndex, int uniformBlockBinding) {
    }

    @Redirect(
            method = "glUniform1f(IF)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform1f(IF)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform1f(int location, float v0) {
        GlProgram.uniform1f(location, v0);
    }

    @Redirect(
            method = "glUniform1i(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform1i(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform1i(int location, int v0) {
        GlProgram.uniform1i(location, v0);
    }

    @Redirect(
            method = "glUniform1fv(ILjava/nio/FloatBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform1fv(ILjava/nio/FloatBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform1fv(int location, FloatBuffer value) {
        GlProgram.uniform1fv(location, value);
    }

    @Redirect(
            method = "glUniform2i(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform2i(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform2i(int location, int v0, int v1) {
        GlProgram.uniform2i(location, v0, v1);
    }

    @Redirect(
            method = "glUniform2f(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform2f(IFF)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform2f(int location, float v0, float v1) {
        GlProgram.uniform2f(location, v0, v1);
    }

    @Redirect(
            method = "glUniform3f(IFFF)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform3f(IFFF)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform3f(int location, float v0, float v1, float v2) {
        GlProgram.uniform3f(location, v0, v1, v2);
    }

    @Redirect(
            method = "glUniform3i(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform3i(IIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform3i(int location, int v0, int v1, int v2) {
        GlProgram.uniform3i(location, v0, v1, v2);
    }

    @Redirect(
            method = "glUniform3fv(ILjava/nio/FloatBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform3fv(ILjava/nio/FloatBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform3fvBuf(int location, FloatBuffer value) {
        GlDirectDispatch.glUniform3fv(location, value);
    }

    @Redirect(
            method = "glUniform3fv(I[F)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform3fv(I[F)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform3fvArr(int location, float[] value) {
        GlDirectDispatch.glUniform3fv(location, value);
    }

    @Redirect(
            method = "glUniform4f(IFFFF)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform4f(IFFFF)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform4f(int location, float v0, float v1, float v2, float v3) {
        GlProgram.uniform4f(location, v0, v1, v2, v3);
    }

    @Redirect(
            method = "glUniform4fv(ILjava/nio/FloatBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform4fv(ILjava/nio/FloatBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform4fvBuf(int location, FloatBuffer value) {
        GlDirectDispatch.glUniform4fv(location, value);
    }

    @Redirect(
            method = "glUniform4fv(I[F)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniform4fv(I[F)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniform4fvArr(int location, float[] value) {
        GlDirectDispatch.glUniform4fv(location, value);
    }

    @Redirect(
            method = "glUniformMatrix3fv(IZLjava/nio/FloatBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniformMatrix3fv(IZLjava/nio/FloatBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniformMatrix3fv(int location, boolean transpose, FloatBuffer value) {
        GlProgram.uniformMatrix3fv(location, transpose, value);
    }

    @Redirect(
            method = "glUniformMatrix4fv(IZLjava/nio/FloatBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glUniformMatrix4fv(IZLjava/nio/FloatBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glUniformMatrix4fv(int location, boolean transpose, FloatBuffer value) {
        GlProgram.uniformMatrix4fv(location, transpose, value);
    }

    // --- Draws ---

    @Redirect(
            method = "glDrawArrays(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDrawArrays(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDrawArrays(int mode, int first, int count) {
        GlDrawContract.drawArrays(mode, first, count);
    }

    @Redirect(
            method = "glDrawElements(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDrawElements(IIIJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDrawElements(int mode, int count, int type, long indices) {
        GlDrawContract.drawElements(mode, count, type, indices);
    }

    @Redirect(
            method = "glDrawElementsBaseVertex(IIIJI)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glDrawElementsBaseVertex(IIIJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDrawElementsBaseVertex(int mode, int count, int type, long indices, int basevertex) {
        GlDirectDispatch.glDrawElementsBaseVertex(mode, count, type, indices, basevertex);
    }

    @Redirect(
            method = "glDrawElementsInstanced(IIIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glDrawElementsInstanced(IIIJI)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDrawElementsInstanced(int mode, int count, int type, long indices, int primcount) {
    }

    @Redirect(
            method = "glMultiDrawElementsIndirect(IIJII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL43C;glMultiDrawElementsIndirect(IIJII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glMultiDrawElementsIndirect(int mode, int type, long indirect, int drawcount, int stride) {
    }

    // --- Sync, Queries & Flush ---

    @Redirect(
            method = "glFenceSync(II)J",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glFenceSync(II)J"),
            remap = false,
            require = 0)
    private long vulkanmod$glFenceSync(int condition, int flags) {
        return GlSync.fenceSync(condition, flags);
    }

    @Redirect(
            method = "glClientWaitSync(JIJ)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glClientWaitSync(JIJ)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glClientWaitSync(long sync, int flags, long timeout) {
        return GlSync.clientWaitSync(sync, flags, timeout);
    }

    @Redirect(
            method = "glGetSynci(JILjava/nio/IntBuffer;)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glGetSynci(JILjava/nio/IntBuffer;)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetSynci(long sync, int pname, IntBuffer length) {
        return GlDirectDispatch.glGetSynci(sync, pname, length);
    }

    @Redirect(
            method = "glWaitSync(JIJ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glWaitSync(JIJ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glWaitSync(long sync, int flags, long timeout) {
        GlSync.waitSync(sync, flags, timeout);
    }

    @Redirect(
            method = "glDeleteSync(J)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glDeleteSync(J)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteSync(long sync) {
        GlSync.deleteSync(sync);
    }

    @Redirect(
            method = "glFlush()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glFlush()V"),
            remap = false,
            require = 0)
    private void vulkanmod$glFlush() {
    }

    @Redirect(
            method = "glGenQueries()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glGenQueries()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGenQueries() {
        return GlQuery.genQueries();
    }

    @Redirect(
            method = "glDeleteQueries(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL15C;glDeleteQueries(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteQueries(int id) {
        GlQuery.deleteQueries(id);
    }

    @Redirect(
            method = "glQueryCounter(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glQueryCounter(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glQueryCounter(int id, int target) {
        GlQuery.queryCounter(id, target);
    }

    @Redirect(
            method = "glGetQueryObjectui64(II)J",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glGetQueryObjectui64(II)J"),
            remap = false,
            require = 0)
    private long vulkanmod$glGetQueryObjectui64(int id, int pname) {
        return GlQuery.getQueryObject(id, pname);
    }

    // --- Textures ---

    @Redirect(
            method = "glGenTextures()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGenTextures()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGenTextures() {
        return GlTexture.genTextureId();
    }

    @Redirect(
            method = "glGenTextures([I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGenTextures([I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glGenTexturesArr(int[] textures) {
        GlDirectDispatch.glGenTextures(textures);
    }

    @Redirect(
            method = "glDeleteTextures(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDeleteTextures(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteTextures(int texture) {
        GlTexture.glDeleteTextures(texture);
    }

    @Redirect(
            method = "glDeleteTextures([I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDeleteTextures([I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteTexturesArr(int[] textures) {
        GlDirectDispatch.glDeleteTextures(textures);
    }

    @Redirect(
            method = "glBindTexture(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glBindTexture(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindTexture(int target, int texture) {
        GlTexture.bindTexture(texture);
    }

    @Redirect(
            method = "glActiveTexture(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL13C;glActiveTexture(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glActiveTexture(int texture) {
        GlTexture.activeTexture(texture);
    }

    @Redirect(
            method = "glGetTexLevelParameteri(III)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetTexLevelParameteri(III)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetTexLevelParameteri(int target, int level, int pname) {
        return GlTexture.getTexLevelParameter(target, level, pname);
    }

    @Redirect(
            method = "glCopyTexSubImage2D(IIIIIIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glCopyTexSubImage2D(IIIIIIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glCopyTexSubImage2D(int target, int level, int xoffset, int yoffset, int x, int y, int width, int height) {
    }

    @Redirect(
            method = "glPixelStorei(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glPixelStorei(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glPixelStorei(int pname, int param) {
        GlPixelStore.setInteger(pname, param);
    }

    @Redirect(
            method = "glTexParameteri(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glTexParameteri(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glTexParameteri(int target, int pname, int param) {
        GlDirectDispatch.glTexParameteri(target, pname, param);
    }

    @Redirect(
            method = "glTexImage2D(IIIIIIIILjava/nio/ByteBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glTexImage2D(IIIIIIIILjava/nio/ByteBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, ByteBuffer pixels) {
        GlTexture.texImage2D(target, level, internalformat, width, height, border, format, type, pixels);
    }

    @Redirect(
            method = "glTexSubImage2D(IIIIIIIILjava/nio/ByteBuffer;)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glTexSubImage2D(IIIIIIIILjava/nio/ByteBuffer;)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glTexSubImage2D(int target, int level, int xoffset, int yoffset, int width, int height, int format, int type, ByteBuffer pixels) {
        GlTexture.texSubImage2D(target, level, xoffset, yoffset, width, height, format, type, pixels);
    }

    @Redirect(
            method = "glGenerateMipmap(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glGenerateMipmap(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glGenerateMipmap(int target) {
        GlTexture.generateMipmap(target);
    }

    @Redirect(
            method = "glIsTexture(I)Z",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glIsTexture(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsTexture(int texture) {
        return GlDirectDispatch.glIsTexture(texture);
    }

    @Redirect(
            method = "glBindSampler(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL44C;glBindSampler(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindSampler(int unit, int sampler) {
        GlSampler.bindSampler(unit, sampler);
    }

    // --- Framebuffers ---

    @Redirect(
            method = "glGenFramebuffers()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glGenFramebuffers()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGenFramebuffers() {
        return GlFramebuffer.genFramebufferId();
    }

    @Redirect(
            method = "glDeleteFramebuffers(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glDeleteFramebuffers(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDeleteFramebuffers(int framebuffer) {
        GlFramebuffer.deleteFramebuffer(framebuffer);
    }

    @Redirect(
            method = "glBindFramebuffer(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glBindFramebuffer(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBindFramebuffer(int target, int framebuffer) {
        GlFramebuffer.bindFramebuffer(target, framebuffer);
    }

    @Redirect(
            method = "glCheckFramebufferStatus(I)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glCheckFramebufferStatus(I)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glCheckFramebufferStatus(int target) {
        return GlFramebuffer.glCheckFramebufferStatus(target);
    }

    @Redirect(
            method = "glFramebufferTexture2D(IIIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glFramebufferTexture2D(IIIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
        GlFramebuffer.framebufferTexture2D(target, attachment, textarget, texture, level);
    }

    @Redirect(
            method = "glFramebufferTexture(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL32C;glFramebufferTexture(IIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glFramebufferTexture(int target, int attachment, int texture, int level) {
        GlDirectDispatch.glFramebufferTexture(target, attachment, texture, level);
    }

    @Redirect(
            method = "glGetFramebufferAttachmentParameteri(III)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL30C;glGetFramebufferAttachmentParameteri(III)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetFramebufferAttachmentParameteri(int target, int attachment, int pname) {
        return GlFramebuffer.getFramebufferAttachmentParameteri(target, attachment, pname);
    }

    // --- State & Queries ---

    @Redirect(
            method = "glEnable(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glEnable(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glEnable(int target) {
        GlDirectDispatch.glEnable(target);
    }

    @Redirect(
            method = "glDisable(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDisable(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDisable(int target) {
        GlDirectDispatch.glDisable(target);
    }

    @Redirect(
            method = "glDisablei(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glDisablei(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDisablei(int target, int index) {
    }

    @Redirect(
            method = "glEnablei(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glEnablei(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glEnablei(int target, int index) {
    }

    @Redirect(
            method = "glIsEnabled(I)Z",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glIsEnabled(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glIsEnabled(int cap) {
        return GlCapabilityState.isEnabled(cap);
    }

    @Redirect(
            method = "glBlendFunc(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glBlendFunc(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBlendFunc(int sfactor, int dfactor) {
        VRenderSystem.blendFunc(sfactor, dfactor);
    }

    @Redirect(
            method = "glBlendFuncSeparate(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL14C;glBlendFuncSeparate(IIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBlendFuncSeparate(int sfactorRGB, int dfactorRGB, int sfactorAlpha, int dfactorAlpha) {
        VRenderSystem.blendFuncSeparate(sfactorRGB, dfactorRGB, sfactorAlpha, dfactorAlpha);
    }

    @Redirect(
            method = "glBlendEquation(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL14C;glBlendEquation(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBlendEquation(int mode) {
        VRenderSystem.blendEquation(mode);
    }

    @Redirect(
            method = "glBlendEquationSeparate(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20C;glBlendEquationSeparate(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glBlendEquationSeparate(int modeRGB, int modeAlpha) {
        VRenderSystem.blendEquationSeparate(modeRGB, modeAlpha);
    }

    @Redirect(
            method = "glDepthFunc(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDepthFunc(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDepthFunc(int func) {
        VRenderSystem.depthFunc(func);
    }

    @Redirect(
            method = "glDepthMask(Z)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glDepthMask(Z)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glDepthMask(boolean flag) {
        VRenderSystem.depthMask(flag);
    }

    @Redirect(
            method = "glColorMask(ZZZZ)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glColorMask(ZZZZ)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        VRenderSystem.colorMask(red, green, blue, alpha);
    }

    @Redirect(
            method = "glViewport(IIII)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glViewport(IIII)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glViewport(int x, int y, int width, int height) {
        GlDirectDispatch.glViewport(x, y, width, height);
    }

    @Redirect(
            method = "glClear(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glClear(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glClear(int mask) {
        VRenderSystem.clear(mask);
    }

    @Redirect(
            method = "glClearColor(FFFF)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glClearColor(FFFF)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glClearColor(float red, float green, float blue, float alpha) {
        VRenderSystem.setClearColor(red, green, blue, alpha);
    }

    @Redirect(
            method = "glClearDepth(D)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glClearDepth(D)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glClearDepth(double depth) {
        VRenderSystem.clearDepth(depth);
    }

    @Redirect(
            method = "glCullFace(I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glCullFace(I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glCullFace(int mode) {
        VRenderSystem.cullFace(mode);
    }

    @Redirect(
            method = "glPolygonMode(II)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glPolygonMode(II)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glPolygonMode(int face, int mode) {
        VRenderSystem.setPolygonModeGL(mode);
    }

    @Redirect(
            method = "glStencilFunc(III)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glStencilFunc(III)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glStencilFunc(int func, int ref, int mask) {
        VRenderSystem.stencilFunc(func, ref, mask);
    }

    @Redirect(
            method = "glGetError()I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetError()I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetError() {
        return 0;
    }

    @Redirect(
            method = "glGetInteger(I)I",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetInteger(I)I"),
            remap = false,
            require = 0)
    private int vulkanmod$glGetInteger(int pname) {
        return GlDirectDispatch.glGetInteger(pname);
    }

    @Redirect(
            method = "glGetIntegerv(I[I)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetIntegerv(I[I)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glGetIntegerv(int pname, int[] params) {
        GlDirectDispatch.glGetIntegerv(pname, params);
    }

    @Redirect(
            method = "glGetFloatv(I[F)V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetFloatv(I[F)V"),
            remap = false,
            require = 0)
    private void vulkanmod$glGetFloatv(int pname, float[] params) {
        GlDirectDispatch.glGetFloatv(pname, params);
    }

    @Redirect(
            method = "glGetBoolean(I)Z",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetBoolean(I)Z"),
            remap = false,
            require = 0)
    private boolean vulkanmod$glGetBoolean(int pname) {
        return GlDirectDispatch.glGetBoolean(pname);
    }

    @Redirect(
            method = "glGetString(I)Ljava/lang/String;",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11C;glGetString(I)Ljava/lang/String;"),
            remap = false,
            require = 0)
    private String vulkanmod$glGetString(int name) {
        return GlDirectDispatch.glGetString(name);
    }
}
