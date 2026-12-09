package net.vulkanmod.compat.sable.flywheel;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntMaps;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.Map;

/**
 * Builds Flywheel 3-level ({@code y -> x -> z}) and Sable 4-level
 * ({@code sceneId -> y -> x -> z}) dense light lookup tables.
 *
 * <p>Uses a two-pass sorted primitive representation (exact word count computed before writing) so
 * there is no {@code IntArrayList} growth or {@code toIntArray()} copy, and bounds each scene's
 * dense coordinate span to {@link #MAX_SECTION_RADIUS} around the active render origin (or cluster
 * median when no origin is available) so far-away sections (e.g. Sable sublevel plot coordinates)
 * can never explode {@code scene 0} into a multi-megabyte table.
 */
final class VulkanFlywheelLightLut {
    /**
     * Maximum section radius around the scene anchor included in a single dense LUT scene.
     * 64 sections = +/- 1,024 blocks, covering beyond vanilla/modded render distances while capping
     * each dense axis span to at most 129 entries.
     */
    static final int MAX_SECTION_RADIUS = 64;
    static final int MAX_UNFILTERED_SPAN = MAX_SECTION_RADIUS * 2;
    /** Sanity cap on the dense sceneId span in {@link #buildMultiScene}. */
    static final int MAX_SCENE_SPAN = 4096;

    private static final int Y_BIAS = 1 << 19;
    private static final int XZ_BIAS = 1 << 21;
    private static final long Y_MASK = 0xFFFFFL;
    private static final long XZ_MASK = 0x3FFFFFL;

    private VulkanFlywheelLightLut() {
    }

    static int[] build(Map<Long, Integer> sections) {
        return build(sections, false, null);
    }

    static int[] build(Map<Long, Integer> sections, boolean sceneIndexed) {
        return build(sections, sceneIndexed, null);
    }

    static int[] build(Map<Long, Integer> sections, boolean sceneIndexed, Vec3i renderOrigin) {
        if (sections == null || sections.isEmpty()) {
            return new int[2];
        }
        return prepare(toPrimitiveMap(sections), sceneIndexed, renderOrigin).toIntArray();
    }

    static int[] build(Long2IntMap sections, boolean sceneIndexed, Vec3i renderOrigin) {
        if (sections == null || sections.isEmpty()) {
            return new int[2];
        }
        return prepare(sections, sceneIndexed, renderOrigin).toIntArray();
    }

    /**
     * Builds the 4-level LUT ({@code sceneId -> y -> x -> z -> (sectionIndex + 1)}) expected by
     * Sable's overridden {@code flywheel:internal/light_lut.glsl}, populating scene {@code 0}.
     */
    static int[] buildSceneIndexed(Map<Long, Integer> sections) {
        return build(sections, true, null);
    }

    static int[] buildSceneIndexed(Map<Long, Integer> sections, Vec3i renderOrigin) {
        return build(sections, true, renderOrigin);
    }

    static int[] buildSceneIndexed(Long2IntMap sections, Vec3i renderOrigin) {
        return build(sections, true, renderOrigin);
    }

