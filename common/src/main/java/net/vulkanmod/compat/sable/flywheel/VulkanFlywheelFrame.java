package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.core.Vec3i;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;

final class VulkanFlywheelFrame {
    static final int SIZE = 384;

    static void write(ByteBuffer dst, Matrix4fc viewProjection, Vector3fc camera, float ticks, int fogShape,
                      int material, float[] fogColor, float fogStart, float fogEnd, boolean constantAmbient,
                      Vector3fc light0, Vector3fc light1, Matrix4fc pose, Matrix3fc normal, Vec3i origin) {
        writeViewProjection(dst, viewProjection);
        vec3(dst, 64, camera);
        dst.putFloat(80, ticks).putFloat(84, ticks / 20).putInt(88, fogShape).putInt(92, material);
        for (int i = 0; i < 4; i++) dst.putFloat(96 + i * Float.BYTES, fogColor[i]);
        dst.putFloat(112, fogStart).putFloat(116, fogEnd).putInt(120, constantAmbient ? 1 : 0).putInt(124, 0);
        vec3(dst, 128, light0);
        vec3(dst, 144, light1);
        writePoseAndNormal(dst, pose, normal);
        dst.putInt(272, origin.getX()).putInt(276, origin.getY()).putInt(280, origin.getZ()).putInt(284, 0);
        writeLighting(dst, pose, 0, 1.0f);
    }

    /** Writes frame/pass-invariant fields once per Flywheel geometry pass. */
    static void writePassGlobals(ByteBuffer dst, Matrix4fc viewProjection, Vector3fc camera, float ticks, int fogShape,
                                 float[] fogColor, float fogStart, float fogEnd, boolean constantAmbient,
                                 Vector3fc light0, Vector3fc light1, Vec3i origin, Matrix4fc rawProjection) {
        writeViewProjection(dst, viewProjection);
        vec3(dst, 64, camera);
        dst.putFloat(80, ticks).putFloat(84, ticks / 20).putInt(88, fogShape).putInt(92, 0);
        for (int i = 0; i < 4; i++) dst.putFloat(96 + i * Float.BYTES, fogColor[i]);
        dst.putFloat(112, fogStart).putFloat(116, fogEnd).putInt(120, constantAmbient ? 1 : 0).putInt(124, 0);
        vec3(dst, 128, light0);
        vec3(dst, 144, light1);
        dst.putInt(272, origin.getX()).putInt(276, origin.getY()).putInt(280, origin.getZ()).putInt(284, 0);
        writeDepthZW(dst, rawProjection);
    }

    /** Writes group-invariant pose, normal, and lighting scene fields once per group or embedding. */
    static void writeGroupTransforms(ByteBuffer dst, Matrix4fc pose, Matrix3fc normal,
                                     Matrix4fc lightingSceneMatrix, int lightingSceneId, float skyLightScale) {
        writePoseAndNormal(dst, pose, normal);
        writeLighting(dst, lightingSceneMatrix, lightingSceneId, skyLightScale);
    }

    /** Updates only the 4-byte packed material properties field between meshes in the same group. */
    static void writeMaterial(ByteBuffer dst, int material) {
        dst.putInt(92, material);
    }

    private static void writeViewProjection(ByteBuffer dst, Matrix4fc viewProjection) {
        // Convert the OpenGL clip-space Z from RenderContext directly into dst without allocating a Matrix4f.
        viewProjection.get(0, dst);
        dst.putFloat(8, (viewProjection.m02() + viewProjection.m03()) * 0.5f)
                .putFloat(24, (viewProjection.m12() + viewProjection.m13()) * 0.5f)
                .putFloat(40, (viewProjection.m22() + viewProjection.m23()) * 0.5f)
                .putFloat(56, (viewProjection.m32() + viewProjection.m33()) * 0.5f);
    }

    private static void writePoseAndNormal(ByteBuffer dst, Matrix4fc pose, Matrix3fc normal) {
        pose.get(160, dst);
        for (int col = 0; col < 3; col++) {
            for (int row = 0; row < 3; row++) dst.putFloat(224 + col * 16 + row * 4, normal.get(col, row));
            dst.putFloat(236 + col * 16, 0);
        }
    }

    static void writeLighting(ByteBuffer dst, Matrix4fc lightingSceneMatrix, int lightingSceneId, float skyLightScale) {
        lightingSceneMatrix.get(304, dst);
        dst.putInt(368, lightingSceneId)
                .putFloat(372, skyLightScale)
                .putInt(376, 0)
                .putInt(380, 0);
    }

    /**
     * Writes the depth contract {@code z_ndc = (a * z_eye + b) / (c * z_eye + d)} used by the OIT depth maths.
     * <p>
     * It must come from the camera-relative projection (Flywheel's {@code RenderContext#projection()}): that is
     * the matrix whose z/w rows define {@code gl_FragCoord.z}, with view-space eye depth as its input. The matrix
     * the instancing draws rasterise with ({@code viewProjection * translate(-camera)}) produces the same clip
     * position, but its z/w rows live in world space, so inverting it yields the world coordinate instead of the
     * camera distance — off by the camera offset, which pushes every OIT layer into the wrong wavelet bin.
     * {@code viewProjection()} is not usable either: its z/w rows carry the camera rotation, so a one dimensional
     * depth formula stops being exact.
     */
    static void writeDepthZW(ByteBuffer dst, Matrix4fc projection) {
        dst.putFloat(288, (projection.m22() + projection.m23()) * 0.5f)
                .putFloat(292, (projection.m32() + projection.m33()) * 0.5f)
                .putFloat(296, projection.m23())
                .putFloat(300, projection.m33());
    }

    private static void vec3(ByteBuffer dst, int offset, Vector3fc vec) {
        dst.putFloat(offset, vec.x()).putFloat(offset + 4, vec.y()).putFloat(offset + 8, vec.z()).putFloat(offset + 12, 0);
    }
}
