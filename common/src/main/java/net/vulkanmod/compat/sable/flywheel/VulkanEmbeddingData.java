package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.core.SectionPos;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

public final class VulkanEmbeddingData {
    private final Matrix4f pose = new Matrix4f();
    private final Matrix3f normal = new Matrix3f();
    private final Matrix4f lightingTransform = new Matrix4f();
    private int lightingSceneId;
    private float skyLightScale = 1.0f;

    public synchronized void updateTransforms(Matrix4fc pose, Matrix3fc normal) {
        this.pose.set(pose);
        this.normal.set(normal);
    }

    synchronized boolean updateTransformsAndCheckChanged(Matrix4fc pose, Matrix3fc normal) {
        boolean changed = !this.pose.equals(pose) || !this.normal.equals(normal);
        if (changed) {
            this.pose.set(pose);
            this.normal.set(normal);
        }
        return changed;
    }

    /**
     * Updates transforms and reports whether world-space light section coverage could have changed.
     * For a section-aligned leaf root embedding (no parent, no children), rotation and sub-section
     * translation inside the same 16x16x16 section cannot change its center section coordinate.
     */
    synchronized boolean updateTransformsAndCheckLightSectionDirty(Matrix4fc pose, Matrix3fc normal,
                                                                   boolean leafRootSectionAligned) {
        boolean changed = !this.pose.equals(pose) || !this.normal.equals(normal);
        if (!changed) {
            return false;
        }
        if (!leafRootSectionAligned) {
            this.pose.set(pose);
            this.normal.set(normal);
            return true;
        }
        float oldTx = this.pose.m30();
        float oldTy = this.pose.m31();
        float oldTz = this.pose.m32();
        float newTx = pose.m30();
        float newTy = pose.m31();
        float newTz = pose.m32();
        this.pose.set(pose);
        this.normal.set(normal);
        if (lightingSceneId != 0) {
            return false;
        }
        boolean oldFinite = Float.isFinite(oldTx) && Float.isFinite(oldTy) && Float.isFinite(oldTz);
        boolean newFinite = Float.isFinite(newTx) && Float.isFinite(newTy) && Float.isFinite(newTz);
        if (oldFinite != newFinite) {
            return true;
        }
        if (!newFinite) {
            return false;
        }
        return SectionPos.blockToSectionCoord((int) Math.floor(oldTx)) != SectionPos.blockToSectionCoord((int) Math.floor(newTx))
                || SectionPos.blockToSectionCoord((int) Math.floor(oldTy)) != SectionPos.blockToSectionCoord((int) Math.floor(newTy))
                || SectionPos.blockToSectionCoord((int) Math.floor(oldTz)) != SectionPos.blockToSectionCoord((int) Math.floor(newTz));
    }

    synchronized boolean rootTranslationIfSceneZero(Vector3f dst) {
        if (lightingSceneId != 0) {
            return false;
        }
        dst.set(pose.m30(), pose.m31(), pose.m32());
        return true;
    }

    public synchronized void updateLighting(Matrix4fc transform, int sceneId, float skyLightScale) {
        this.lightingTransform.set(transform);
        this.lightingSceneId = sceneId;
        this.skyLightScale = skyLightScale;
    }

    public synchronized Matrix4f pose() {
        return new Matrix4f(pose);
    }

    synchronized void poseInto(Matrix4f dst) {
        dst.set(pose);
    }

    public synchronized Matrix3f normal() {
        return new Matrix3f(normal);
    }

    synchronized void normalInto(Matrix3f dst) {
        dst.set(normal);
    }

    public synchronized Matrix4f lightingTransform() {
        return new Matrix4f(lightingTransform);
    }

    synchronized void lightingTransformInto(Matrix4f dst) {
        dst.set(lightingTransform);
    }

    public synchronized int lightingSceneId() {
        return lightingSceneId;
    }

    public synchronized float skyLightScale() {
        return skyLightScale;
    }
}
