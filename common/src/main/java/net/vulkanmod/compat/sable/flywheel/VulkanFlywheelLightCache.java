package net.vulkanmod.compat.sable.flywheel;

import net.minecraft.core.SectionPos;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.BiConsumer;

/** CPU cache only. Collection must run on a thread where the level can be read safely. */
final class VulkanFlywheelLightCache {
    private final BiConsumer<ByteBuffer, Long> collect;
    private final TreeSet<Long> requested = new TreeSet<>();
    private final TreeSet<Long> extra = new TreeSet<>();
    private final TreeSet<Long> dirty = new TreeSet<>();
    private final Map<Long, byte[]> sections = new HashMap<>();

    VulkanFlywheelLightCache(VulkanFlywheelLightData light) {
        this(Objects.requireNonNull(light)::collect);
    }

    VulkanFlywheelLightCache(BiConsumer<ByteBuffer, Long> collect) {
        this.collect = Objects.requireNonNull(collect);
    }

    /** Replace the complete set of sections needed by the caller. */
    synchronized void sections(Collection<Long> needed) {
        Objects.requireNonNull(needed);
        requested.clear();
        requested.addAll(needed);
        reconcileNeeded();
    }

    /** Replace extra world-space sections needed by active embedded visuals (contraptions / sublevels). */
    synchronized void extraSections(Collection<Long> additional) {
        Objects.requireNonNull(additional);
        if (extra.size() == additional.size() && extra.containsAll(additional)) {
            return;
        }
        extra.clear();
        extra.addAll(additional);
        reconcileNeeded();
    }

    private void reconcileNeeded() {
        var combined = new TreeSet<Long>(requested);
        combined.addAll(extra);
        for (long section : combined) {
            if (!sections.containsKey(section)) dirty.add(section);
        }
        dirty.retainAll(combined);
        sections.keySet().retainAll(combined);
    }

    /** Neighboring requested sections contain the changed section's halo. */
    synchronized void onLightUpdate(long section) {
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 1; y++) for (int z = -1; z <= 1; z++) {
            long neighbor = SectionPos.offset(section, x, y, z);
            if (requested.contains(neighbor) || extra.contains(neighbor)) dirty.add(neighbor);
        }
    }

    /** Collect dirty sections and return a self-contained, stable snapshot in signed-long section order. */
    synchronized Snapshot snapshot() {
        var replacements = new HashMap<Long, byte[]>();
        if (!dirty.isEmpty()) {
            ByteBuffer scratch = MemoryUtil.memAlloc(VulkanFlywheelLightData.SIZE);
            try {
                for (long section : dirty) {
                    scratch.clear();
                    collect.accept(scratch, section);
                    byte[] data = new byte[VulkanFlywheelLightData.SIZE];
                    scratch.clear();
                    scratch.get(data);
                    replacements.put(section, data);
                }
            } finally {
                MemoryUtil.memFree(scratch);
            }
        }
        // Do not publish partial collection if a collector throws.
        sections.putAll(replacements);
        dirty.clear();
        var combined = new TreeSet<Long>(requested);
        combined.addAll(extra);
        byte[] packed = new byte[Math.multiplyExact(combined.size(), VulkanFlywheelLightData.SIZE)];
        var lut = new HashMap<Long, Integer>();
        int index = 0;
        for (long section : combined) {
            lut.put(section, index);
            System.arraycopy(sections.get(section), 0, packed, index * VulkanFlywheelLightData.SIZE, VulkanFlywheelLightData.SIZE);
            index++;
        }
        return new Snapshot(packed, lut);
    }

    static final class Snapshot {
        private final byte[] packed;
        private final Map<Long, Integer> lut;

        private Snapshot(byte[] packed, Map<Long, Integer> lut) {
            this.packed = packed;
            this.lut = Collections.unmodifiableMap(lut);
        }

        /** Read-only heap bytes, in LUT index order; each call has independent position/limit. */
        ByteBuffer data() { return ByteBuffer.wrap(packed).asReadOnlyBuffer(); }
        /** Maps packed SectionPos to its zero-based payload index, not a byte offset. */
        Map<Long, Integer> lut() { return lut; }
    }
}
