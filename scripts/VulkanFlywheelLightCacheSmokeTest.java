package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.core.SectionPos;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Standalone smoke test: compile and run with the project runtime classpath. */
public final class VulkanFlywheelLightCacheSmokeTest {
    public static void main(String[] args) {
        var calls = new HashMap<Long, Integer>();
        boolean[] fail = {false};
        var cache = new VulkanFlywheelLightCache((buffer, section) -> {
            calls.merge(section, 1, Integer::sum);
            if (fail[0]) throw new IllegalStateException("test");
            buffer.order(java.nio.ByteOrder.BIG_ENDIAN);
            buffer.putLong(0, section);
            buffer.putInt(8, calls.get(section));
        });
        long center = SectionPos.asLong(-2, 3, 4);
        var wanted = new ArrayList<Long>();
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            wanted.add(SectionPos.offset(center, x, y, z));
        }
        long far = SectionPos.offset(center, 2, 0, 0);
        wanted.add(far);
        cache.sections(wanted);
        wanted.clear(); // The cache owns its request set.
        var first = cache.snapshot();
        check(first.lut().size() == 28 && calls.size() == 28, "initial collection");
        long previous = Long.MIN_VALUE;
        var sorted = first.lut().entrySet().stream().sorted(Map.Entry.comparingByValue()).toList();
        for (int i = 0; i < sorted.size(); i++) {
            var entry = sorted.get(i);
            check(entry.getValue() == i && entry.getKey() >= previous, "deterministic LUT");
            check(first.data().getLong(i * VulkanFlywheelLightData.SIZE) == entry.getKey(), "payload/LUT");
            previous = entry.getKey();
        }
        cache.onLightUpdate(center);
        var second = cache.snapshot();
        check(calls.get(center) == 2 && calls.get(far) == 1, "neighbor collection");
        check(calls.values().stream().mapToInt(Integer::intValue).sum() == 55, "27 affected sections");
        check(first.data().getInt(first.lut().get(center) * VulkanFlywheelLightData.SIZE + 8) == 1, "old snapshot stable");
        check(second.data().getInt(second.lut().get(center) * VulkanFlywheelLightData.SIZE + 8) == 2, "updated snapshot");
        check(second.data().isReadOnly(), "snapshot immutable");
        ByteBuffer view = second.data();
        view.position(5);
        check(second.data().position() == 0, "independent views");
        try { second.lut().clear(); throw new AssertionError("mutable LUT"); } catch (UnsupportedOperationException expected) { }
        cache.sections(java.util.List.of(far));
        check(cache.snapshot().lut().equals(Map.of(far, 0)), "removed sections");
        check(first.lut().size() == 28, "old LUT stable");
        cache.onLightUpdate(far);
        fail[0] = true;
        try { cache.snapshot(); throw new AssertionError("collector failure ignored"); } catch (IllegalStateException expected) { }
        fail[0] = false;
        check(cache.snapshot().data().getLong(0) == far, "retry after failure");
        cache.sections(java.util.List.of());
        check(cache.snapshot().data().remaining() == 0 && cache.snapshot().lut().isEmpty(), "empty snapshot");
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
