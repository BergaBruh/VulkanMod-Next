package net.vulkanmod.render.model.quad;

import net.vulkanmod.render.optimization.WeakInterner;

import java.util.Arrays;

public class BakedQuadDeduplicator {

    private static final WeakInterner<int[]> VERTICES_CACHE = new WeakInterner<>(Arrays::hashCode, Arrays::equals);

    public static int[] deduplicateVertices(int[] vertices) {
        return VERTICES_CACHE.intern(vertices);
    }

    public static int expungeStaleEntries() {
        return VERTICES_CACHE.expungeStaleEntries();
    }

    public static int cachedCount() {
        return VERTICES_CACHE.size();
    }

    public static void clear() {
        VERTICES_CACHE.clear();
    }
}
