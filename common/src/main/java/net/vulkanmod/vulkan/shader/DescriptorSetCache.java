package net.vulkanmod.vulkan.shader;

import java.util.Arrays;

/**
 * Per-frame descriptor set reuse cache for {@link Pipeline.DescriptorSets}.
 * Tracks descriptor bindings already written to allocated slots in the current frame's pool
 * so repeated binds of the same (UBO handles, image views/samplers/layouts, storage buffers)
 * reuse the existing VkDescriptorSet handle instead of calling vkUpdateDescriptorSets again.
 */
public final class DescriptorSetCache {
    private final int ubCount;
    private final int imgCount;
    private final int storageCount;

    private int capacity;
    private int allocatedCount;
    private int currentIdx = -1;
    private long boundEpoch;

    private final long[] boundUBs;
    private final long[] boundViews;
    private final long[] boundSamplers;
    private final int[] boundLayouts;
    private final long[] boundStorageIds;
    private final int[] boundStorageSizes;

    private long[] cachedUBs;
    private long[] cachedViews;
    private long[] cachedSamplers;
    private int[] cachedLayouts;
    private long[] cachedStorageIds;
    private int[] cachedStorageSizes;

    private int[] table;
    private int tableMask;
    private int[] touchedBuckets;

    public DescriptorSetCache(int initialCapacity, int ubCount, int imgCount, int storageCount) {
        if (initialCapacity <= 0) {
            throw new IllegalArgumentException("Initial descriptor cache capacity must be positive: " + initialCapacity);
        }
        this.ubCount = ubCount;
        this.imgCount = imgCount;
        this.storageCount = storageCount;

        this.boundUBs = ubCount > 0 ? new long[ubCount] : null;
        this.boundViews = imgCount > 0 ? new long[imgCount] : null;
        this.boundSamplers = imgCount > 0 ? new long[imgCount] : null;
        this.boundLayouts = imgCount > 0 ? new int[imgCount] : null;
        this.boundStorageIds = storageCount > 0 ? new long[storageCount] : null;
        this.boundStorageSizes = storageCount > 0 ? new int[storageCount] : null;

        initPoolStorage(initialCapacity);
    }

    private void initPoolStorage(int newCapacity) {
        this.capacity = newCapacity;
        this.allocatedCount = 0;
        this.currentIdx = -1;

        int tableSize = nextPowerOfTwo(Math.max(16, newCapacity * 2));
        this.table = new int[tableSize];
        Arrays.fill(this.table, -1);
        this.tableMask = tableSize - 1;
        this.touchedBuckets = new int[newCapacity];

        this.cachedUBs = ubCount > 0 ? new long[newCapacity * ubCount] : null;
        this.cachedViews = imgCount > 0 ? new long[newCapacity * imgCount] : null;
        this.cachedSamplers = imgCount > 0 ? new long[newCapacity * imgCount] : null;
        this.cachedLayouts = imgCount > 0 ? new int[newCapacity * imgCount] : null;
        this.cachedStorageIds = storageCount > 0 ? new long[newCapacity * storageCount] : null;
        this.cachedStorageSizes = storageCount > 0 ? new int[newCapacity * storageCount] : null;
    }

    private static int nextPowerOfTwo(int value) {
        int n = Integer.highestOneBit(Math.max(1, value - 1)) << 1;
        return Math.max(16, n);
    }

    public int currentIdx() {
        return this.currentIdx;
    }

    public int allocatedCount() {
        return this.allocatedCount;
    }

    public boolean needsGrow() {
        return this.allocatedCount >= this.capacity;
    }

    public int peekNextIndex() {
        return this.allocatedCount;
    }

    public long boundEpoch() {
        return this.boundEpoch;
    }

    public boolean syncEpoch(long epoch) {
        if (this.boundEpoch == epoch) {
            return false;
        }
        resetFrame();
        this.boundEpoch = epoch;
        return true;
    }

    public void onPoolGrown(int newCapacity) {
        initPoolStorage(newCapacity);
    }

    public void resetFrame() {
        this.currentIdx = -1;
        this.boundEpoch = 0L;
        int count = this.allocatedCount;
        if (count > 0) {
            int[] t = this.table;
            int[] touched = this.touchedBuckets;
            for (int i = 0; i < count; i++) {
                t[touched[i]] = -1;
            }
            this.allocatedCount = 0;
        }
    }

    public boolean matchesCurrent(long[] pendingUBs, long[] pendingViews, long[] pendingSamplers, int[] pendingLayouts,
                           long[] pendingStorageIds, int[] pendingStorageSizes) {
        if (this.currentIdx < 0) {
            return false;
        }
        for (int i = 0; i < storageCount; i++) {
            if (boundStorageIds[i] != pendingStorageIds[i] || boundStorageSizes[i] != pendingStorageSizes[i]) {
                return false;
            }
        }
        for (int i = 0; i < imgCount; i++) {
            if (boundViews[i] != pendingViews[i]
                    || boundSamplers[i] != pendingSamplers[i]
                    || boundLayouts[i] != pendingLayouts[i]) {
                return false;
            }
        }
        for (int i = 0; i < ubCount; i++) {
            if (boundUBs[i] != pendingUBs[i]) {
                return false;
            }
        }
        return true;
    }

