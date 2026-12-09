package net.vulkanmod.compat.opengl;

import net.minecraft.client.Minecraft;
import net.vulkanmod.compat.gl.GlCapabilityState;
import net.vulkanmod.compat.gl.GlIntegerState;
import net.vulkanmod.compat.gl.GlPixelStore;
import net.vulkanmod.gl.GlBuffer;
import net.vulkanmod.gl.GlFramebuffer;
import net.vulkanmod.gl.GlProgram;
import net.vulkanmod.gl.GlSync;
import net.vulkanmod.gl.GlTexture;
import net.vulkanmod.gl.GlVertexArray;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Pure-Java direct OpenGL emulation entrypoints shared by emulated function
 * trampolines and mod-specific direct-dispatch mixins (such as Distant Horizons'
 * {@code LWJGL3Service}), preserving exact GL state parity without crossing JNI/libffi.
 */
public final class GlDirectDispatch {
    private static final int[] VIEWPORT = new int[4];

    private static final int GL_VIEWPORT = 0x0BA2;
    private static final int GL_COLOR_CLEAR_VALUE = 0x0C22;
    private static final int GL_DEPTH_CLEAR_VALUE = 0x0B73;
    private static final int GL_LINE_WIDTH = 0x0B21;
    private static final int GL_MAJOR_VERSION = 0x821B;
    private static final int GL_MINOR_VERSION = 0x821C;
    private static final int GL_NUM_EXTENSIONS = 0x821D;
    private static final int GL_CONTEXT_FLAGS = 0x821E;
    private static final int GL_CONTEXT_PROFILE_MASK = 0x9126;
    private static final int GL_VENDOR = 0x1F00;
    private static final int GL_RENDERER = 0x1F01;
    private static final int GL_VERSION = 0x1F02;
    private static final int GL_EXTENSIONS = 0x1F03;
    private static final int GL_SHADING_LANGUAGE_VERSION = 0x8B8C;
    private static final int GL_DEPTH_TEST = 0x0B71;
    private static final int GL_STENCIL_TEST = 0x0B90;
    private static final int GL_CULL_FACE = 0x0B44;
    private static final int GL_BLEND = 0x0BE2;
    private static final int GL_SCISSOR_TEST = 0x0C11;

    private GlDirectDispatch() {
    }

    public static void ensureViewport() {
        if (Renderer.isViewportInitialized()) {
            VIEWPORT[0] = Renderer.getGlViewport(0);
            VIEWPORT[1] = Renderer.getGlViewport(1);
            VIEWPORT[2] = Renderer.getGlViewport(2);
            VIEWPORT[3] = Renderer.getGlViewport(3);
            return;
        }
        if (VIEWPORT[2] == 0 || VIEWPORT[3] == 0) {
            try {
                var window = Minecraft.getInstance().getWindow();
                VIEWPORT[0] = 0;
                VIEWPORT[1] = 0;
                VIEWPORT[2] = window.getWidth();
                VIEWPORT[3] = window.getHeight();
            } catch (Throwable ignored) {
            }
        }
    }

    public static int viewportComponent(int index) {
        return VIEWPORT[index];
    }

    public static void glViewport(int x, int y, int width, int height) {
        VIEWPORT[0] = x;
        VIEWPORT[1] = y;
        VIEWPORT[2] = width;
        VIEWPORT[3] = height;
        if (Renderer.getInstance() != null) {
            Renderer.setGlViewport(x, y, width, height);
        }
    }

    public static void glEnable(int cap) {
        switch (cap) {
            case GL_DEPTH_TEST -> VRenderSystem.enableDepthTest();
            case GL_STENCIL_TEST -> VRenderSystem.enableStencilTest();
            case GL_CULL_FACE -> VRenderSystem.enableCull();
            case GL_BLEND -> VRenderSystem.enableBlend();
            case GL_SCISSOR_TEST -> Renderer.setScissorEnabled(true);
            default -> {
            }
        }
    }

