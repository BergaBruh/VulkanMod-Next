package net.caffeinemc.mods.sodium.api.math;

import net.caffeinemc.mods.sodium.api.util.NormI8;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/**
 * Allocation-free JOML matrix transformation helpers for positions and packed normals.
 */
public final class MatrixHelper {
    private MatrixHelper() {
    }

    public static float transformPositionX(Matrix4f mat, float x, float y, float z) {
        return mat.m00() * x + mat.m10() * y + mat.m20() * z + mat.m30();
    }

    public static float transformPositionY(Matrix4f mat, float x, float y, float z) {
        return mat.m01() * x + mat.m11() * y + mat.m21() * z + mat.m31();
    }

    public static float transformPositionZ(Matrix4f mat, float x, float y, float z) {
        return mat.m02() * x + mat.m12() * y + mat.m22() * z + mat.m32();
    }

    public static float transformNormalX(Matrix3f mat, float x, float y, float z) {
        return mat.m00() * x + mat.m10() * y + mat.m20() * z;
    }

    public static float transformNormalY(Matrix3f mat, float x, float y, float z) {
        return mat.m01() * x + mat.m11() * y + mat.m21() * z;
    }

    public static float transformNormalZ(Matrix3f mat, float x, float y, float z) {
        return mat.m02() * x + mat.m12() * y + mat.m22() * z;
    }

    public static int transformNormal(Matrix3f mat, boolean normalized, float x, float y, float z) {
        float tx = transformNormalX(mat, x, y, z);
        float ty = transformNormalY(mat, x, y, z);
        float tz = transformNormalZ(mat, x, y, z);
        float lenSq = tx * tx + ty * ty + tz * tz;
        if (lenSq > 0.0f && (normalized || lenSq > 1.0001f)) {
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            tx *= invLen;
            ty *= invLen;
            tz *= invLen;
        }
        return NormI8.pack(tx, ty, tz);
    }

    public static int transformNormal(Matrix3f mat, float x, float y, float z) {
        return transformNormal(mat, true, x, y, z);
    }

    public static int transformNormal(Matrix3f mat, int packedNormal) {
        return transformNormal(
                mat,
                true,
                NormI8.unpackX(packedNormal),
                NormI8.unpackY(packedNormal),
                NormI8.unpackZ(packedNormal));
    }
}
