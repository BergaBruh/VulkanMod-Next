package net.vulkanmod.compat.sable.flywheel;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Regression test for the OIT depth contract.
 * <p>
 * The OIT passes read {@code gl_FragCoord.z} produced by {@code projection * modelView * translate(-camera)} and
 * must turn it back into a camera distance ({@code z_eye}). Only the camera-relative projection carries the exact
 * one dimensional {@code z_ndc = (a * z_eye + b) / (c * z_eye + d)} relation; {@code viewProjection()} adds the
 * camera rotation and the instancing matrix adds the camera position, and both break the inversion. Feeding the
 * broken values into the wavelet passes bins every layer at the wrong depth, which is what painted near-black
 * pixels over the translucent geometry.
 */
public final class VulkanFlywheelDepthContractSmokeTest {
    private static final float Z_NEAR = 0.05f;
    private static final float Z_FAR = 512f;
    private static final float TOLERANCE = 0.005f;

    public static void main(String[] args) {
        Matrix4f projection = new Matrix4f().setPerspective((float) Math.toRadians(70.0),
                (float) 854 / 480, Z_NEAR, Z_FAR, true);
        Matrix4f modelView = new Matrix4f().rotateY(0.35f).rotateX(-0.2f);
        Matrix4f viewProjection = new Matrix4f(projection).mul(modelView);
        Vector3f camera = new Vector3f(12.5f, 66.2f, -30.75f);
        // The shader rasterises with the z/w rows halved exactly like VulkanFlywheelFrame.write does,
        // so gl_FragCoord.z must be reproduced through the fixed matrix as well.
        Matrix4f instancing = fixup(new Matrix4f(viewProjection))
                .translate(-camera.x, -camera.y, -camera.z);
        Matrix4f fixedViewProjection = fixup(new Matrix4f(viewProjection));

        float worstRelativeError = 0.0f;
        for (int i = 0; i < 24; i++) {
            Vector3f world = new Vector3f(
                    10.0f + (i % 4) * 1.75f,
                    60.0f + (i / 4) * 2.25f,
                    -40.0f + (i % 3) * 3.5f);
            float eyeDepth = -new Vector3f(world).sub(camera).mulPosition(modelView).z;
            float ndc = ndc(instancing, world);
            float linear = linearDepth(contract(projection), ndc);
            worstRelativeError = Math.max(worstRelativeError, Math.abs(linear - eyeDepth) / eyeDepth);
        }
        if (worstRelativeError > TOLERANCE) {
            throw new AssertionError("depth contract is off by " + worstRelativeError * 100 + "%");
        }

        // Both rejected sources must be measurably wrong, otherwise this test would not guard anything.
        Vector3f world = new Vector3f(14.0f, 63.0f, -36.0f);
        float eyeDepth = -new Vector3f(world).sub(camera).mulPosition(modelView).z;
        float ndc = ndc(instancing, world);
        float fromViewProjection = linearDepth(contract(viewProjection), ndc);
        float fromInstancing = linearDepth(contract(instancing), ndc);
        if (Math.abs(fromViewProjection - eyeDepth) / eyeDepth < 0.02f) {
            throw new AssertionError("viewProjection unexpectedly inverts to the eye depth");
        }
        if (Math.abs(fromInstancing - eyeDepth) / eyeDepth < 1.0f) {
            throw new AssertionError("the instancing matrix unexpectedly inverts to the eye depth");
        }
        System.out.printf("DEPTH_CONTRACT_OK worst=%.4f%% viewProjection=%.2f instancing=%.2f true=%.2f%n",
                worstRelativeError * 100, fromViewProjection, fromInstancing, eyeDepth);
    }

    private static Matrix4f fixup(Matrix4fc m) {
        return new Matrix4f(m)
                .m02((m.m02() + m.m03()) * 0.5f)
                .m12((m.m12() + m.m13()) * 0.5f)
                .m22((m.m22() + m.m23()) * 0.5f)
                .m32((m.m32() + m.m33()) * 0.5f);
    }

    /** Reads the four floats the shader receives as {@code _vkm_depthZW}. */
    private static float[] contract(Matrix4fc projection) {
        ByteBuffer bytes = ByteBuffer.allocateDirect(VulkanFlywheelFrame.SIZE).order(ByteOrder.nativeOrder());
        VulkanFlywheelFrame.writeDepthZW(bytes, projection);
        return new float[]{bytes.getFloat(288), bytes.getFloat(292), bytes.getFloat(296), bytes.getFloat(300)};
    }

    private static float ndc(Matrix4fc matrix, Vector3f position) {
        Vector4f clip = new Vector4f(position.x, position.y, position.z, 1.0f).mul(matrix);
        return clip.z / clip.w;
    }

    /** Mirrors {@code _vkm_eyeDepth()} in {@code oit.glsl}. */
    private static float linearDepth(float[] zw, float ndc) {
        float eye = (zw[1] - zw[3] * ndc) / (zw[2] * ndc - zw[0]);
        return -eye;
    }
}
