package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.backend.engine.LightDataCollector;
import dev.engine_room.flywheel.backend.engine.LightStorage;
import net.minecraft.world.level.LevelAccessor;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Objects;

/** CPU-side Flywheel section payload; the caller owns the destination and its GPU upload. */
final class VulkanFlywheelLightData {
    static final int SIZE = LightStorage.SECTION_SIZE_BYTES;
    static final int SOLID_SIZE = LightStorage.SOLID_SIZE_BYTES;
    private final LightDataCollector collector;

    VulkanFlywheelLightData(LevelAccessor level) {
        this(LightDataCollector.of(Objects.requireNonNull(level)));
    }

    VulkanFlywheelLightData(LightDataCollector collector) {
        this.collector = Objects.requireNonNull(collector);
    }

    /** Writes at the current position without changing it. Section is a packed SectionPos. */
    void collect(ByteBuffer dst, long section) {
        Objects.requireNonNull(dst);
        if (!dst.isDirect() || dst.isReadOnly() || dst.remaining() < SIZE) {
            throw new IllegalArgumentException("Need a writable direct buffer with " + SIZE + " bytes remaining");
        }
        long ptr = MemoryUtil.memAddress(dst);
        // The collector only writes the nonzero prefix of the solid bitset.
        MemoryUtil.memSet(ptr, 0, SIZE);
        collector.collectSection(ptr, section);
    }
}
