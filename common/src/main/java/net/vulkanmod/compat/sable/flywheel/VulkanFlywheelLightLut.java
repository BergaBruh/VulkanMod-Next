package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.backend.engine.LightLut;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.core.SectionPos;

import java.util.Map;

final class VulkanFlywheelLightLut {
    static int[] build(Map<Long, Integer> sections) {
        return build(sections, false);
    }

    static int[] build(Map<Long, Integer> sections, boolean sceneIndexed) {
        if (sections.isEmpty()) {
            return new int[2];
        }
        if (!sceneIndexed) {
            var lut = new LightLut();
            sections.forEach(lut::add);
            int[] words = lut.flatten().toIntArray();
            return words.length < 2 ? new int[2] : words;
        }
        return buildSceneIndexed(sections);
    }

    /**
     * Builds the 4-level LUT ({@code sceneId -> y -> x -> z -> (sectionIndex + 1)}) expected by
     * Sable's overridden {@code flywheel:internal/light_lut.glsl}, populating scene {@code 0}.
     */
    static int[] buildSceneIndexed(Map<Long, Integer> sections) {
        if (sections.isEmpty()) {
            return new int[2];
        }
        Int2ObjectMap<Int2ObjectMap<Int2IntMap>> byY = new Int2ObjectOpenHashMap<>();
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (var entry : sections.entrySet()) {
            long pos = entry.getKey();
            int x = SectionPos.x(pos);
            int y = SectionPos.y(pos);
            int z = SectionPos.z(pos);
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
            byY.computeIfAbsent(y, ignored -> new Int2ObjectOpenHashMap<>())
                    .computeIfAbsent(x, ignored -> new Int2IntOpenHashMap())
                    .put(z, entry.getValue() + 1);
        }

        IntArrayList out = new IntArrayList();
        // Level 0 (scene): start=0, size=1, ptr[0]=3 (start of Y level)
        out.add(0);
        out.add(1);
        out.add(3);

        // Level 1 (Y)
        int ySize = maxY - minY + 1;
        out.add(minY);
        out.add(ySize);
        int yTableStart = out.size();
        for (int i = 0; i < ySize; i++) out.add(0);

        for (var yEntry : byY.int2ObjectEntrySet()) {
            int y = yEntry.getIntKey();
            Int2ObjectMap<Int2IntMap> byX = yEntry.getValue();
            int minX = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            for (int x : byX.keySet()) {
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
            }
            out.set(yTableStart + (y - minY), out.size());

            // Level 2 (X)
            int xSize = maxX - minX + 1;
            out.add(minX);
            out.add(xSize);
            int xTableStart = out.size();
            for (int i = 0; i < xSize; i++) out.add(0);

            for (var xEntry : byX.int2ObjectEntrySet()) {
                int x = xEntry.getIntKey();
                Int2IntMap byZ = xEntry.getValue();
                int minZ = Integer.MAX_VALUE;
                int maxZ = Integer.MIN_VALUE;
                for (int z : byZ.keySet()) {
                    if (z < minZ) minZ = z;
                    if (z > maxZ) maxZ = z;
                }
                out.set(xTableStart + (x - minX), out.size());

                // Level 3 (Z)
                int zSize = maxZ - minZ + 1;
                out.add(minZ);
                out.add(zSize);
                int zTableStart = out.size();
                for (int i = 0; i < zSize; i++) out.add(0);

                for (var zEntry : byZ.int2IntEntrySet()) {
                    out.set(zTableStart + (zEntry.getIntKey() - minZ), zEntry.getIntValue());
                }
            }
        }
        return out.toIntArray();
    }
}
