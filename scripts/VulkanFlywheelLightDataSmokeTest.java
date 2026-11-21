package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.backend.engine.LightDataCollector;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/** Standalone: run on the project runtime classpath with LWJGL natives. */
public final class VulkanFlywheelLightDataSmokeTest {
    public static void main(String[] args) {
        var collector = new TestCollector();
        var light = new VulkanFlywheelLightData(collector);
        ByteBuffer dst = ByteBuffer.allocateDirect(VulkanFlywheelLightData.SIZE + 10);
        for (int i = 0; i < dst.capacity(); i++) dst.put(i, (byte) 0x7f);
        dst.position(5);
        light.collect(dst, 123);
        check(collector.section == 123 && dst.position() == 5, "section/position");
        check(dst.get(4) == 0x7f && dst.get(dst.capacity() - 1) == 0x7f, "bounds");
        int solid = 5;
        int bytes = solid + VulkanFlywheelLightData.SOLID_SIZE;
        check(VulkanFlywheelLightData.SOLID_SIZE == 732 && VulkanFlywheelLightData.SIZE == 6564, "sizes");
        check(dst.get(solid) == 1 && dst.get(solid + 1) == 0 && dst.get(bytes - 1) == 0, "solid clearing");
        check((dst.get(bytes) & 255) == 0xf1, "low corner");
        check((dst.get(bytes + 1 + 18 + 324) & 255) == 0x2e, "center origin");
        check((dst.get(bytes + 5831) & 255) == 0xa5, "high corner");
        light.collect(dst, 456);
        for (int y = -1; y <= 16; y++) for (int z = -1; z <= 16; z++) for (int x = -1; x <= 16; x++) {
            int index = x + 1 + (z + 1) * 18 + (y + 1) * 324;
            int expected = ((x + 1) & 15) | (((z + y + 2) & 15) << 4);
            check((dst.get(bytes + index) & 255) == expected, "halo at " + x + "," + y + "," + z);
        }
        light.collect(dst, 0);
        check(dst.get(solid) == 0 && dst.get(bytes) == 0 && dst.get(bytes + 5831) == 0, "reuse clearing");
        expectInvalid(light, ByteBuffer.allocate(VulkanFlywheelLightData.SIZE));
        expectInvalid(light, ByteBuffer.allocateDirect(VulkanFlywheelLightData.SIZE - 1));
        expectInvalid(light, ByteBuffer.allocateDirect(VulkanFlywheelLightData.SIZE).asReadOnlyBuffer());
    }

    private static void expectInvalid(VulkanFlywheelLightData light, ByteBuffer buffer) {
        try {
            light.collect(buffer, 0);
            throw new AssertionError("accepted invalid buffer");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class TestCollector extends LightDataCollector {
        long section;
        TestCollector() { super(null, null, null); }
        @Override public void collectSection(long ptr, long section) {
            this.section = section;
            if (section == 0) return;
            if (section == 456) {
                for (int y = -1; y <= 16; y++) for (int z = -1; z <= 16; z++) for (int x = -1; x <= 16; x++) {
                    write(ptr, x, y, z, x + 1, z + y + 2);
                }
                return;
            }
            MemoryUtil.memPutByte(ptr, (byte) 1);
            write(ptr, -1, -1, -1, 1, 15);
            write(ptr, 0, 0, 0, 14, 2);
            write(ptr, 16, 16, 16, 5, 10);
        }
        @Override protected void collectLightData(long ptr, long section) { }
    }
}