    /**
     * Builds a 4-level multi-scene LUT ({@code sceneId -> y -> x -> z -> (sectionIndex + 1)})
     * where each scene occupies its own bounded coordinate space. Scene {@code 0} anchors to
     * {@code scene0Origin} when provided; non-zero scenes (e.g. Sable sublevels) anchor to their
     * own cluster median so far-away plot coordinates never inflate scene {@code 0}.
     */
    static int[] buildMultiScene(Int2ObjectMap<? extends Long2IntMap> scenes, Vec3i scene0Origin) {
        if (scenes == null || scenes.isEmpty()) {
            return new int[2];
        }
        int nonEmpty = 0;
        int minScene = Integer.MAX_VALUE;
        int maxScene = Integer.MIN_VALUE;
        for (var entry : scenes.int2ObjectEntrySet()) {
            int sceneId = entry.getIntKey();
            Long2IntMap map = entry.getValue();
            if (sceneId < 0 || map == null || map.isEmpty()) {
                continue;
            }
            nonEmpty++;
            if (sceneId < minScene) minScene = sceneId;
            if (sceneId > maxScene) maxScene = sceneId;
        }
        if (nonEmpty == 0) {
            return new int[2];
        }

        boolean clampScenes = (long) maxScene - (long) minScene > MAX_SCENE_SPAN;
        int sceneLimitMin = clampScenes ? 0 : minScene;
        int sceneLimitMax = clampScenes ? MAX_SCENE_SPAN : maxScene;

        int[] sceneIds = new int[nonEmpty];
        PreparedLut[] trees = new PreparedLut[nonEmpty];
        int kept = 0;
        int actualMinScene = Integer.MAX_VALUE;
        int actualMaxScene = Integer.MIN_VALUE;
        for (var entry : scenes.int2ObjectEntrySet()) {
            int sceneId = entry.getIntKey();
            Long2IntMap map = entry.getValue();
            if (sceneId < sceneLimitMin || sceneId > sceneLimitMax || map == null || map.isEmpty()) {
                continue;
            }
            PreparedLut tree = prepare(map, false, sceneId == 0 ? scene0Origin : null);
            if (tree.count == 0) {
                continue;
            }
            sceneIds[kept] = sceneId;
            trees[kept] = tree;
            kept++;
            if (sceneId < actualMinScene) actualMinScene = sceneId;
            if (sceneId > actualMaxScene) actualMaxScene = sceneId;
        }
        if (kept == 0) {
            return new int[2];
        }

        // Sort kept scenes by ascending sceneId for deterministic layout.
        it.unimi.dsi.fastutil.Arrays.quickSort(0, kept,
                (a, b) -> Integer.compare(sceneIds[a], sceneIds[b]),
                (a, b) -> {
                    int tmpId = sceneIds[a];
                    sceneIds[a] = sceneIds[b];
                    sceneIds[b] = tmpId;
                    PreparedLut tmpTree = trees[a];
                    trees[a] = trees[b];
                    trees[b] = tmpTree;
                });

        int sceneSize = actualMaxScene - actualMinScene + 1;
        int totalWords = Math.addExact(2, sceneSize);
        for (int i = 0; i < kept; i++) {
            totalWords = Math.addExact(totalWords, trees[i].wordCount);
        }

        int[] out = new int[totalWords];
        out[0] = actualMinScene;
        out[1] = sceneSize;
        int cursor = 2 + sceneSize;
        for (int i = 0; i < kept; i++) {
            out[2 + (sceneIds[i] - actualMinScene)] = cursor;
            cursor = fillTreeToArray(trees[i].sortedKeys, trees[i].sortedValues, trees[i].count, out, cursor);
        }
        return out;
    }

    /**
     * Prepares an exact-sized, outlier-bounded LUT plan that can be written directly into an
     * {@code int[]} or into mapped VMA memory without intermediate {@code IntArrayList} growth.
     */
    static PreparedLut prepare(Long2IntMap sections, boolean sceneIndexed, Vec3i renderOrigin) {
        if (sections == null || sections.isEmpty()) {
            return PreparedLut.empty(sceneIndexed);
        }
        int total = sections.size();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;

        for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
            long pos = entry.getLongKey();
            int x = SectionPos.x(pos);
            int y = SectionPos.y(pos);
            int z = SectionPos.z(pos);
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
            if (z < minZ) minZ = z;
            if (z > maxZ) maxZ = z;
        }

        boolean needsFilter = (long) maxX - (long) minX > MAX_UNFILTERED_SPAN
                || (long) maxY - (long) minY > MAX_UNFILTERED_SPAN
                || (long) maxZ - (long) minZ > MAX_UNFILTERED_SPAN;

        long[] keys;
        int[] values;
        int count = 0;
        boolean hadOutliers = false;
        boolean anchoredToOrigin = false;
        boolean hasRequestedOrigin = renderOrigin != null;
        int reqOriginX = hasRequestedOrigin ? SectionPos.blockToSectionCoord(renderOrigin.getX()) : 0;
        int reqOriginY = hasRequestedOrigin ? SectionPos.blockToSectionCoord(renderOrigin.getY()) : 0;
        int reqOriginZ = hasRequestedOrigin ? SectionPos.blockToSectionCoord(renderOrigin.getZ()) : 0;
        int anchorX = 0, anchorY = 0, anchorZ = 0;
        int maxIncludedDist = 0;
        int minExcludedDist = Integer.MAX_VALUE;

