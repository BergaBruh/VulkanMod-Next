package net.vulkanmod.compat.sable.flywheel;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntMaps;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * CPU cache only. Collection must run on a thread where the level can be read safely.
 *
 * <p>Uses FastUtil primitive long collections (whose {@code HashCommon.mix} hash avoids the
 * {@code HashMap$TreeNode} bucket collisions caused by {@code SectionPos.asLong}'s bit layout) and
 * caches the latest immutable {@link Snapshot} with a monotonic {@link Snapshot#version()} so
 * unchanged frames incur zero allocations and zero GPU re-uploads.
 */
final class VulkanFlywheelLightCache {
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final BiConsumer<ByteBuffer, Long> collect;
    private final LongOpenHashSet requested = new LongOpenHashSet();
    private final LongOpenHashSet extra = new LongOpenHashSet();
    private final LongOpenHashSet dirty = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<byte[]> sections = new Long2ObjectOpenHashMap<>();
    private ByteBuffer collectScratch;
    private long[] cachedSortedKeys;
    private byte[][] cachedSectionPayloads;
    private Long2IntMap cachedUnmodifiableLut;
    private boolean sectionKeysChanged = true;
    private long version;
    private Snapshot cachedSnapshot;

    VulkanFlywheelLightCache(VulkanFlywheelLightData light) {
        this(Objects.requireNonNull(light)::collect);
    }

    VulkanFlywheelLightCache(BiConsumer<ByteBuffer, Long> collect) {
        this.collect = Objects.requireNonNull(collect);
    }

    /** Replace the complete set of sections needed by the caller (primitive fast path). */
    synchronized void sections(LongCollection needed) {
        Objects.requireNonNull(needed);
        if (sameLongSet(requested, needed)) {
            return;
        }
        requested.clear();
        requested.addAll(needed);
        reconcileNeeded();
    }

    /** Replace the complete set of sections needed by the caller. */
    synchronized void sections(Collection<Long> needed) {
        Objects.requireNonNull(needed);
        if (needed instanceof LongCollection primitive) {
            sections(primitive);
            return;
        }
        if (sameBoxedSet(requested, needed)) {
            return;
        }
        requested.clear();
        for (Long section : needed) {
            requested.add(section.longValue());
        }
        reconcileNeeded();
    }

    /** Replace extra world-space sections needed by active embedded visuals (primitive fast path). */
    synchronized void extraSections(LongCollection additional) {
        Objects.requireNonNull(additional);
        if (sameLongSet(extra, additional)) {
            return;
        }
        extra.clear();
        extra.addAll(additional);
        reconcileNeeded();
    }

    /** Replace extra world-space sections needed by active embedded visuals (contraptions / sublevels). */
    synchronized void extraSections(Collection<Long> additional) {
        Objects.requireNonNull(additional);
        if (additional instanceof LongCollection primitive) {
            extraSections(primitive);
            return;
        }
        if (sameBoxedSet(extra, additional)) {
            return;
        }
        extra.clear();
        for (Long section : additional) {
            extra.add(section.longValue());
        }
        reconcileNeeded();
    }

    private static boolean sameLongSet(LongOpenHashSet current, LongCollection incoming) {
        if (incoming.isEmpty()) {
            return current.isEmpty();
        }
        if (!(incoming instanceof LongSet) || current.size() != incoming.size()) {
            return false;
        }
        LongIterator it = incoming.iterator();
        while (it.hasNext()) {
            if (!current.contains(it.nextLong())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameBoxedSet(LongOpenHashSet current, Collection<Long> incoming) {
        if (incoming.isEmpty()) {
            return current.isEmpty();
        }
        if (!(incoming instanceof Set<?>) || current.size() != incoming.size()) {
            return false;
        }
        for (Long value : incoming) {
            if (value == null || !current.contains(value.longValue())) {
                return false;
            }
        }
        return true;
    }

    private void reconcileNeeded() {
        boolean changed = false;
        LongIterator reqIt = requested.iterator();
        while (reqIt.hasNext()) {
            long section = reqIt.nextLong();
            if (!sections.containsKey(section) && dirty.add(section)) {
                changed = true;
            }
        }
        LongIterator extIt = extra.iterator();
        while (extIt.hasNext()) {
            long section = extIt.nextLong();
            if (!sections.containsKey(section) && dirty.add(section)) {
                changed = true;
            }
        }
        if (!dirty.isEmpty()) {
            LongIterator dirtyIt = dirty.iterator();
            while (dirtyIt.hasNext()) {
                long section = dirtyIt.nextLong();
                if (!requested.contains(section) && !extra.contains(section)) {
                    dirtyIt.remove();
                    changed = true;
                }
            }
        }
        if (!sections.isEmpty()) {
            var secIt = sections.long2ObjectEntrySet().fastIterator();
            while (secIt.hasNext()) {
                long section = secIt.next().getLongKey();
                if (!requested.contains(section) && !extra.contains(section)) {
                    secIt.remove();
                    changed = true;
                    sectionKeysChanged = true;
                }
            }
        }
        if (changed) {
            cachedSnapshot = null;
        }
    }

    /** Neighboring requested sections contain the changed section's halo. */
    synchronized void onLightUpdate(long section) {
        if (requested.isEmpty() && extra.isEmpty()) {
            return;
        }
        boolean marked = false;
        for (int x = -1; x <= 1; x++) {
            for (int y = -1; y <= 1; y++) {
                for (int z = -1; z <= 1; z++) {
                    long neighbor = SectionPos.offset(section, x, y, z);
                    if ((requested.contains(neighbor) || extra.contains(neighbor)) && dirty.add(neighbor)) {
                        marked = true;
                    }
                }
            }
        }
        if (marked) {
            cachedSnapshot = null;
        }
    }

    /** Current published snapshot version (increments only when snapshot contents change). */
    synchronized long version() {
        return version;
    }

    /** Collect dirty sections and return a self-contained, stable snapshot in signed-long section order. */
    synchronized Snapshot snapshot() {
        if (cachedSnapshot != null && dirty.isEmpty()) {
            return cachedSnapshot;
        }
        if (!dirty.isEmpty()) {
            Long2ObjectOpenHashMap<byte[]> replacements = new Long2ObjectOpenHashMap<>(dirty.size());
            ByteBuffer scratch = collectScratch;
            if (scratch == null) {
                scratch = ByteBuffer.allocateDirect(VulkanFlywheelLightData.SIZE).order(ByteOrder.nativeOrder());
                collectScratch = scratch;
            }
            LongIterator it = dirty.iterator();
            while (it.hasNext()) {
                long section = it.nextLong();
                scratch.clear().order(ByteOrder.nativeOrder());
                collect.accept(scratch, section);
                byte[] data = new byte[VulkanFlywheelLightData.SIZE];
                scratch.clear();
                scratch.get(data);
                replacements.put(section, data);
            }
            // Do not publish partial collection if a collector throws.
            boolean addedNewKey = false;
            var repIt = replacements.long2ObjectEntrySet().fastIterator();
            while (repIt.hasNext()) {
                var entry = repIt.next();
                long section = entry.getLongKey();
                byte[] payload = entry.getValue();
                if (sections.put(section, payload) == null) {
                    addedNewKey = true;
                } else if (!sectionKeysChanged && cachedUnmodifiableLut != null && cachedSectionPayloads != null) {
                    int idx = cachedUnmodifiableLut.get(section);
                    if (idx >= 0) {
                        cachedSectionPayloads[idx] = payload;
                    } else {
                        addedNewKey = true;
                    }
                }
            }
            if (addedNewKey) {
                sectionKeysChanged = true;
            }
            dirty.clear();
        }

        int count = sections.size();
        if (count == 0) {
            cachedSortedKeys = null;
            cachedSectionPayloads = null;
            cachedUnmodifiableLut = null;
            sectionKeysChanged = true;
            version++;
            cachedSnapshot = new Snapshot(version, EMPTY_BYTES, Long2IntMaps.EMPTY_MAP);
            return cachedSnapshot;
        }

        if (sectionKeysChanged || cachedSortedKeys == null || cachedSectionPayloads == null
                || cachedUnmodifiableLut == null || cachedSortedKeys.length != count) {
            long[] sortedKeys = new long[count];
            int keyIdx = 0;
            var keyIt = sections.long2ObjectEntrySet().fastIterator();
            while (keyIt.hasNext()) {
                sortedKeys[keyIdx++] = keyIt.next().getLongKey();
            }
            Arrays.sort(sortedKeys);

            Long2IntOpenHashMap primitiveLut = new Long2IntOpenHashMap(count);
            primitiveLut.defaultReturnValue(-1);
            byte[][] payloads = new byte[count][];
            for (int i = 0; i < count; i++) {
                long section = sortedKeys[i];
                primitiveLut.put(section, i);
                payloads[i] = sections.get(section);
            }
            cachedSortedKeys = sortedKeys;
            cachedSectionPayloads = payloads;
            cachedUnmodifiableLut = Long2IntMaps.unmodifiable(primitiveLut);
            sectionKeysChanged = false;
        }

        byte[] packed = new byte[Math.multiplyExact(count, VulkanFlywheelLightData.SIZE)];
        for (int i = 0; i < count; i++) {
            System.arraycopy(cachedSectionPayloads[i], 0, packed, i * VulkanFlywheelLightData.SIZE,
                    VulkanFlywheelLightData.SIZE);
        }
        version++;
        cachedSnapshot = new Snapshot(version, packed, cachedUnmodifiableLut);
        return cachedSnapshot;
    }

    static final class Snapshot {
        private final long version;
        private final byte[] packed;
        private final Long2IntMap lut;

        private Snapshot(long version, byte[] packed, Long2IntMap lut) {
            this.version = version;
            this.packed = packed;
            this.lut = lut;
        }

        /** Monotonic content version; identical across frames when light data has not changed. */
        long version() {
            return version;
        }

        /** Read-only heap bytes, in LUT index order; each call has independent position/limit. */
        ByteBuffer data() {
            return ByteBuffer.wrap(packed).asReadOnlyBuffer();
        }

        /** Direct read-only access to the immutable backing byte array for zero-copy VMA uploads. */
        byte[] packedBytes() {
            return packed;
        }

        /** Maps packed SectionPos to its zero-based payload index, not a byte offset. */
        Map<Long, Integer> lut() {
            return lut;
        }

        /** Unmodifiable primitive view of {@link #lut()} to avoid boxing during LUT construction. */
        Long2IntMap primitiveLut() {
            return lut;
        }
    }
}
