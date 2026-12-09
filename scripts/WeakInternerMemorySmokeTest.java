package net.vulkanmod.render.optimization;

import net.vulkanmod.mixin.MixinPlugin;
import net.vulkanmod.render.model.quad.BakedQuadDeduplicator;

import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class WeakInternerMemorySmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        testBakedQuadDeduplicatorCanonicalizesLiveArrays();
        testBakedQuadDeduplicatorReleasesUnreferencedArrays();
        testWeakInternerExpungesMapsAndSets();
        testWeakInternerHandlesHashCollisionsAndSurvivingBucketEntries();
        testWeakInternerConcurrentInterning();
        testMixinPluginSkipsStateHolderMixinWhenFerriteCorePresent();
        System.out.println("WeakInternerMemorySmokeTest passed (" + checks + " checks)");
    }

    private static void testBakedQuadDeduplicatorCanonicalizesLiveArrays() {
        BakedQuadDeduplicator.clear();
        check(BakedQuadDeduplicator.deduplicateVertices(null) == null, "null vertices stays null");

        int[] first = new int[] { 101, 202, 303, 404, 505, 606, 707, 808 };
        int[] second = first.clone();
        int[] different = new int[] { 101, 202, 303, 404, 505, 606, 707, 999 };

        int[] canonicalFirst = BakedQuadDeduplicator.deduplicateVertices(first);
        int[] canonicalSecond = BakedQuadDeduplicator.deduplicateVertices(second);
        int[] canonicalDifferent = BakedQuadDeduplicator.deduplicateVertices(different);

        check(canonicalFirst == canonicalSecond, "equal live vertex arrays deduplicate to same instance");
        check(canonicalFirst != canonicalDifferent, "distinct vertex arrays remain distinct");
        check(BakedQuadDeduplicator.cachedCount() == 2, "two live distinct vertex arrays cached");

        // Keep strong references alive past cachedCount check.
        check(canonicalFirst[0] == 101 && canonicalDifferent[7] == 999, "live arrays remain intact");
    }

    private static void testBakedQuadDeduplicatorReleasesUnreferencedArrays() {
        BakedQuadDeduplicator.clear();
        List<WeakReference<int[]>> refs = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            int[] ephemeral = new int[] { 0x51A7_0000 + i, i * 31, i * 17, 1, 2, 3, 4, 5 };
            int[] interned = BakedQuadDeduplicator.deduplicateVertices(ephemeral);
            refs.add(new WeakReference<>(interned));
        }

        int cleared = awaitWeakClears(refs);
        check(cleared == refs.size(),
                "unreferenced deduplicated quad vertex arrays must be GC-reclaimable (cleared "
                        + cleared + "/" + refs.size() + ")");

        boolean drained = awaitCondition(() -> BakedQuadDeduplicator.cachedCount() == 0);
        check(drained, "BakedQuadDeduplicator expunges reclaimed entries from its map (remaining="
                + BakedQuadDeduplicator.cachedCount() + ")");
    }

    private static void testWeakInternerExpungesMapsAndSets() {
        WeakInterner<Set<String>> setInterner = new WeakInterner<>();
        Set<String> liveSetA = new HashSet<>(List.of("minecraft:logs", "c:storage_blocks"));
        Set<String> liveSetB = new HashSet<>(List.of("minecraft:logs", "c:storage_blocks"));
        Set<String> canonicalSetA = setInterner.intern(liveSetA);
        Set<String> canonicalSetB = setInterner.intern(liveSetB);
        check(canonicalSetA == canonicalSetB, "equal live tag sets deduplicate to same instance");

        List<WeakReference<Set<String>>> ephemeralSets = new ArrayList<>();
        for (int i = 0; i < 48; i++) {
            Set<String> transientSet = Set.of("server_session_" + i, "tag_" + (i * 7));
            ephemeralSets.add(new WeakReference<>(setInterner.intern(transientSet)));
        }

        check(awaitWeakClears(ephemeralSets) == ephemeralSets.size(),
                "ephemeral tag sets are reclaimed by GC");
        check(awaitCondition(() -> setInterner.size() == 1),
                "only the live tag set remains in WeakInterner (remaining=" + setInterner.size() + ")");
        check(canonicalSetA.contains("minecraft:logs"), "live tag set remains reachable");

        WeakInterner<Map<String, Integer>> mapInterner = new WeakInterner<>();
        List<WeakReference<Map<String, Integer>>> ephemeralMaps = new ArrayList<>();
        for (int i = 0; i < 48; i++) {
            Map<String, Integer> map = new HashMap<>();
            map.put("facing", i);
            ephemeralMaps.add(new WeakReference<>(mapInterner.intern(map)));
        }

        check(awaitWeakClears(ephemeralMaps) == ephemeralMaps.size(),
                "ephemeral state value maps are reclaimed by GC");
        check(awaitCondition(() -> mapInterner.size() == 0),
                "WeakInterner expunges reclaimed state maps (remaining=" + mapInterner.size() + ")");
    }

    private static void testWeakInternerHandlesHashCollisionsAndSurvivingBucketEntries() {
        // Constant hash forces every entry into the same ConcurrentHashMap bucket.
        WeakInterner<String> colliding = new WeakInterner<>(s -> 42, Objects::equals);

        String survivor = colliding.intern(new String("survivor_key"));
        List<WeakReference<String>> deadRefs = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String temp = new String("transient_collision_" + i);
            deadRefs.add(new WeakReference<>(colliding.intern(temp)));
        }

        check(awaitWeakClears(deadRefs) == deadRefs.size(),
                "colliding transient entries are reclaimed");
        check(awaitCondition(() -> colliding.size() == 1),
                "expunging dead colliding entries preserves the live entry in the same bucket (size="
                        + colliding.size() + ")");

        String survivorAgain = colliding.intern(new String("survivor_key"));
        check(survivorAgain == survivor,
                "live entry in colliding bucket still resolves to same canonical instance");

        // Re-interning an equal value after previous copy died must insert cleanly.
        String reborn = colliding.intern(new String("transient_collision_0"));
        String rebornAgain = colliding.intern(new String("transient_collision_0"));
        check(reborn == rebornAgain && colliding.size() == 2,
                "re-interning after GC eviction succeeds cleanly");
    }

    private static void testWeakInternerConcurrentInterning() throws Exception {
        WeakInterner<int[]> interner = new WeakInterner<>(java.util.Arrays::hashCode, java.util.Arrays::equals);
        int threads = 8;
        int sharedKeys = 32;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<int[][]>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int threadId = t;
                tasks.add(() -> {
                    int[][] results = new int[sharedKeys][];
                    for (int round = 0; round < 64; round++) {
                        int[] ephemeral = new int[] { 0x7000_0000 + threadId * 1000 + round, round };
                        interner.intern(ephemeral);
                    }
                    for (int k = 0; k < sharedKeys; k++) {
                        results[k] = interner.intern(new int[] { k, k * 13, k * 29 });
                    }
                    return results;
                });
            }

            List<Future<int[][]>> futures = pool.invokeAll(tasks);
            int[][] baseline = futures.get(0).get();
            for (int t = 1; t < threads; t++) {
                int[][] current = futures.get(t).get();
                for (int k = 0; k < sharedKeys; k++) {
                    check(current[k] == baseline[k],
                            "concurrent interners converge on identical canonical array for key " + k);
                }
            }
            check(awaitCondition(() -> interner.size() == sharedKeys),
                    "ephemeral concurrent entries expunged leaving only shared keys (size=" + interner.size() + ")");
            check(baseline[0][0] == 0, "keep baseline strongly reachable");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testMixinPluginSkipsStateHolderMixinWhenFerriteCorePresent() throws Exception {
        MixinPlugin plugin = new MixinPlugin();
        String stateHolderTarget = "net.minecraft.world.level.block.state.StateHolder";
        String stateHolderMixin = "net.vulkanmod.mixin.optimization.StateHolderMixin";
        String builderTarget = "net.minecraft.client.resources.model.SimpleBakedModel$Builder";
        String builderMixin = "net.vulkanmod.mixin.optimization.SimpleBakedModelBuilderMixin";
        String holderRefTarget = "net.minecraft.core.Holder$Reference";
        String holderRefMixin = "net.vulkanmod.mixin.optimization.HolderReferenceMixin";

        Path tempRoot = Files.createTempDirectory("vulkanmod-ferritecore-probe");
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        try {
            Path fakeFastMap = tempRoot.resolve("malte0811/ferritecore/fastmap/FastMap.class");
            Files.createDirectories(fakeFastMap.getParent());
            Files.write(fakeFastMap, new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE });

            Path fakeDedup = tempRoot.resolve("malte0811/ferritecore/impl/Deduplicator.class");
            Files.createDirectories(fakeDedup.getParent());
            Files.write(fakeDedup, new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE });

            try (URLClassLoader withoutFerrite = new URLClassLoader(new URL[0], null);
                 URLClassLoader withFerrite = new URLClassLoader(new URL[] { tempRoot.toUri().toURL() }, null)) {
                Thread.currentThread().setContextClassLoader(withoutFerrite);
                check(plugin.shouldApplyMixin(stateHolderTarget, stateHolderMixin),
                        "StateHolderMixin applies when FerriteCore FastMap is absent");
                check(plugin.shouldApplyMixin(builderTarget, builderMixin),
                        "SimpleBakedModelBuilderMixin applies when FerriteCore Deduplicator is absent");
                check(plugin.shouldApplyMixin(holderRefTarget, holderRefMixin),
                        "HolderReferenceMixin applies when FerriteCore is absent");

                Thread.currentThread().setContextClassLoader(withFerrite);
                check(!plugin.shouldApplyMixin(stateHolderTarget, stateHolderMixin),
                        "StateHolderMixin is skipped when FerriteCore FastMap is present");
                check(!plugin.shouldApplyMixin(builderTarget, builderMixin),
                        "SimpleBakedModelBuilderMixin is skipped when FerriteCore Deduplicator is present");
                check(plugin.shouldApplyMixin(holderRefTarget, holderRefMixin),
                        "HolderReferenceMixin still applies when FerriteCore is present");

                // Verify fallback ClassLoader detection when primary TCCL is null or lacks FerriteCore.
                check(MixinPlugin.hasClassResource("malte0811/ferritecore/fastmap/FastMap.class",
                                "malte0811.ferritecore.fastmap.FastMap", null, withFerrite),
                        "hasClassResource falls back to secondary classloader when TCCL is null");
                check(MixinPlugin.hasClassResource("malte0811/ferritecore/impl/Deduplicator.class",
                                "malte0811.ferritecore.impl.Deduplicator", withoutFerrite, withFerrite),
                        "hasClassResource falls back to secondary classloader when primary lacks class");
                check(!MixinPlugin.hasClassResource("malte0811/ferritecore/fastmap/FastMap.class",
                                "malte0811.ferritecore.fastmap.FastMap", null, withoutFerrite),
                        "hasClassResource returns false when neither classloader has class");
            }
        } finally {
            Thread.currentThread().setContextClassLoader(originalTccl);
            deleteRecursive(tempRoot);
        }
    }

    private static <T> int awaitWeakClears(List<WeakReference<T>> refs) {
        for (int attempt = 0; attempt < 30; attempt++) {
            System.gc();
            int cleared = countCleared(refs);
            if (cleared == refs.size()) {
                return cleared;
            }
            byte[][] scratch = new byte[8][256 * 1024];
            if (scratch[0].length == 0) {
                throw new AssertionError("unreachable");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return countCleared(refs);
    }

    private static boolean awaitCondition(java.util.function.BooleanSupplier condition) {
        for (int attempt = 0; attempt < 30; attempt++) {
            System.gc();
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return condition.getAsBoolean();
    }

    private static <T> int countCleared(List<WeakReference<T>> refs) {
        int cleared = 0;
        for (WeakReference<T> ref : refs) {
            if (ref.get() == null) {
                cleared++;
            }
        }
        return cleared;
    }

    private static void deleteRecursive(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError("FAILED: " + description);
        }
        checks++;
    }
}