        if (!needsFilter) {
            keys = new long[total];
            values = new int[total];
            for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
                long pos = entry.getLongKey();
                keys[count] = packYxzSortable(SectionPos.y(pos), SectionPos.x(pos), SectionPos.z(pos));
                values[count] = entry.getIntValue() + 1;
                count++;
            }
        } else {
            int nearOriginCount = 0;
            if (hasRequestedOrigin) {
                for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
                    long pos = entry.getLongKey();
                    if (chebyshevDist(SectionPos.x(pos), SectionPos.y(pos), SectionPos.z(pos),
                            reqOriginX, reqOriginY, reqOriginZ) <= MAX_SECTION_RADIUS) {
                        nearOriginCount++;
                    }
                }
            }

            if (hasRequestedOrigin && nearOriginCount > 0) {
                anchorX = reqOriginX;
                anchorY = reqOriginY;
                anchorZ = reqOriginZ;
                anchoredToOrigin = true;
            } else {
                int[] xs = new int[total];
                int[] ys = new int[total];
                int[] zs = new int[total];
                int idx = 0;
                for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
                    long pos = entry.getLongKey();
                    xs[idx] = SectionPos.x(pos);
                    ys[idx] = SectionPos.y(pos);
                    zs[idx] = SectionPos.z(pos);
                    idx++;
                }
                IntArrays.quickSort(xs, 0, idx);
                IntArrays.quickSort(ys, 0, idx);
                IntArrays.quickSort(zs, 0, idx);
                int mid = (idx - 1) >>> 1;
                anchorX = xs[mid];
                anchorY = ys[mid];
                anchorZ = zs[mid];

                // Ensure at least one section lies within radius of the median anchor (handles 3+ disjoint clusters).
                boolean anyNearMedian = false;
                long bestDist = Long.MAX_VALUE;
                int bestX = anchorX, bestY = anchorY, bestZ = anchorZ;
                for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
                    long pos = entry.getLongKey();
                    int sx = SectionPos.x(pos);
                    int sy = SectionPos.y(pos);
                    int sz = SectionPos.z(pos);
                    long d = chebyshevDist(sx, sy, sz, anchorX, anchorY, anchorZ);
                    if (d <= MAX_SECTION_RADIUS) {
                        anyNearMedian = true;
                        break;
                    }
                    if (d < bestDist) {
                        bestDist = d;
                        bestX = sx;
                        bestY = sy;
                        bestZ = sz;
                    }
                }
                if (!anyNearMedian) {
                    anchorX = bestX;
                    anchorY = bestY;
                    anchorZ = bestZ;
                }
            }

            int allocHint = anchoredToOrigin ? nearOriginCount : total;
            keys = new long[allocHint];
            values = new int[allocHint];
            for (Long2IntMap.Entry entry : Long2IntMaps.fastIterable(sections)) {
                long pos = entry.getLongKey();
                int sx = SectionPos.x(pos);
                int sy = SectionPos.y(pos);
                int sz = SectionPos.z(pos);
                long dist = chebyshevDist(sx, sy, sz, anchorX, anchorY, anchorZ);
                if (dist <= MAX_SECTION_RADIUS) {
                    if (count == keys.length) {
                        int nextLen = Math.max(count + 1, count * 2);
                        keys = Arrays.copyOf(keys, nextLen);
                        values = Arrays.copyOf(values, nextLen);
                    }
                    keys[count] = packYxzSortable(sy, sx, sz);
                    values[count] = entry.getIntValue() + 1;
                    count++;
                    if ((int) dist > maxIncludedDist) {
                        maxIncludedDist = (int) dist;
                    }
                } else {
                    hadOutliers = true;
                    int clampedDist = dist > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dist;
                    if (clampedDist < minExcludedDist) {
                        minExcludedDist = clampedDist;
                    }
                }
            }
        }

        if (count == 0) {
            return PreparedLut.empty(sceneIndexed);
        }

        sortByKey(keys, values, count);
        int treeWords = computeTreeWords(keys, count);
        int wordCount = sceneIndexed ? Math.addExact(3, treeWords) : treeWords;
        return new PreparedLut(wordCount, sceneIndexed, keys, values, count, hadOutliers,
                anchoredToOrigin, hasRequestedOrigin, reqOriginX, reqOriginY, reqOriginZ,
                anchorX, anchorY, anchorZ, maxIncludedDist, minExcludedDist);
    }

    private static Long2IntMap toPrimitiveMap(Map<Long, Integer> sections) {
        if (sections instanceof Long2IntMap primitive) {
            return primitive;
        }
        Long2IntOpenHashMap copy = new Long2IntOpenHashMap(sections.size());
        for (Map.Entry<Long, Integer> entry : sections.entrySet()) {
            copy.put(entry.getKey().longValue(), entry.getValue().intValue());
        }
        return copy;
    }

    private static void sortByKey(long[] keys, int[] values, int count) {
        if (count <= 1) {
            return;
        }
        it.unimi.dsi.fastutil.Arrays.quickSort(0, count,
                (a, b) -> Long.compare(keys[a], keys[b]),
                (a, b) -> {
                    long tmpKey = keys[a];
                    keys[a] = keys[b];
                    keys[b] = tmpKey;
                    int tmpVal = values[a];
                    values[a] = values[b];
                    values[b] = tmpVal;
                });
    }

    private static int computeTreeWords(long[] sortedKeys, int count) {
        int minY = decodeY(sortedKeys[0]);
        int maxY = decodeY(sortedKeys[count - 1]);
        int words = Math.addExact(2, maxY - minY + 1);

        int yStart = 0;
        while (yStart < count) {
            int y = decodeY(sortedKeys[yStart]);
            int yEnd = yStart + 1;
            while (yEnd < count && decodeY(sortedKeys[yEnd]) == y) {
                yEnd++;
            }
            int minX = decodeX(sortedKeys[yStart]);
            int maxX = decodeX(sortedKeys[yEnd - 1]);
            words = Math.addExact(words, 2 + (maxX - minX + 1));

            int xStart = yStart;
            while (xStart < yEnd) {
                int x = decodeX(sortedKeys[xStart]);
                int xEnd = xStart + 1;
                while (xEnd < yEnd && decodeX(sortedKeys[xEnd]) == x) {
                    xEnd++;
                }
                int minZ = decodeZ(sortedKeys[xStart]);
                int maxZ = decodeZ(sortedKeys[xEnd - 1]);
                words = Math.addExact(words, 2 + (maxZ - minZ + 1));
                xStart = xEnd;
            }
            yStart = yEnd;
        }
        return words;
    }

    private static int fillTreeToArray(long[] sortedKeys, int[] sortedValues, int count, int[] out, int cursor) {
        int minY = decodeY(sortedKeys[0]);
        int maxY = decodeY(sortedKeys[count - 1]);
        int ySize = maxY - minY + 1;
        out[cursor] = minY;
        out[cursor + 1] = ySize;
        int yTableStart = cursor + 2;
        cursor = yTableStart + ySize;

        int yStart = 0;
        while (yStart < count) {
            int y = decodeY(sortedKeys[yStart]);
            int yEnd = yStart + 1;
            while (yEnd < count && decodeY(sortedKeys[yEnd]) == y) {
                yEnd++;
            }
            out[yTableStart + (y - minY)] = cursor;

            int minX = decodeX(sortedKeys[yStart]);
            int maxX = decodeX(sortedKeys[yEnd - 1]);
            int xSize = maxX - minX + 1;
            out[cursor] = minX;
            out[cursor + 1] = xSize;
            int xTableStart = cursor + 2;
            cursor = xTableStart + xSize;

            int xStart = yStart;
            while (xStart < yEnd) {
                int x = decodeX(sortedKeys[xStart]);
                int xEnd = xStart + 1;
                while (xEnd < yEnd && decodeX(sortedKeys[xEnd]) == x) {
                    xEnd++;
                }
                out[xTableStart + (x - minX)] = cursor;

                int minZ = decodeZ(sortedKeys[xStart]);
                int maxZ = decodeZ(sortedKeys[xEnd - 1]);
                int zSize = maxZ - minZ + 1;
                out[cursor] = minZ;
                out[cursor + 1] = zSize;
                int zTableStart = cursor + 2;
                cursor = zTableStart + zSize;

                for (int k = xStart; k < xEnd; k++) {
                    out[zTableStart + (decodeZ(sortedKeys[k]) - minZ)] = sortedValues[k];
                }
                xStart = xEnd;
            }
            yStart = yEnd;
        }
        return cursor;
    }

    private static int fillTreeToAddress(long[] sortedKeys, int[] sortedValues, int count, long dstAddress, int cursor) {
        int minY = decodeY(sortedKeys[0]);
        int maxY = decodeY(sortedKeys[count - 1]);
        int ySize = maxY - minY + 1;
        putWord(dstAddress, cursor, minY);
        putWord(dstAddress, cursor + 1, ySize);
        int yTableStart = cursor + 2;
        cursor = yTableStart + ySize;

        int yStart = 0;
        while (yStart < count) {
            int y = decodeY(sortedKeys[yStart]);
            int yEnd = yStart + 1;
            while (yEnd < count && decodeY(sortedKeys[yEnd]) == y) {
                yEnd++;
            }
            putWord(dstAddress, yTableStart + (y - minY), cursor);

            int minX = decodeX(sortedKeys[yStart]);
            int maxX = decodeX(sortedKeys[yEnd - 1]);
            int xSize = maxX - minX + 1;
            putWord(dstAddress, cursor, minX);
            putWord(dstAddress, cursor + 1, xSize);
            int xTableStart = cursor + 2;
            cursor = xTableStart + xSize;

            int xStart = yStart;
            while (xStart < yEnd) {
                int x = decodeX(sortedKeys[xStart]);
                int xEnd = xStart + 1;
                while (xEnd < yEnd && decodeX(sortedKeys[xEnd]) == x) {
                    xEnd++;
                }
                putWord(dstAddress, xTableStart + (x - minX), cursor);

                int minZ = decodeZ(sortedKeys[xStart]);
                int maxZ = decodeZ(sortedKeys[xEnd - 1]);
                int zSize = maxZ - minZ + 1;
                putWord(dstAddress, cursor, minZ);
                putWord(dstAddress, cursor + 1, zSize);
                int zTableStart = cursor + 2;
                cursor = zTableStart + zSize;

                for (int k = xStart; k < xEnd; k++) {
                    putWord(dstAddress, zTableStart + (decodeZ(sortedKeys[k]) - minZ), sortedValues[k]);
                }
                xStart = xEnd;
            }
            yStart = yEnd;
        }
        return cursor;
    }

    private static void putWord(long dstAddress, int wordIndex, int value) {
        MemoryUtil.memPutInt(dstAddress + ((long) wordIndex << 2), value);
    }

    private static long packYxzSortable(int y, int x, int z) {
        long uy = ((long) y + Y_BIAS) & Y_MASK;
        long ux = ((long) x + XZ_BIAS) & XZ_MASK;
        long uz = ((long) z + XZ_BIAS) & XZ_MASK;
        return ((uy << 44) | (ux << 22) | uz) ^ Long.MIN_VALUE;
    }

    private static int decodeY(long key) {
        return (int) ((key ^ Long.MIN_VALUE) >>> 44) - Y_BIAS;
    }

    private static int decodeX(long key) {
        return (int) (((key ^ Long.MIN_VALUE) >>> 22) & XZ_MASK) - XZ_BIAS;
    }

    private static int decodeZ(long key) {
        return (int) ((key ^ Long.MIN_VALUE) & XZ_MASK) - XZ_BIAS;
    }

    private static long chebyshevDist(int x, int y, int z, int ax, int ay, int az) {
        long dx = Math.abs((long) x - ax);
        long dy = Math.abs((long) y - ay);
        long dz = Math.abs((long) z - az);
        return Math.max(dx, Math.max(dy, dz));
    }

    static final class PreparedLut {
        private static final PreparedLut EMPTY_PLAIN = new PreparedLut(
                2, false, new long[0], new int[0], 0, false, false, false, 0, 0, 0, 0, 0, 0, 0, Integer.MAX_VALUE);
        private static final PreparedLut EMPTY_SCENE = new PreparedLut(
                2, true, new long[0], new int[0], 0, false, false, false, 0, 0, 0, 0, 0, 0, 0, Integer.MAX_VALUE);

        final int wordCount;
        final boolean sceneIndexed;
        final long[] sortedKeys;
        final int[] sortedValues;
        final int count;
        final boolean hadOutliers;
        final boolean anchoredToOrigin;
        final boolean hasRequestedOrigin;
        final int reqOriginX;
        final int reqOriginY;
        final int reqOriginZ;
        final int anchorX;
        final int anchorY;
        final int anchorZ;
        final int maxIncludedDist;
        final int minExcludedDist;

        private PreparedLut(int wordCount, boolean sceneIndexed, long[] sortedKeys, int[] sortedValues, int count,
                            boolean hadOutliers, boolean anchoredToOrigin, boolean hasRequestedOrigin,
                            int reqOriginX, int reqOriginY, int reqOriginZ,
                            int anchorX, int anchorY, int anchorZ, int maxIncludedDist, int minExcludedDist) {
            this.wordCount = wordCount;
            this.sceneIndexed = sceneIndexed;
            this.sortedKeys = sortedKeys;
            this.sortedValues = sortedValues;
            this.count = count;
            this.hadOutliers = hadOutliers;
            this.anchoredToOrigin = anchoredToOrigin;
            this.hasRequestedOrigin = hasRequestedOrigin;
            this.reqOriginX = reqOriginX;
            this.reqOriginY = reqOriginY;
            this.reqOriginZ = reqOriginZ;
            this.anchorX = anchorX;
            this.anchorY = anchorY;
            this.anchorZ = anchorZ;
            this.maxIncludedDist = maxIncludedDist;
            this.minExcludedDist = minExcludedDist;
        }

        static PreparedLut empty(boolean sceneIndexed) {
            return sceneIndexed ? EMPTY_SCENE : EMPTY_PLAIN;
        }

        int wordCount() {
            return wordCount;
        }

        int byteSize() {
            return Math.multiplyExact(wordCount, Integer.BYTES);
        }

        int includedCount() {
            return count;
        }

        boolean hadOutliers() {
            return hadOutliers;
        }

        /**
         * Returns {@code true} when moving to {@code renderOrigin} is mathematically guaranteed not
         * to change which sections are included or excluded by outlier filtering.
         */
        boolean isValidForOrigin(Vec3i renderOrigin) {
            if (!hadOutliers) {
                return true;
            }
            if (renderOrigin == null) {
                return !hasRequestedOrigin;
            }
            int ox = SectionPos.blockToSectionCoord(renderOrigin.getX());
            int oy = SectionPos.blockToSectionCoord(renderOrigin.getY());
            int oz = SectionPos.blockToSectionCoord(renderOrigin.getZ());
            if (!anchoredToOrigin) {
                return hasRequestedOrigin && ox == reqOriginX && oy == reqOriginY && oz == reqOriginZ;
            }
            long move = chebyshevDist(ox, oy, oz, anchorX, anchorY, anchorZ);
            return (long) maxIncludedDist + move <= MAX_SECTION_RADIUS
                    && (long) minExcludedDist - move > MAX_SECTION_RADIUS;
        }

        int[] toIntArray() {
            int[] out = new int[wordCount];
            if (count == 0) {
                return out;
            }
            int cursor = 0;
            if (sceneIndexed) {
                // Level 0 (scene): start=0, size=1, ptr[0]=3 (start of Y level)
                out[0] = 0;
                out[1] = 1;
                out[2] = 3;
                cursor = 3;
            }
            fillTreeToArray(sortedKeys, sortedValues, count, out, cursor);
            return out;
        }

        void writeToAddress(long dstAddress) {
            MemoryUtil.memSet(dstAddress, 0, (long) wordCount * Integer.BYTES);
            if (count == 0) {
                return;
            }
            int cursor = 0;
            if (sceneIndexed) {
                putWord(dstAddress, 0, 0);
                putWord(dstAddress, 1, 1);
                putWord(dstAddress, 2, 3);
                cursor = 3;
            }
            fillTreeToAddress(sortedKeys, sortedValues, count, dstAddress, cursor);
        }
    }
}