    public static void glDisable(int cap) {
        switch (cap) {
            case GL_DEPTH_TEST -> VRenderSystem.disableDepthTest();
            case GL_STENCIL_TEST -> VRenderSystem.disableStencilTest();
            case GL_CULL_FACE -> VRenderSystem.disableCull();
            case GL_BLEND -> VRenderSystem.disableBlend();
            case GL_SCISSOR_TEST -> Renderer.setScissorEnabled(false);
            default -> {
            }
        }
    }

    public static int integerValue(int pname, int index) {
        return switch (pname) {
            case GL_MAJOR_VERSION -> 3;
            case GL_MINOR_VERSION -> 3;
            case GL_NUM_EXTENSIONS -> 0;
            case GL_CONTEXT_PROFILE_MASK -> 1;
            case GL_CONTEXT_FLAGS -> 0;
            default -> GlPixelStore.isPixelStoreParameter(pname)
                    ? GlPixelStore.getInteger(pname)
                    : GlIntegerState.getInteger(pname, index);
        };
    }

    public static int componentCount(int pname) {
        return switch (pname) {
            case GL_MAJOR_VERSION, GL_MINOR_VERSION, GL_NUM_EXTENSIONS, GL_CONTEXT_PROFILE_MASK, GL_CONTEXT_FLAGS -> 1;
            default -> GlPixelStore.isPixelStoreParameter(pname) ? 1 : GlIntegerState.getComponentCount(pname);
        };
    }

    public static int glGetInteger(int pname) {
        if (pname == GL_VIEWPORT) {
            ensureViewport();
            return VIEWPORT[0];
        }
        return switch (pname) {
            case GL_MAJOR_VERSION -> 3;
            case GL_MINOR_VERSION -> 3;
            case GL_NUM_EXTENSIONS -> 0;
            case GL_CONTEXT_PROFILE_MASK -> 1;
            case GL_CONTEXT_FLAGS -> 0;
            default -> GlPixelStore.isPixelStoreParameter(pname)
                    ? GlPixelStore.getInteger(pname)
                    : GlIntegerState.getInteger(pname);
        };
    }

