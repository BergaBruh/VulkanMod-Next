package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.model.IndexSequence;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.vertex.MutableVertexList;
import dev.engine_room.flywheel.lib.model.QuadIndexSequence;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Run with project classes, Flywheel, LWJGL natives and -ea; no Vulkan device required. */
public final class VulkanFlywheelMeshSmokeTest {
    public static void main(String[] args) {
        Mesh mesh = new Mesh() {
            public int vertexCount() { return 2; }
            public int indexCount() { return 12; }
            public IndexSequence indexSequence() { return QuadIndexSequence.INSTANCE; }
            public Vector4fc boundingSphere() { return null; }
            public void write(MutableVertexList out) {
                for (int i = 0; i < 2; i++) {
                    out.x(i, 1 + i); out.y(i, 2 + i); out.z(i, 3 + i);
                    out.r(i, 1); out.g(i, 0); out.b(i, 1); out.a(i, 1);
                    out.u(i, .25f + i); out.v(i, .75f + i);
                    out.light(i, 0x00f00080); out.normalX(i, -1); out.normalY(i, 0); out.normalZ(i, 1);
                }
            }
        };
        ByteBuffer data = MemoryUtil.memAlloc(64).order(ByteOrder.nativeOrder());
        ByteBuffer indices = MemoryUtil.memAlloc(48).order(ByteOrder.nativeOrder());
        try {
            VulkanFlywheelMesh.packVertices(mesh, data, 2);
            for (int i = 0; i < 2; i++) {
                int p = 32 * i;
                assert data.getFloat(p) == 1 + i && data.getFloat(p + 4) == 2 + i && data.getFloat(p + 8) == 3 + i;
                assert (data.get(p + 12) & 255) == 255 && data.get(p + 13) == 0 && (data.get(p + 14) & 255) == 255 && (data.get(p + 15) & 255) == 255;
                assert data.getFloat(p + 16) == .25f + i && data.getFloat(p + 20) == .75f + i;
                assert data.getInt(p + 24) == 0x00f00080;
                assert data.get(p + 28) == -127 && data.get(p + 29) == 0 && data.get(p + 30) == 127 && data.get(p + 31) == 0;
            }
            mesh.indexSequence().fill(MemoryUtil.memAddress(indices), mesh.indexCount());
            int[] expected = {0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7};
            for (int i = 0; i < expected.length; i++) assert indices.getInt(i * 4) == expected[i];
            System.out.println("Flywheel mesh packing and indices OK");
        } finally {
            MemoryUtil.memFree(data);
            MemoryUtil.memFree(indices);
        }
    }
}
