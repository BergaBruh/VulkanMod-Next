package net.vulkanmod.compat.sable.flywheel;

import dev.engine_room.flywheel.api.instance.InstanceHandle;
import dev.engine_room.flywheel.api.instance.InstanceType;
import dev.engine_room.flywheel.api.layout.IntegerRepr;
import dev.engine_room.flywheel.api.model.IndexSequence;
import dev.engine_room.flywheel.api.model.Mesh;
import dev.engine_room.flywheel.api.model.Model;
import dev.engine_room.flywheel.api.vertex.MutableVertexList;
import dev.engine_room.flywheel.impl.layout.LayoutBuilderImpl;
import dev.engine_room.flywheel.lib.instance.AbstractInstance;
import dev.engine_room.flywheel.lib.instance.SimpleInstanceType;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.SectionPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryUtil;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone regression & performance-invariant smoke test for Flywheel Vulkan compat fixes:
 * outlier-bounded LUTs, multi-scene LUTs, primitive LightCache version stability, embedding child
 * cleanup & light-section caching, instancer dirty tracking, and frame-in-flight safe GPU rings.
 */
public final class VulkanFlywheelPerfSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        testOutlierLightLutBound();
        testMultiSceneLightLutAndOriginMargin();
        testDirectAddressLutWriteMatchesArray();
        testLightCachePrimitiveAndVersionStability();
        testEmbeddingCleanupAndLightSectionCaching();
        testLeafRootEmbeddingZeroScanOnRotationAndSubSectionMove();
        testInstancerDirtySkipAndFrameStorageSafety();
        testEmptyInstancerPruningReactivationAndGc();
        testMeshCacheIdleEvictionAndGc();
        testHoistedFrameGlobalsAndPipelineLookupKey();
        testConcurrentInstancerChurnNoDeadlock();
        testDrawsTeardownAndReleaseSafety();
        System.out.println("VulkanFlywheelPerfSmokeTest: " + checks + " checks passed");
    }

    private static void testOutlierLightLutBound() {
        Long2IntOpenHashMap sections = new Long2IntOpenHashMap();
        int idx = 0;
        for (int y = 2; y <= 5; y++) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    sections.put(SectionPos.asLong(x, y, z), idx++);
                }
            }
        }
        // Add Sable-style far-away sublevel plot outliers sharing the exact same Y layers.
        int outlierIdxA = idx++;
        int outlierIdxB = idx++;
        sections.put(SectionPos.asLong(1_000_000, 2, 0), outlierIdxA);
        sections.put(SectionPos.asLong(1_000_001, 4, -500_000), outlierIdxB);

        // 1. With renderOrigin at (0, 64, 0) -> section (0, 4, 0)
        Vec3i origin = new Vec3i(0, 64, 0);
        int[] sceneLut = VulkanFlywheelLightLut.buildSceneIndexed(sections, origin);
        check(sceneLut.length < 512, "scene-indexed LUT with far X outlier must stay compact, got " + sceneLut.length);
        for (int y = 2; y <= 5; y++) {
            for (int x = -2; x <= 2; x++) {
                for (int z = -2; z <= 2; z++) {
                    int expected = sections.get(SectionPos.asLong(x, y, z));
                    check(lookupSceneLut(sceneLut, 0, x, y, z) == expected,
                            "local section (" + x + "," + y + "," + z + ") must hit in scene 0");
                }
            }
        }
        check(lookupSceneLut(sceneLut, 0, 1_000_000, 2, 0) == -1, "far X outlier excluded from scene 0");
        check(lookupSceneLut(sceneLut, 0, 1_000_001, 4, -500_000) == -1, "far X/Z outlier excluded from scene 0");

        // 2. Without renderOrigin (median fallback) must ALSO bound LUT size and keep the 100 local sections.
        int[] noOriginLut = VulkanFlywheelLightLut.buildSceneIndexed(sections, null);
        check(noOriginLut.length == sceneLut.length, "median fallback matches local cluster size");
        check(lookupSceneLut(noOriginLut, 0, 0, 4, 0) == sections.get(SectionPos.asLong(0, 4, 0)),
                "median fallback hits center local section");
        check(lookupSceneLut(noOriginLut, 0, 1_000_000, 2, 0) == -1, "median fallback drops outlier");

        // 3. Plain 3-level Flywheel LUT must ALSO be bounded against outliers.
        int[] plainLut = VulkanFlywheelLightLut.build(sections, false, origin);
        check(plainLut.length < 512, "3-level LUT with outlier must stay compact, got " + plainLut.length);
        check(lookupPlainLut(plainLut, -2, 2, -2) == sections.get(SectionPos.asLong(-2, 2, -2)) + 1,
                "3-level LUT hits local section");
        check(lookupPlainLut(plainLut, 1_000_000, 2, 0) == 0, "3-level LUT drops far outlier");

        // 4. Player far from (0,0,0) with renderOrigin still at Vec3i.ZERO before first updateRenderOrigin:
        //    must fall back to median cluster instead of dropping all player sections!
        Long2IntOpenHashMap farWorld = new Long2IntOpenHashMap();
        for (int i = 0; i < 10; i++) {
            farWorld.put(SectionPos.asLong(625 + i, 4, -300), i);
        }
        farWorld.put(SectionPos.asLong(1_200_000, 4, 0), 99);
        int[] farWorldLut = VulkanFlywheelLightLut.buildSceneIndexed(farWorld, Vec3i.ZERO);
        check(farWorldLut.length < 256, "far player world LUT stays compact");
        check(lookupSceneLut(farWorldLut, 0, 625, 4, -300) == 0, "far player sections kept when ZERO origin has 0 hits");
        check(lookupSceneLut(farWorldLut, 0, 1_200_000, 4, 0) == -1, "plot outlier still dropped");
    }

    private static void testMultiSceneLightLutAndOriginMargin() {
        var scenes = new Int2ObjectOpenHashMap<Long2IntOpenHashMap>();

        var scene0 = new Long2IntOpenHashMap();
        scene0.put(SectionPos.asLong(100, 4, -50), 0);
        scene0.put(SectionPos.asLong(102, 5, -48), 1);
        scene0.put(SectionPos.asLong(900_000, 4, 0), 99); // stray outlier in scene 0
        scenes.put(0, scene0);

        var scene1 = new Long2IntOpenHashMap();
        scene1.put(SectionPos.asLong(500_000, 4, 250_000), 2);
        scene1.put(SectionPos.asLong(500_001, 4, 250_002), 3);
        scenes.put(1, scene1);

        // Leave scene 2 empty (gap) and add scene 3 far in negative coordinates.
        var scene3 = new Long2IntOpenHashMap();
        scene3.put(SectionPos.asLong(-300_000, 4, 100_000), 4);
        scenes.put(3, scene3);

        Vec3i origin0 = new Vec3i(100 * 16, 4 * 16, -50 * 16);
        int[] multi = VulkanFlywheelLightLut.buildMultiScene(scenes, origin0);
        check(multi.length < 256, "multi-scene LUT must stay compact, got " + multi.length);
        check(lookupSceneLut(multi, 0, 100, 4, -50) == 0, "multi-scene hits scene 0 entry 0");
        check(lookupSceneLut(multi, 0, 102, 5, -48) == 1, "multi-scene hits scene 0 entry 1");
        check(lookupSceneLut(multi, 0, 900_000, 4, 0) == -1, "multi-scene drops scene 0 outlier");
        check(lookupSceneLut(multi, 1, 500_000, 4, 250_000) == 2, "multi-scene hits scene 1 entry 2");
        check(lookupSceneLut(multi, 1, 500_001, 4, 250_002) == 3, "multi-scene hits scene 1 entry 3");
        check(lookupSceneLut(multi, 2, 100, 4, -50) == -1, "multi-scene misses gap scene 2");
        check(lookupSceneLut(multi, 3, -300_000, 4, 100_000) == 4, "multi-scene hits scene 3 entry 4");
        check(lookupSceneLut(multi, 4, 0, 0, 0) == -1, "multi-scene misses out-of-range scene 4");

        // Verify PreparedLut origin margin stability: walking nearby keeps isValidForOrigin == true,
        // teleporting far flips it to false.
        VulkanFlywheelLightLut.PreparedLut prepared = VulkanFlywheelLightLut.prepare(scene0, true, origin0);
        check(prepared.hadOutliers(), "prepared LUT recorded outlier");
        check(prepared.isValidForOrigin(new Vec3i(110 * 16, 4 * 16, -45 * 16)),
                "walking 10 sections must not invalidate prepared LUT");
        check(!prepared.isValidForOrigin(new Vec3i(170 * 16, 4 * 16, -50 * 16)),
                "moving beyond radius margin must invalidate prepared LUT");
        check(!prepared.isValidForOrigin(new Vec3i(900_000 * 16, 4 * 16, 0)),
                "teleporting to outlier must invalidate prepared LUT");
    }

    private static void testDirectAddressLutWriteMatchesArray() {
        Long2IntOpenHashMap sections = new Long2IntOpenHashMap();
        sections.put(SectionPos.asLong(-5, -1, 3), 0);
        sections.put(SectionPos.asLong(0, -1, 7), 1);
        sections.put(SectionPos.asLong(4, 3, -2), 2);
        sections.put(SectionPos.asLong(4, 3, 2), 3);

        for (boolean sceneIndexed : new boolean[]{false, true}) {
            VulkanFlywheelLightLut.PreparedLut prepared = VulkanFlywheelLightLut.prepare(sections, sceneIndexed, null);
            int[] expected = prepared.toIntArray();
            int byteSize = prepared.byteSize();
            check(byteSize == expected.length * Integer.BYTES, "byteSize matches int[] length");

            ByteBuffer nativeBuf = MemoryUtil.memAlloc(byteSize);
            try {
                // Poison with non-zero garbage to verify writeToAddress zeroes every gap word!
                MemoryUtil.memSet(MemoryUtil.memAddress(nativeBuf), 0x5A, byteSize);
                prepared.writeToAddress(MemoryUtil.memAddress(nativeBuf));
                int[] actual = new int[expected.length];
                nativeBuf.asIntBuffer().get(actual);
                check(Arrays.equals(expected, actual),
                        "writeToAddress must match toIntArray exactly (sceneIndexed=" + sceneIndexed + ")");
            } finally {
                MemoryUtil.memFree(nativeBuf);
            }
        }
    }

    private static void testLightCachePrimitiveAndVersionStability() {
        AtomicInteger collectCalls = new AtomicInteger();
        var cache = new VulkanFlywheelLightCache((buf, sec) -> {
            collectCalls.incrementAndGet();
            buf.order(java.nio.ByteOrder.BIG_ENDIAN);
            buf.putLong(0, sec);
        });

        // 512 consecutive X sections: the exact SectionPos.asLong pattern that causes 100% HashMap$TreeNode collisions.
        LongOpenHashSet consecutiveX = new LongOpenHashSet(512);
        for (int x = -256; x < 256; x++) {
            consecutiveX.add(SectionPos.asLong(x, 4, 12));
        }

        cache.sections(consecutiveX);
        var snap1 = cache.snapshot();
        check(snap1.lut().size() == 512, "512 consecutive X sections cached");
        check(collectCalls.get() == 512, "512 sections collected once");
        long v1 = snap1.version();
        check(v1 == 1L, "initial snapshot version == 1");

        // Repeat snapshot without changes: must return exact same instance and version with 0 collections.
        var snap2 = cache.snapshot();
        check(snap2 == snap1 && snap2.version() == v1, "unchanged snapshot reuses cached instance and version");
        check(collectCalls.get() == 512, "unchanged snapshot triggers zero collections");

        // Re-submitting identical LongSet / extraSections must be a no-op.
        cache.sections(new LongOpenHashSet(consecutiveX));
        cache.extraSections(new LongOpenHashSet());
        var snap3 = cache.snapshot();
        check(snap3 == snap1 && snap3.version() == v1, "identical sections/extraSections preserves version");

        // Unrelated light update must not bump version.
        cache.onLightUpdate(SectionPos.asLong(0, 20, 0));
        check(cache.snapshot() == snap1, "unrelated onLightUpdate preserves cached snapshot");

        // Watched light update must bump version, reuse sorted LUT when keys unchanged, and only re-collect neighbors.
        cache.onLightUpdate(SectionPos.asLong(0, 4, 12));
        var snap4 = cache.snapshot();
        check(snap4 != snap1 && snap4.version() == v1 + 1, "watched onLightUpdate increments version");
        check(snap4.primitiveLut() == snap1.primitiveLut(), "unchanged section keys reuse cached LUT without re-sorting");
        check(collectCalls.get() == 515, "only 3 X-neighbors re-collected, got " + collectCalls.get());

        // Verify signed-long ascending order and unmodifiable Map contract.
        long prev = Long.MIN_VALUE;
        var sorted = snap4.lut().entrySet().stream().sorted(Map.Entry.comparingByValue()).toList();
        for (int i = 0; i < sorted.size(); i++) {
            var e = sorted.get(i);
            check(e.getValue() == i && e.getKey() >= prev, "deterministic ascending signed-long order");
            check(snap4.data().getLong(i * VulkanFlywheelLightData.SIZE) == e.getKey(), "payload aligns with LUT index");
            prev = e.getKey();
        }
        try {
            snap4.lut().clear();
            throw new AssertionError("snapshot.lut() must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            checks++;
        }
    }

    private static void testEmbeddingCleanupAndLightSectionCaching() {
        var cache = new VulkanFlywheelLightCache((buf, sec) -> buf.putLong(0, sec));
        var engine = new VulkanFlywheelEngine(cache);
        try {
            engine.setRenderOrigin(new Vec3i(0, 64, 0));

            var parent = engine.createEmbedding(Vec3i.ZERO);
            var child = parent.createEmbedding(Vec3i.ZERO);
            var grandChild = child.createEmbedding(Vec3i.ZERO);
            var sibling = engine.createEmbedding(Vec3i.ZERO);
            check(engine.activeEmbeddingCount() == 4, "4 active embeddings created");

            parent.transforms(new Matrix4f().translation(32f, 0f, 0f), new Matrix3f());
            sibling.transforms(new Matrix4f().translation(0f, 0f, 0f), new Matrix3f());

            // First update builds extra sections; subsequent calls without movement do zero rebuilds.
            engine.updateEmbeddingLightSections();
            long rebuildsAfterFirst = engine.embeddingSectionRebuilds();
            check(rebuildsAfterFirst == 1L, "first embedding light update rebuilds once");
            for (int i = 0; i < 10; i++) {
                engine.updateEmbeddingLightSections();
            }
            check(engine.embeddingSectionRebuilds() == 1L, "static embeddings skip extra-section rebuilds");

            // Small sub-section motion (within same 16-block chunk section) must NOT rebuild extra sections!
            parent.transforms(new Matrix4f().translation(35.5f, 1.2f, 2.7f), new Matrix3f());
            engine.updateEmbeddingLightSections();
            check(engine.embeddingSectionRebuilds() == 1L,
                    "sub-section embedding motion keeps same center and skips rebuild");

            // Crossing into a new chunk section MUST rebuild extra sections.
            parent.transforms(new Matrix4f().translation(64f, 0f, 0f), new Matrix3f());
            engine.updateEmbeddingLightSections();
            check(engine.embeddingSectionRebuilds() == 2L,
                    "crossing section boundary triggers extra-section rebuild");
            var snap = cache.snapshot();
            check(snap.lut().containsKey(SectionPos.asLong(4, 4, 0)), "moved embedding section present in light cache");

            // Far outlier / NaN embeddings must be ignored rather than polluting scene 0 light cache.
            var outlier = engine.createEmbedding(Vec3i.ZERO);
            outlier.transforms(new Matrix4f().translation(1_000_000f * 16f, 0f, 0f), new Matrix3f());
            var nanEmb = engine.createEmbedding(Vec3i.ZERO);
            nanEmb.transforms(new Matrix4f().translation(Float.NaN, 0f, 0f), new Matrix3f());
            engine.updateEmbeddingLightSections();
            var snapWithOutliers = cache.snapshot();
            check(!snapWithOutliers.lut().containsKey(SectionPos.asLong(1_000_000, 4, 0)),
                    "far outlier embedding does not pollute light cache");
            outlier.delete();
            nanEmb.delete();

            // Deleting parent must recursively delete child AND grandchild without touching sibling!
            parent.delete();
            check(engine.activeEmbeddingCount() == 1,
                    "deleting parent must delete child & grandchild, leaving only sibling; got "
                            + engine.activeEmbeddingCount());
            // Idempotent delete on already-deleted parent and child.
            parent.delete();
            child.delete();
            grandChild.delete();
            check(engine.activeEmbeddingCount() == 1, "repeated deletes are idempotent no-ops");

            // Creating a child under a deleted parent must throw rather than leaking an orphan.
            try {
                parent.createEmbedding(Vec3i.ZERO);
                throw new AssertionError("creating child under deleted parent should fail");
            } catch (IllegalStateException expected) {
                checks++;
            }

            sibling.delete();
            check(engine.activeEmbeddingCount() == 0, "all embeddings cleaned up");
            engine.updateEmbeddingLightSections();
            check(cache.snapshot().lut().isEmpty(), "clearing all embeddings clears extra light sections");
        } finally {
            engine.delete();
        }
    }

    private static void testLeafRootEmbeddingZeroScanOnRotationAndSubSectionMove() {
        var cache = new VulkanFlywheelLightCache((buf, sec) -> buf.putLong(0, sec));
        var engine = new VulkanFlywheelEngine(cache);
        try {
            engine.setRenderOrigin(new Vec3i(0, 64, 0));
            var leaf = engine.createEmbedding(Vec3i.ZERO);
            leaf.transforms(new Matrix4f().translation(32.0f, 0.0f, 0.0f), new Matrix3f());
            engine.updateEmbeddingLightSections();
            long scansAfterInit = engine.embeddingLightScanRuns();
            long rebuildsAfterInit = engine.embeddingSectionRebuilds();
            check(rebuildsAfterInit == 1L, "leaf root embedding builds initial extra sections once");

            // Continuous rotation + sub-section movement within section (2, 4, 0) must not scan or rebuild!
            for (int i = 0; i < 50; i++) {
                float angle = i * 0.12f;
                float dx = 32.0f + (i % 15) * 0.9f;
                Matrix4f pose = new Matrix4f().translation(dx, 2.5f, 4.25f).rotateY(angle);
                Matrix3f normal = new Matrix3f().rotationY(angle);
                leaf.transforms(pose, normal);
                engine.updateEmbeddingLightSections();
            }
            check(engine.embeddingLightScanRuns() == scansAfterInit,
                    "rotating/sub-section moving leaf root embedding skips embedding scan; scans="
                            + engine.embeddingLightScanRuns() + " vs " + scansAfterInit);
            check(engine.embeddingSectionRebuilds() == rebuildsAfterInit,
                    "rotating/sub-section moving leaf root embedding skips section rebuild");

            // Crossing into section (3, 4, 0) must trigger scan + rebuild and publish new section.
            leaf.transforms(new Matrix4f().translation(48.5f, 0.0f, 0.0f), new Matrix3f());
            engine.updateEmbeddingLightSections();
            check(engine.embeddingLightScanRuns() == scansAfterInit + 1,
                    "crossing section boundary triggers leaf embedding scan");
            check(engine.embeddingSectionRebuilds() == rebuildsAfterInit + 1,
                    "crossing section boundary rebuilds extra sections");
            check(cache.snapshot().lut().containsKey(SectionPos.asLong(3, 4, 0)),
                    "new section published to light cache after crossing boundary");
        } finally {
            engine.delete();
        }
    }

    private static SimpleInstanceType<TestInstance> createTestInstanceType() {
        var layout = new LayoutBuilderImpl().scalarArray("packedValues", IntegerRepr.BYTE, 5).build();
        var shader = ResourceLocation.withDefaultNamespace("unused.vert");
        return new SimpleInstanceType<>(TestInstance::new, layout, (ptr, instance) -> {
            MemoryUtil.memPutInt(ptr, instance.value);
            MemoryUtil.memPutByte(ptr + 4, (byte) 77);
        }, shader, shader);
    }

    private static void testEmptyInstancerPruningReactivationAndGc() {
        var type = createTestInstanceType();
        var cache = new VulkanFlywheelLightCache((buf, sec) -> buf.putLong(0, sec));
        var engine = new VulkanFlywheelEngine(cache);
        try {
            // A. Unused transient instancer (never given an instance) is pruned on next prepareFrame().
            Model unusedModel = new DummyModel();
            VulkanInstancer<TestInstance> unused = (VulkanInstancer<TestInstance>) engine.instancer(type, unusedModel, 0);
            check(!unused.hasNativeShadowStorage(), "new instancer allocates zero native shadow storage eagerly");
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0, "unused transient instancer pruned from tracked list");
            check(engine.mainLookupEntryCount() == 0 && engine.mainLookupBucketCount() == 0,
                    "unused transient instancer and empty inner maps pruned from lookup");
            check(engine.mainActiveDrawableCount() == 0 && engine.snapshotMainDrawable().length == 0,
                    "unused transient instancer not in drawable snapshot");

            // B. Emptied via delete() -> pruned + native storage freed -> uncontested re-activation works.
            Model sharedModel = new DummyModel();
            VulkanInstancer<TestInstance> inst1 = (VulkanInstancer<TestInstance>) engine.instancer(type, sharedModel, 0);
            TestInstance a = inst1.createInstance();
            a.value = 111;
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 1 && engine.mainActiveDrawableCount() == 1,
                    "active instancer tracked and drawable");
            check(inst1.hasNativeShadowStorage(), "packed visible instancer allocates native shadow storage");
            check(engine.snapshotMainDrawable().length == 1 && engine.snapshotMainDrawable()[0] == inst1,
                    "drawable snapshot contains active instancer");

            a.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0 && engine.mainLookupEntryCount() == 0
                            && engine.mainLookupBucketCount() == 0 && engine.mainActiveDrawableCount() == 0,
                    "emptied instancer completely pruned from group and inner maps");
            check(!inst1.hasNativeShadowStorage(), "pruned empty instancer freed native shadow storage");
            check(engine.snapshotMainDrawable().length == 0, "pruned instancer absent from draw snapshot");

            // Uncontested re-activation on held handle.
            TestInstance b = inst1.createInstance();
            b.value = 222;
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 1 && engine.mainActiveDrawableCount() == 1
                            && engine.mainLookupEntryCount() == 1,
                    "re-activated held instancer re-registered cleanly");
            check(engine.instancer(type, sharedModel, 0) == inst1,
                    "uncontested re-activated instancer resumed canonical lookup slot");
            check(inst1.packedSnapshot().bytes().getInt(0) == 222, "re-activated instancer packs new instance");

            // Contested re-activation: another visual claims (bias, type, model) while inst1 is empty.
            b.delete();
            engine.prepareFrame();
            VulkanInstancer<TestInstance> inst2 = (VulkanInstancer<TestInstance>) engine.instancer(type, sharedModel, 0);
            check(inst2 != inst1, "new request after prune creates fresh canonical instancer");
            TestInstance c = inst2.createInstance();
            c.value = 333;
            TestInstance d = inst1.createInstance();
            d.value = 444;
            engine.prepareFrame();
            VulkanInstancer<?>[] both = engine.snapshotMainDrawable();
            check(both.length == 2 && ((both[0] == inst1 && both[1] == inst2) || (both[0] == inst2 && both[1] == inst1)),
                    "contested re-activation draws both inst1 and inst2 without overwriting");
            check(engine.instancer(type, sharedModel, 0) == inst2,
                    "contested re-activation preserves inst2 as canonical lookup entry");
            d.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 1 && engine.mainLookupEntryCount() == 1
                            && engine.snapshotMainDrawable().length == 1 && engine.snapshotMainDrawable()[0] == inst2,
                    "re-emptying contested inst1 prunes inst1 without affecting inst2");
            c.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0 && engine.mainLookupEntryCount() == 0
                            && engine.mainLookupBucketCount() == 0,
                    "emptying inst2 leaves group completely clean");

            // C. Emptied via stealInstance().
            VulkanInstancer<TestInstance> src = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 0);
            VulkanInstancer<TestInstance> dst = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 0);
            TestInstance stolen = src.createInstance();
            stolen.value = 555;
            engine.prepareFrame();
            dst.stealInstance(stolen);
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 1 && engine.mainActiveDrawableCount() == 1
                            && engine.snapshotMainDrawable().length == 1 && engine.snapshotMainDrawable()[0] == dst,
                    "source instancer emptied by stealInstance is pruned while target becomes active");
            stolen.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0, "cleanup after steal test");

            // D. Hidden instances stay tracked but excluded from drawable snapshot until revealed.
            VulkanInstancer<TestInstance> hideInst = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 0);
            TestInstance h = hideInst.createInstance();
            h.value = 10;
            engine.prepareFrame();
            check(engine.mainActiveDrawableCount() == 1, "visible instance is drawable");
            h.setVisible(false);
            check(engine.mainActiveDrawableCount() == 0 && engine.snapshotMainDrawable().length == 0,
                    "hidden instance immediately excluded from drawable snapshot");
            check(engine.mainTrackedInstancerCount() == 1, "instancer with hidden instance stays tracked");
            h.value = 42;
            h.setChanged();
            h.setVisible(true);
            engine.prepareFrame();
            check(engine.mainActiveDrawableCount() == 1 && engine.snapshotMainDrawable()[0] == hideInst,
                    "re-shown instance returns to drawable snapshot");
            check(hideInst.packedSnapshot().bytes().getInt(0) == 42, "re-shown instance repacks updated data");
            h.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0, "deleting re-shown instance prunes instancer");

            // E. Bias ordering, steady-state snapshot array reuse, and O(dirty) pack skip.
            VulkanInstancer<TestInstance> b2 = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 2);
            VulkanInstancer<TestInstance> bm1 = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), -1);
            VulkanInstancer<TestInstance> b0 = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 0);
            VulkanInstancer<TestInstance> b1 = (VulkanInstancer<TestInstance>) engine.instancer(type, new DummyModel(), 1);
            TestInstance ib2 = b2.createInstance();
            TestInstance ibm1 = bm1.createInstance();
            TestInstance ib0 = b0.createInstance();
            TestInstance ib1 = b1.createInstance();
            engine.prepareFrame();
            VulkanInstancer<?>[] ordered1 = engine.snapshotMainDrawable();
            check(ordered1.length == 4 && ordered1[0] == bm1 && ordered1[1] == b0 && ordered1[2] == b1 && ordered1[3] == b2,
                    "drawable snapshot sorted in ascending bias order (-1, 0, 1, 2)");
            VulkanInstancer<?>[] ordered2 = engine.snapshotMainDrawable();
            check(ordered1 == ordered2, "steady-state snapshotDrawable reuses exact cached array with zero allocation");
            long packBefore = b0.packRuns();
            for (int f = 0; f < 50; f++) {
                engine.prepareFrame();
            }
            check(b0.packRuns() == packBefore, "static instancer skipped cleanly in O(dirty) prepareFrame");
            ib2.delete();
            ibm1.delete();
            ib0.delete();
            ib1.delete();
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0 && engine.mainLookupBucketCount() == 0,
                    "all bias buckets pruned when emptied");

            // F. Deleting an embedding closes even previously pruned held instancers from that embedding.
            var emb = engine.createEmbedding(Vec3i.ZERO);
            var embInst = emb.instancerProvider().instancer(type, new DummyModel(), 0);
            var ei = embInst.createInstance();
            ei.delete();
            engine.prepareFrame();
            emb.delete();
            try {
                embInst.createInstance();
                throw new AssertionError("held instancer from deleted embedding must reject createInstance");
            } catch (IllegalStateException expected) {
                checks++;
            }

            // G. Heavy churn (2,000 transient models/instancers) leaves zero retained entries and is GC-eligible.
            List<WeakReference<Model>> weakModels = new ArrayList<>();
            List<WeakReference<Object>> weakInstancers = new ArrayList<>();
            for (int i = 0; i < 2000; i++) {
                Model transientModel = new DummyModel();
                var transientInst = engine.instancer(type, transientModel, i & 3);
                TestInstance inst = transientInst.createInstance();
                inst.value = i;
                if (i < 200) {
                    weakModels.add(new WeakReference<>(transientModel));
                    weakInstancers.add(new WeakReference<>(transientInst));
                }
                if ((i & 63) == 63) {
                    engine.prepareFrame();
                }
                inst.delete();
            }
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0, "zero tracked instancers after 2000 churn cycles");
            check(engine.mainLookupEntryCount() == 0 && engine.mainLookupBucketCount() == 0,
                    "zero lookup entries and zero empty buckets after 2000 churn cycles");
            check(engine.mainActiveDrawableCount() == 0 && engine.snapshotMainDrawable().length == 0,
                    "zero active drawable instancers after 2000 churn cycles");

            int collectedModels = 0;
            int collectedInstancers = 0;
            for (int attempt = 0; attempt < 25; attempt++) {
                System.gc();
                byte[] pressure = new byte[1024 * 1024];
                if (pressure[0] == 1) {
                    throw new AssertionError();
                }
                collectedModels = countCleared(weakModels);
                collectedInstancers = countCleared(weakInstancers);
                if (collectedModels == weakModels.size() && collectedInstancers == weakInstancers.size()) {
                    break;
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            check(collectedModels > 0 && collectedInstancers > 0,
                    "pruned transient models and instancers must be GC-eligible; collected models="
                            + collectedModels + "/" + weakModels.size()
                            + ", instancers=" + collectedInstancers + "/" + weakInstancers.size());
        } finally {
            engine.delete();
        }
    }

    private static void testMeshCacheIdleEvictionAndGc() {
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        var cache = new VulkanFlywheelDraws.MeshCache<MockGpuMesh>(mesh -> {
            uploads.incrementAndGet();
            return new MockGpuMesh(closes);
        }, 10, 4);

        DummyMesh hotMesh = new DummyMesh();
        DummyMesh idleMesh = new DummyMesh();
        MockGpuMesh hotGpu = cache.getOrUpload(hotMesh);
        MockGpuMesh idleGpu = cache.getOrUpload(idleMesh);
        check(uploads.get() == 2 && cache.size() == 2, "initial 2 meshes uploaded");

        // Advance 16 frames keeping hotMesh active while idleMesh goes untouched.
        for (int f = 0; f < 16; f++) {
            MockGpuMesh reused = cache.getOrUpload(hotMesh);
            check(reused == hotGpu, "hot mesh stays cached across frames");
            cache.advanceFrameAndSweep();
        }
        check(idleGpu.closed && !hotGpu.closed, "idle mesh evicted & closed while hot mesh remains live");
        check(cache.size() == 1 && uploads.get() == 2 && closes.get() == 1,
                "cache size == 1, zero redundant uploads, 1 close");

        // Re-using a previously evicted mesh transparently re-uploads it.
        MockGpuMesh reuploaded = cache.getOrUpload(idleMesh);
        check(reuploaded != idleGpu && !reuploaded.closed && uploads.get() == 3 && cache.size() == 2,
                "re-using an evicted mesh transparently re-uploads");

        // Churn 400 transient meshes and verify deterministic eviction + GC eligibility.
        List<WeakReference<Mesh>> weakMeshes = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            DummyMesh transientMesh = new DummyMesh();
            cache.getOrUpload(transientMesh);
            if (i < 100) {
                weakMeshes.add(new WeakReference<>(transientMesh));
            }
        }
        for (int f = 0; f < 20; f++) {
            cache.advanceFrameAndSweep();
        }
        check(cache.size() == 0, "all idle meshes evicted after idleFrames + sweepInterval, remaining=" + cache.size());
        check(closes.get() == uploads.get(), "every uploaded GPU mesh was closed on eviction");

        int collected = 0;
        for (int attempt = 0; attempt < 25; attempt++) {
            System.gc();
            byte[] pressure = new byte[1024 * 1024];
            if (pressure[0] == 1) {
                throw new AssertionError();
            }
            collected = countCleared(weakMeshes);
            if (collected == weakMeshes.size()) {
                break;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        check(collected > 0, "evicted Mesh keys must be GC-eligible; collected=" + collected + "/" + weakMeshes.size());
    }

    private static void testHoistedFrameGlobalsAndPipelineLookupKey() {
        ByteBuffer full = ByteBuffer.allocateDirect(VulkanFlywheelFrame.SIZE).order(ByteOrder.nativeOrder());
        ByteBuffer hoisted = ByteBuffer.allocateDirect(VulkanFlywheelFrame.SIZE).order(ByteOrder.nativeOrder());

        Matrix4f viewProj = new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 256f)
                .rotateX(0.3f).rotateY(-0.7f);
        Matrix4f rawProj = new Matrix4f().perspective((float) Math.toRadians(70), 16f / 9f, 0.05f, 256f);
        Vector3f camera = new Vector3f(4.25f, 67.5f, -12.75f);
        float[] fogColor = {0.2f, 0.4f, 0.6f, 1.0f};
        Vector3f light0 = new Vector3f(0.2f, 0.9f, -0.3f).normalize();
        Vector3f light1 = new Vector3f(-0.4f, 0.7f, 0.5f).normalize();
        Matrix4f pose = new Matrix4f().translation(12f, -3f, 8f).rotateZ(0.4f);
        Matrix3f normal = new Matrix3f().rotationZ(0.4f);
        Matrix4f lightingMat = new Matrix4f().translation(1f, 2f, 3f);
        Vec3i origin = new Vec3i(-32, 64, 16);

        VulkanFlywheelFrame.writePassGlobals(hoisted, viewProj, camera, 123.5f, 1,
                fogColor, 16f, 128f, true, light0, light1, origin, rawProj);
        VulkanFlywheelFrame.writeGroupTransforms(hoisted, pose, normal, lightingMat, 2, 0.75f);

        for (int material : new int[]{0x12345678, 0x00FF00AA, 0}) {
            VulkanFlywheelFrame.write(full, viewProj, camera, 123.5f, 1, material,
                    fogColor, 16f, 128f, true, light0, light1, pose, normal, origin);
            VulkanFlywheelFrame.writeDepthZW(full, rawProj);
            VulkanFlywheelFrame.writeLighting(full, lightingMat, 2, 0.75f);

            VulkanFlywheelFrame.writeMaterial(hoisted, material);
            check(buffersEqual(full, hoisted),
                    "hoisted writePassGlobals + writeGroupTransforms + writeMaterial matches full write (material="
                            + material + ")");
        }

        // Verify zero-allocation PipelineLookupKey matches stored copies and distinguishes variants.
        var type = createTestInstanceType();
        var v = ResourceLocation.parse("flywheel:material/default.vert");
        var f = ResourceLocation.parse("flywheel:material/default.frag");
        var fog = ResourceLocation.parse("flywheel:fog/none.glsl");
        var cutout = ResourceLocation.parse("flywheel:cutout/off.glsl");
        var flat = ResourceLocation.parse("flywheel:light/flat.glsl");
        var smooth = ResourceLocation.parse("flywheel:light/smooth.glsl");

        Map<VulkanFlywheelDraws.PipelineLookupKey, String> map = new HashMap<>();
        var probe = new VulkanFlywheelDraws.PipelineLookupKey();
        map.put(probe.set(type, v, f, fog, cutout, flat, false, false).copy(), "flat-plain");
        map.put(probe.set(type, v, f, fog, cutout, smooth, false, false).copy(), "smooth-plain");
        map.put(probe.set(type, v, f, fog, cutout, flat, true, false).copy(), "flat-embedded");
        map.put(probe.set(type, v, f, fog, cutout, flat, false, true).copy(), "flat-crumbling");

        check("flat-plain".equals(map.get(probe.set(type, v, f, fog, cutout, flat, false, false))), "lookup hit flat-plain");
        check("smooth-plain".equals(map.get(probe.set(type, v, f, fog, cutout, smooth, false, false))), "lookup hit smooth-plain");
        check("flat-embedded".equals(map.get(probe.set(type, v, f, fog, cutout, flat, true, false))), "lookup hit flat-embedded");
        check("flat-crumbling".equals(map.get(probe.set(type, v, f, fog, cutout, flat, false, true))), "lookup hit flat-crumbling");
        check(map.get(probe.set(type, v, f, fog, cutout, smooth, true, true)) == null, "distinct variant misses cleanly");
    }

    private static void testConcurrentInstancerChurnNoDeadlock() throws Exception {
        var type = createTestInstanceType();
        var cache = new VulkanFlywheelLightCache((buf, sec) -> buf.putLong(0, sec));
        var engine = new VulkanFlywheelEngine(cache);
        int workerCount = 4;
        int iterations = 150;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(workerCount);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Model sharedModel = new DummyModel();

        try {
            for (int w = 0; w < workerCount; w++) {
                final int workerId = w;
                Thread t = new Thread(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < iterations; i++) {
                            Model m = (i % 3 == 0) ? sharedModel : new DummyModel();
                            var instancer = engine.instancer(type, m, (workerId + i) % 3 - 1);
                            TestInstance inst = instancer.createInstance();
                            inst.value = workerId * 1000 + i;
                            inst.setChanged();
                            if ((i & 3) == 0) {
                                inst.setVisible(false);
                                inst.setVisible(true);
                            }
                            if ((i & 7) == 0) {
                                var other = engine.instancer(type, sharedModel, 0);
                                other.stealInstance(inst);
                            }
                            inst.delete();
                        }
                    } catch (Throwable err) {
                        failure.compareAndSet(null, err);
                    } finally {
                        done.countDown();
                    }
                }, "flywheel-churn-" + w);
                t.setDaemon(true);
                t.start();
            }
            start.countDown();
            while (!done.await(1, TimeUnit.MILLISECONDS)) {
                engine.prepareFrame();
                VulkanInstancer<?>[] snapshot = engine.snapshotMainDrawable();
                for (VulkanInstancer<?> inst : snapshot) {
                    inst.packedSnapshot();
                }
            }
            if (failure.get() != null) {
                throw new AssertionError("Concurrent worker failed", failure.get());
            }
            engine.prepareFrame();
            check(engine.mainTrackedInstancerCount() == 0 && engine.mainLookupEntryCount() == 0
                            && engine.mainActiveDrawableCount() == 0,
                    "concurrent churn cleans up completely with zero deadlocks or leaks");
        } finally {
            engine.delete();
        }
    }

    private static boolean buffersEqual(ByteBuffer a, ByteBuffer b) {
        if (a.capacity() != b.capacity()) return false;
        for (int i = 0; i < a.capacity(); i++) {
            if (a.get(i) != b.get(i)) return false;
        }
        return true;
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

    private static void testInstancerDirtySkipAndFrameStorageSafety() {
        var layout = new LayoutBuilderImpl().scalarArray("packedValues", IntegerRepr.BYTE, 5).build();
        var shader = ResourceLocation.withDefaultNamespace("unused.vert");
        var type = new SimpleInstanceType<TestInstance>(TestInstance::new, layout, (ptr, instance) -> {
            MemoryUtil.memPutInt(ptr, instance.value);
            MemoryUtil.memPutByte(ptr + 4, (byte) 77);
        }, shader, shader);

        MockGpuOps gpu = new MockGpuOps(3);
        FrameStorageRing<MockBuffer> ring = new FrameStorageRing<>(gpu, 8);

        try (var instancer = new VulkanInstancer<>(type, null)) {
            var a = instancer.createInstance();
            var b = instancer.createInstance();
            a.value = 101;
            b.value = 202;

            // --- A. Static reuse across 50 frames ---
            MockBuffer firstBuf = null;
            for (int f = 0; f < 50; f++) {
                gpu.beginFrame(f % 3);
                // Simulates prepareFrame() + draw() every frame
                instancer.writeDirtyInstances();
                var batch = instancer.acquireBuffer(ring);
                check(batch != null && batch.count() == 2, "batch count == 2");
                gpu.recordDraw(batch.buffer());
                if (firstBuf == null) {
                    firstBuf = batch.buffer();
                } else {
                    check(batch.buffer() == firstBuf, "static instancer reuses identical buffer across frames");
                }
                check(firstBuf.readInt(0) == 101 && firstBuf.readInt(8) == 202, "packed bytes intact");
            }
            check(instancer.packRuns() == 1L, "packVisible ran exactly once across 50 static frames, got " + instancer.packRuns());
            check(gpu.allocations == 1, "static instancer allocates 1 GPU buffer across 50 frames, got " + gpu.allocations);
            check(gpu.inPlaceWrites == 0, "static instancer performs 0 overwrites, got " + gpu.inPlaceWrites);
            check(gpu.retirements == 0, "static instancer performs 0 retirements, got " + gpu.retirements);

            // --- B. Static -> sudden mutation while prior frame is STILL in flight on GPU ---
            // Frame 49 was frameSlot (49 % 3 = 1) and used firstBuf; frameSlot 1 has NOT finished yet!
            gpu.beginFrame(2); // frame 2 fence waited, but frame 1 (firstBuf) is STILL IN FLIGHT!
            a.value = 303;
            a.setChanged();
            var mutatedBatch = instancer.acquireBuffer(ring);
            check(mutatedBatch != null && mutatedBatch.buffer() != firstBuf,
                    "must NOT overwrite static buffer still in flight on prior frame");
            gpu.recordDraw(mutatedBatch.buffer());
            check(firstBuf.readInt(0) == 101, "prior frame's in-flight buffer data stayed untouched");
            check(mutatedBatch.buffer().readInt(0) == 303, "new frame's buffer received updated value");

            // --- C. Dynamic instancer mutating every frame across 30 frames (3 frames in flight) ---
            for (int step = 0; step < 30; step++) {
                int slot = step % 3;
                gpu.beginFrame(slot);
                a.value = 1000 + step;
                a.setChanged();
                instancer.writeDirtyInstances();
                var dyn = instancer.acquireBuffer(ring);
                check(dyn != null && dyn.buffer().readInt(0) == 1000 + step, "dynamic value matches frame " + step);
                gpu.recordDraw(dyn.buffer());
            }
            // At most 3 buffers total (1 per in-flight frame slot), then pure in-place writes!
            check(gpu.allocations <= 4, "dynamic steady-size instancer reuses frame slots without churning VMA, allocs="
                    + gpu.allocations);
            check(gpu.inPlaceWrites >= 25, "dynamic instancer reused idle slots in place, writes=" + gpu.inPlaceWrites);
            check(gpu.inFlightViolations == 0, "ZERO writes to in-flight GPU buffers");

            // --- D. Mid-frame double mutation (same frame before fence completes) ---
            int prevAllocs = gpu.allocations;
            a.value = 9999;
            a.setChanged();
            var secondInSameFrame = instancer.acquireBuffer(ring);
            check(secondInSameFrame != null && secondInSameFrame.buffer().readInt(0) == 9999,
                    "mid-frame second mutation succeeded safely");
            gpu.recordDraw(secondInSameFrame.buffer());
            check(gpu.inFlightViolations == 0, "mid-frame mutation never touched an in-flight buffer");
            check(gpu.allocations >= prevAllocs, "mid-frame mutation safe");

            // --- E. Growth (add 20 instances) & frameQueueSize shrink (3 -> 2 -> 4) ---
            List<TestInstance> extras = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                var extra = instancer.createInstance();
                extra.value = 5000 + i;
                extras.add(extra);
            }
            gpu.beginFrame(0);
            var grown = instancer.acquireBuffer(ring);
            check(grown != null && grown.count() == 22 && grown.buffer().readInt(21 * 8) == 5019,
                    "grown instancer packs all 22 instances");
            gpu.recordDraw(grown.buffer());

            gpu.resizeFrames(2);
            gpu.beginFrame(0);
            a.value = 7777;
            a.setChanged();
            var resizedDown = instancer.acquireBuffer(ring);
            check(resizedDown != null && resizedDown.buffer().readInt(0) == 7777, "works after shrinking framesNum");
            gpu.recordDraw(resizedDown.buffer());

            gpu.resizeFrames(4);
            gpu.beginFrame(3);
            a.value = 8888;
            a.setChanged();
            var resizedUp = instancer.acquireBuffer(ring);
            check(resizedUp != null && resizedUp.buffer().readInt(0) == 8888, "works after growing framesNum");
            gpu.recordDraw(resizedUp.buffer());

            // --- F. Deleting ALL instances releases GPU buffers cleanly ---
            a.delete();
            b.delete();
            for (var extra : extras) extra.delete();
            var empty = instancer.acquireBuffer(ring);
            check(empty == null, "empty instancer returns null batch");
            check(gpu.liveBuffers() == 0, "deleting all instances retired every GPU buffer, live=" + gpu.liveBuffers());
            check(gpu.doubleFrees == 0, "zero double-frees");

            // --- G. Idempotent releaseAll ---
            ring.releaseAll();
            ring.releaseAll();
            check(gpu.doubleFrees == 0 && gpu.liveBuffers() == 0, "repeated releaseAll is leak/double-free safe");
        }
    }

    private static void testDrawsTeardownAndReleaseSafety() {
        var draws = new VulkanFlywheelDraws();
        draws.endFrame();
        draws.endLight();
        draws.releaseLight();
        draws.releaseLight();
        draws.close();
        draws.close();
        check(!draws.hasOitDraws(), "draws teardown and releaseLight are idempotent and non-throwing");
    }

    private static int lookupSceneLut(int[] lut, int sceneId, int sx, int sy, int sz) {
        int scene = nextLut(lut, 0, sceneId);
        if (scene <= 0) return -1;
        int first = nextLut(lut, scene, sy);
        if (first <= 0) return -1;
        int second = nextLut(lut, first, sx);
        if (second <= 0) return -1;
        int sectionIndex = nextLut(lut, second, sz);
        if (sectionIndex <= 0) return -1;
        return sectionIndex - 1;
    }

    private static int nextLut(int[] lut, int base, int coord) {
        int start = lut[base];
        int size = lut[base + 1];
        int i = coord - start;
        if (i < 0 || i >= size) {
            return -1;
        }
        return lut[base + 2 + i];
    }

    private static int lookupPlainLut(int[] words, int x, int y, int z) {
        int base = 0;
        for (int coord : new int[]{y, x, z}) {
            int offset = coord - words[base];
            if (offset < 0 || offset >= words[base + 1]) return 0;
            base = words[base + 2 + offset];
            if (base == 0) return 0;
        }
        return base;
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        checks++;
    }

    private static final class TestInstance extends AbstractInstance {
        int value;

        TestInstance(InstanceType<TestInstance> type, InstanceHandle handle) {
            super(type, handle);
        }
    }

    private static final class DummyModel implements Model {
        private static final Vector4fc SPHERE = new Vector4f(0, 0, 0, 1);

        @Override
        public List<ConfiguredMesh> meshes() {
            return List.of();
        }

        @Override
        public Vector4fc boundingSphere() {
            return SPHERE;
        }
    }

    private static final class DummyMesh implements Mesh {
        private static final Vector4fc SPHERE = new Vector4f(0, 0, 0, 1);

        @Override
        public int vertexCount() {
            return 4;
        }

        @Override
        public void write(MutableVertexList vertexList) {
        }

        @Override
        public IndexSequence indexSequence() {
            return (ptr, count) -> {};
        }

        @Override
        public int indexCount() {
            return 6;
        }

        @Override
        public Vector4fc boundingSphere() {
            return SPHERE;
        }
    }

    private static final class MockGpuMesh implements AutoCloseable {
        private final AtomicInteger closeCounter;
        boolean closed;

        MockGpuMesh(AtomicInteger closeCounter) {
            this.closeCounter = closeCounter;
        }

        @Override
        public void close() {
            if (closed) {
                throw new AssertionError("Double-close on MockGpuMesh");
            }
            closed = true;
            closeCounter.incrementAndGet();
        }
    }

    private static final class MockBuffer {
        final byte[] data;
        int inFlightFrames;
        boolean retired;

        MockBuffer(int capacity) {
            this.data = new byte[capacity];
        }

        int readInt(int byteOffset) {
            // Native little-endian on Windows x64; match native byte order via direct buffer view.
            ByteBuffer bb = ByteBuffer.wrap(data).order(java.nio.ByteOrder.nativeOrder());
            return bb.getInt(byteOffset);
        }
    }

    private static final class MockGpuOps implements FrameStorageRing.BufferOps<MockBuffer> {
        private int framesNum;
        private int currentFrame;
        private List<ArrayDeque<Runnable>> frameOps;
        private final Set<MockBuffer> live = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<Integer, List<MockBuffer>> inFlightByFrame = new HashMap<>();
        int allocations;
        int inPlaceWrites;
        int retirements;
        int doubleFrees;
        int inFlightViolations;

        MockGpuOps(int framesNum) {
            this.framesNum = framesNum;
            this.frameOps = new ArrayList<>(framesNum);
            for (int i = 0; i < framesNum; i++) {
                this.frameOps.add(new ArrayDeque<>());
            }
        }

        void beginFrame(int frame) {
            this.currentFrame = frame;
            // Simulates vkWaitForFences(inFlightFences[frame]) + MemoryManager.initFrame(frame).
            List<MockBuffer> finished = inFlightByFrame.remove(frame);
            if (finished != null) {
                for (MockBuffer b : finished) {
                    b.inFlightFrames--;
                }
            }
            ArrayDeque<Runnable> ops = frameOps.get(frame);
            while (!ops.isEmpty()) {
                ops.poll().run();
            }
        }

        void resizeFrames(int newFramesNum) {
            // Simulates Vulkan.waitIdle() + MemoryManager.resizeFrames(newFramesNum).
            for (int i = 0; i < framesNum; i++) {
                beginFrame(i);
            }
            this.framesNum = newFramesNum;
            this.frameOps = new ArrayList<>(newFramesNum);
            for (int i = 0; i < newFramesNum; i++) {
                this.frameOps.add(new ArrayDeque<>());
            }
            this.currentFrame = 0;
        }

        int liveBuffers() {
            return live.size();
        }

        @Override
        public int currentFrame() {
            return currentFrame;
        }

        @Override
        public int framesNum() {
            return framesNum;
        }

        @Override
        public long maxBufferSize() {
            return 64L * 1024L * 1024L;
        }

        @Override
        public boolean supportsInPlaceWrite() {
            return true;
        }

        @Override
        public MockBuffer allocateAndWrite(int capacityBytes, int usedBytes, FrameStorageRing.Writer writer) {
            allocations++;
            MockBuffer buf = new MockBuffer(capacityBytes);
            copyWithWriter(buf, usedBytes, capacityBytes, writer);
            live.add(buf);
            trackUse(buf);
            return buf;
        }

        @Override
        public void writeInPlace(MockBuffer buffer, int usedBytes, int capacityBytes, FrameStorageRing.Writer writer) {
            if (buffer.inFlightFrames > 0 || buffer.retired) {
                inFlightViolations++;
                throw new AssertionError("Wrote to in-flight or retired GPU buffer!");
            }
            inPlaceWrites++;
            copyWithWriter(buffer, usedBytes, capacityBytes, writer);
            trackUse(buffer);
        }

        void recordDraw(MockBuffer buf) {
            if (buf.retired) {
                throw new AssertionError("Attempted to draw with a retired buffer!");
            }
            trackUse(buf);
        }

        private void trackUse(MockBuffer buf) {
            List<MockBuffer> list = inFlightByFrame.computeIfAbsent(currentFrame, ignored -> new ArrayList<>());
            if (!list.contains(buf)) {
                list.add(buf);
                buf.inFlightFrames++;
            }
        }

        private static void copyWithWriter(MockBuffer buf, int usedBytes, int capacityBytes,
                                           FrameStorageRing.Writer writer) {
            ByteBuffer nativeTmp = MemoryUtil.memAlloc(capacityBytes);
            try {
                long addr = MemoryUtil.memAddress(nativeTmp);
                MemoryUtil.memSet(addr, 0, capacityBytes);
                writer.write(addr, usedBytes, capacityBytes);
                nativeTmp.position(0).limit(capacityBytes);
                nativeTmp.get(buf.data, 0, capacityBytes);
            } finally {
                MemoryUtil.memFree(nativeTmp);
            }
        }

        @Override
        public void scheduleFrameOp(Runnable op) {
            frameOps.get(currentFrame).add(op);
        }

        @Override
        public void retire(MockBuffer buffer) {
            if (buffer.retired || !live.remove(buffer)) {
                doubleFrees++;
                throw new AssertionError("Double-free detected on MockBuffer!");
            }
            buffer.retired = true;
            retirements++;
        }
    }
}