    public static void glGetIntegerv(int pname, int[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if (pname == GL_VIEWPORT) {
            ensureViewport();
            int n = Math.min(4, params.length);
            for (int i = 0; i < n; i++) {
                params[i] = VIEWPORT[i];
            }
            return;
        }
        int count = componentCount(pname);
        if (count == 1) {
            params[0] = integerValue(pname, 0);
            return;
        }
        int n = Math.min(count, params.length);
        for (int i = 0; i < n; i++) {
            params[i] = integerValue(pname, i);
        }
    }

    public static void glGetFloatv(int pname, float[] params) {
        if (params == null || params.length == 0) {
            return;
        }
        if (pname == GL_VIEWPORT) {
            ensureViewport();
            int n = Math.min(4, params.length);
            for (int i = 0; i < n; i++) {
                params[i] = VIEWPORT[i];
            }
        } else if (pname == GL_COLOR_CLEAR_VALUE) {
            int n = Math.min(4, params.length);
            for (int i = 0; i < n; i++) {
                params[i] = VRenderSystem.clearColor.get(i);
            }
        } else if (pname == GL_DEPTH_CLEAR_VALUE) {
            params[0] = VRenderSystem.clearDepthValue;
        } else if (pname == GL_LINE_WIDTH) {
            params[0] = 1.0f;
        } else {
            int count = componentCount(pname);
            if (count == 1) {
                params[0] = integerValue(pname, 0);
                return;
            }
            int n = Math.min(count, params.length);
            for (int i = 0; i < n; i++) {
                params[i] = integerValue(pname, i);
            }
        }
    }

    public static boolean glGetBoolean(int pname) {
        if (GlIntegerState.isBooleanIntegerState(pname)) {
            return glGetInteger(pname) != GL11.GL_FALSE;
        }
        return GlCapabilityState.isEnabled(pname);
    }

    public static String glGetString(int name) {
        return switch (name) {
            case GL_VENDOR -> "VulkanMod";
            case GL_RENDERER -> "VulkanMod Vulkan Renderer";
            case GL_VERSION -> GlFunctionRegistry.REPORTED_GL_VERSION;
            case GL_SHADING_LANGUAGE_VERSION -> "3.30";
            case GL_EXTENSIONS -> "";
            default -> "";
        };
    }

    public static void nglBufferData(int target, long size, long data, int usage) {
        if (data != 0L && size > 0L) {
            GlBuffer.glBufferData(target, MemoryUtil.memByteBuffer(data, (int) size), usage);
        } else {
            GlBuffer.glBufferData(target, size, usage);
        }
    }

    public static long nglMapBuffer(int target, int access) {
        ByteBuffer mapped = GlBuffer.glMapBuffer(target, access);
        return mapped == null ? 0L : MemoryUtil.memAddress(mapped);
    }

    public static void glUniform3fv(int location, FloatBuffer value) {
        if (value != null && value.remaining() >= 3) {
            int pos = value.position();
            GlProgram.uniform3f(location, value.get(pos), value.get(pos + 1), value.get(pos + 2));
        }
    }

    public static void glUniform3fv(int location, float[] value) {
        if (value != null && value.length >= 3) {
            GlProgram.uniform3f(location, value[0], value[1], value[2]);
        }
    }

    public static void glUniform4fv(int location, FloatBuffer value) {
        if (value != null && value.remaining() >= 4) {
            int pos = value.position();
            GlProgram.uniform4f(location, value.get(pos), value.get(pos + 1), value.get(pos + 2), value.get(pos + 3));
        }
    }

    public static void glUniform4fv(int location, float[] value) {
        if (value != null && value.length >= 4) {
            GlProgram.uniform4f(location, value[0], value[1], value[2], value[3]);
        }
    }

    public static void glDrawElementsBaseVertex(int mode, int count, int type, long indices, int basevertex) {
        if (basevertex == 0) {
            GlDrawContract.drawElements(mode, count, type, indices);
        }
    }

    public static int glGetSynci(long sync, int pname, IntBuffer length) {
        if (length != null && length.remaining() > 0) {
            length.put(length.position(), 1);
        }
        return GlSync.getSynci(sync, pname);
    }

    public static void glGenTextures(int[] textures) {
        if (textures == null) {
            return;
        }
        for (int i = 0; i < textures.length; i++) {
            textures[i] = GlTexture.genTextureId();
        }
    }

    public static void glDeleteTextures(int[] textures) {
        if (textures == null) {
            return;
        }
        for (int texture : textures) {
            GlTexture.glDeleteTextures(texture);
        }
    }

    public static boolean glIsTexture(int texture) {
        return texture == 0 || GlTexture.getTexture(texture) != null;
    }

    public static boolean glIsFramebuffer(int framebuffer) {
        return framebuffer == 0 || GlFramebuffer.getFramebuffer(framebuffer) != null;
    }

    public static boolean glIsVertexArray(int array) {
        return GlVertexArray.isVertexArray(array);
    }

    public static boolean glIsBuffer(int buffer) {
        return GlBuffer.glIsBuffer(buffer);
    }

    public static boolean glIsProgram(int program) {
        return GlProgram.isProgram(program);
    }

    public static void glTexParameteri(int target, int pname, int param) {
        if (target == GL11.GL_TEXTURE_2D) {
            GlTexture.texParameteri(target, pname, param);
        }
    }

    public static void glFramebufferTexture(int target, int attachment, int texture, int level) {
        GlFramebuffer.framebufferTexture2D(target, attachment, GL11.GL_TEXTURE_2D, texture, level);
    }
}