    public int findReusable(long[] pendingUBs, long[] pendingViews, long[] pendingSamplers, int[] pendingLayouts,
                     long[] pendingStorageIds, int[] pendingStorageSizes) {
        if (this.allocatedCount == 0) {
            return -1;
        }
        int slot = computeHash(pendingUBs, pendingViews, pendingSamplers, pendingLayouts,
                pendingStorageIds, pendingStorageSizes) & tableMask;
        int[] t = this.table;
        int entry;
        while ((entry = t[slot]) != -1) {
            if (entryMatches(entry, pendingUBs, pendingViews, pendingSamplers, pendingLayouts,
                    pendingStorageIds, pendingStorageSizes)) {
                copyToBound(pendingUBs, pendingViews, pendingSamplers, pendingLayouts,
                        pendingStorageIds, pendingStorageSizes);
                this.currentIdx = entry;
                return entry;
            }
            slot = (slot + 1) & tableMask;
        }
        return -1;
    }

    public int recordNew(long[] pendingUBs, long[] pendingViews, long[] pendingSamplers, int[] pendingLayouts,
                  long[] pendingStorageIds, int[] pendingStorageSizes) {
        int idx = this.allocatedCount;
        if (idx >= this.capacity) {
            throw new IllegalStateException("DescriptorSetCache capacity exceeded before pool growth");
        }
        int slot = computeHash(pendingUBs, pendingViews, pendingSamplers, pendingLayouts,
                pendingStorageIds, pendingStorageSizes) & tableMask;
        int[] t = this.table;
        while (t[slot] != -1) {
            slot = (slot + 1) & tableMask;
        }
        t[slot] = idx;
        this.touchedBuckets[idx] = slot;
        this.allocatedCount = idx + 1;
        this.currentIdx = idx;

        copyToBound(pendingUBs, pendingViews, pendingSamplers, pendingLayouts,
                pendingStorageIds, pendingStorageSizes);
        if (ubCount > 0) {
            System.arraycopy(pendingUBs, 0, cachedUBs, idx * ubCount, ubCount);
        }
        if (imgCount > 0) {
            int base = idx * imgCount;
            System.arraycopy(pendingViews, 0, cachedViews, base, imgCount);
            System.arraycopy(pendingSamplers, 0, cachedSamplers, base, imgCount);
            System.arraycopy(pendingLayouts, 0, cachedLayouts, base, imgCount);
        }
        if (storageCount > 0) {
            int base = idx * storageCount;
            System.arraycopy(pendingStorageIds, 0, cachedStorageIds, base, storageCount);
            System.arraycopy(pendingStorageSizes, 0, cachedStorageSizes, base, storageCount);
        }
        return idx;
    }

    private void copyToBound(long[] pendingUBs, long[] pendingViews, long[] pendingSamplers, int[] pendingLayouts,
                             long[] pendingStorageIds, int[] pendingStorageSizes) {
        if (ubCount > 0) {
            System.arraycopy(pendingUBs, 0, boundUBs, 0, ubCount);
        }
        if (imgCount > 0) {
            System.arraycopy(pendingViews, 0, boundViews, 0, imgCount);
            System.arraycopy(pendingSamplers, 0, boundSamplers, 0, imgCount);
            System.arraycopy(pendingLayouts, 0, boundLayouts, 0, imgCount);
        }
        if (storageCount > 0) {
            System.arraycopy(pendingStorageIds, 0, boundStorageIds, 0, storageCount);
            System.arraycopy(pendingStorageSizes, 0, boundStorageSizes, 0, storageCount);
        }
    }

    private boolean entryMatches(int entry, long[] pendingUBs, long[] pendingViews, long[] pendingSamplers,
                                 int[] pendingLayouts, long[] pendingStorageIds, int[] pendingStorageSizes) {
        if (storageCount > 0) {
            int base = entry * storageCount;
            for (int i = 0; i < storageCount; i++) {
                if (cachedStorageIds[base + i] != pendingStorageIds[i]
                        || cachedStorageSizes[base + i] != pendingStorageSizes[i]) {
                    return false;
                }
            }
        }
        if (imgCount > 0) {
            int base = entry * imgCount;
            for (int i = 0; i < imgCount; i++) {
                if (cachedViews[base + i] != pendingViews[i]
                        || cachedSamplers[base + i] != pendingSamplers[i]
                        || cachedLayouts[base + i] != pendingLayouts[i]) {
                    return false;
                }
            }
        }
        if (ubCount > 0) {
            int base = entry * ubCount;
            for (int i = 0; i < ubCount; i++) {
                if (cachedUBs[base + i] != pendingUBs[i]) {
                    return false;
                }
            }
        }
        return true;
    }

    private int computeHash(long[] pendingUBs, long[] pendingViews, long[] pendingSamplers, int[] pendingLayouts,
                            long[] pendingStorageIds, int[] pendingStorageSizes) {
        long h = 0x9E3779B97F4A7C15L;
        for (int i = 0; i < ubCount; i++) {
            h = mix64(h ^ pendingUBs[i]);
        }
        for (int i = 0; i < imgCount; i++) {
            h = mix64(h ^ pendingViews[i]);
            h = mix64(h ^ pendingSamplers[i] ^ ((long) pendingLayouts[i] << 32));
        }
        for (int i = 0; i < storageCount; i++) {
            h = mix64(h ^ pendingStorageIds[i] ^ ((long) pendingStorageSizes[i] << 32));
        }
        return (int) (h ^ (h >>> 32));
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
