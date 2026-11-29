package net.vulkanmod.compat.sable.flywheel;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Standalone smoke test for {@link FlywheelVisualLifecycle}, the class that decides whether the vanilla block entity
 * renderer may be skipped for a block entity.
 *
 * <p>No Minecraft, no Vulkan, no Flywheel jar: the lifecycle is fed through the same functional interfaces the bridge
 * uses ({@code add}, {@code isCurrent}, {@code visualExists}, {@code storageIdentity}, {@code requestRebuild},
 * {@code reporter}), so every rule can be exercised without a client. Run it with {@code java -ea}; it exits non-zero
 * on the first violated rule.
 *
 * <p>Contract under test — three stages, and vanilla is skipped only in the third:
 * <ol>
 *   <li>a submitted key is never skipped before Flywheel accepted the add;</li>
 *   <li>an accepted add is not a visual: with no visual in Flywheel's storage the key stays pending, then expires
 *       ({@link FlywheelVisualLifecycle#CONFIRM_TICKS}) with one report, keeps vanilla and needs no rebuild;</li>
 *   <li>the first confirmation skips vanilla and requests exactly one section rebuild, later ticks do not repeat it;</li>
 *   <li>a key whose add is refused expires after {@link FlywheelVisualRegistration#RETRY_DRAINS} client ticks, stays vanilla
 *       and is reported once;</li>
 *   <li>replacing Flywheel's visual storage releases every confirmation with a rebuild and one report, and the next
 *       compile re-confirms;</li>
 *   <li>{@code reset()} (engine teardown, demotion) hands every confirmed key back and rebuilds its section;</li>
 *   <li>a stale key (removed entity, other level) is never skipped, is dropped from the pending stage silently, and
 *       {@code reset()} does not rebuild other worlds;</li>
 *   <li>a re-entrant tick from a rebuild callback is ignored instead of double-counting wait ticks;</li>
 *   <li>concurrent submits never move the Flywheel add off the draining (client) thread, and each key is added once;</li>
 *   <li>the confirmation window and the revalidation rotation advance on plain tick calls, so they are independent of
 *       the frame rate and keep working when no frame is rendered;</li>
 *   <li>only the client tick pumps the bridge: the render callback must not call it a second time.</li>
 * </ol>
 */
public final class VulkanFlywheelVisualLifecycleSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        skipOnlyAfterConfirmation();
        acceptedAddWithoutVisualKeepsVanilla();
        visualAppearingLateIsConfirmed();
        refusedAddExpires();
        storageReplacementReleasesConfirmed();
        resetHandsBack();
        staleKeysAreNeverSkipped();
        reentrantTickIsGuarded();
        concurrentSubmitsAreConfinedToDrain();
        replacedBlockEntityAtTheSamePositionIsNotConfirmed();
        departedBlockEntityIsSweptWithoutRebuild();
        visualLostToRecreateAllRestoresVanilla();
        failingRebuildCallbackDoesNotEscapeTheTick();
        identityLookupResolvesOnTheShippedJar();
        positionalLookupPathIsGone();
        releaseRebuildFailureExplainsInvisibility();
        windowsAdvanceWithoutRenderFrames();
        tickIsPumpedByTheClientTickOnly();
        bridgeQueuesNonSkippingVisuals();
        System.out.println("VISUAL_LIFECYCLE_OK " + checks);
    }

    private static void skipOnlyAfterConfirmation() {
        Fixture f = new Fixture();
        f.lifecycle.submit("a");
        check(!f.lifecycle.shouldSkipVanilla("a"), "vanilla must not be skipped before the visual is confirmed");

        // A stub that creates its visual inside the add: confirmation may happen in the same tick, but only because
        // visualExists answered true. A real Flywheel creates on a later tick — that is the pending stage below.
        f.lifecycle.tick();
        check(f.adds.get() == 1, "one submit must cause one add, got " + f.adds.get());
        check(f.lifecycle.confirmedCount() == 1, "the created visual must be confirmed");
        check(f.lifecycle.pendingConfirmCount() == 0, "a confirmed key must leave the pending stage");
        check(f.lifecycle.shouldSkipVanilla("a"), "a confirmed visual must skip vanilla");
        check(f.rebuilds.size() == 1 && f.rebuilds.get(0).equals("a"),
                "first confirmation must request exactly one rebuild, got " + f.rebuilds);

        f.lifecycle.tick();
        check(f.rebuilds.size() == 1, "a second tick must not rebuild again, got " + f.rebuilds);
        check(f.adds.get() == 1, "a confirmed key must not be added again by ticks, got " + f.adds.get());
    }

    private static void acceptedAddWithoutVisualKeepsVanilla() {
        Fixture f = new Fixture();
        // The manager accepts the transaction, but Storage.add ends up creating no visual (null factory result).
        f.createVisual.set(false);
        f.lifecycle.submit("b");
        f.lifecycle.tick();
        check(f.adds.get() == 1, "the add must be attempted once, got " + f.adds.get());
        check(f.lifecycle.pendingConfirmCount() == 1, "an accepted add must wait for the visual to exist");
        check(f.lifecycle.confirmedCount() == 0, "an accepted add alone must not confirm the key");
        check(!f.lifecycle.shouldSkipVanilla("b"), "vanilla must not be skipped for an accepted add alone");
        check(f.rebuilds.isEmpty(), "nothing was skipped yet, so nothing may be rebuilt: " + f.rebuilds);
        for (int i = 0; i < FlywheelVisualLifecycle.CONFIRM_TICKS; i++) {
            f.lifecycle.tick();
        }
        check(f.adds.get() == 1, "a refused-looking visual must not be re-added, got " + f.adds.get());
        check(f.lifecycle.confirmedCount() == 0, "no visual exists, so nothing may be confirmed");
        check(f.lifecycle.pendingConfirmCount() == 0, "the pending key must expire");
        check(!f.lifecycle.shouldSkipVanilla("b"), "the vanilla renderer must keep drawing the block");
        check(f.rebuilds.isEmpty(), "the block was never skipped, so no rebuild is needed: " + f.rebuilds);
        check(f.reports.size() == 1 && f.reports.get(0).contains("created none within"),
                "a missing visual must be reported once, got " + f.reports);
    }

    private static void visualAppearingLateIsConfirmed() {
        Fixture f = new Fixture();
        f.pendingVisual.set(true); // created later than the add, as Flywheel does on a following tick
        f.lifecycle.submit("c");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 0, "no visual yet: not confirmed");
        for (int i = 0; i < 5; i++) {
            f.lifecycle.tick();
        }
        f.visuals.add("c");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "a visual appearing inside the window must be confirmed");
        check(f.lifecycle.shouldSkipVanilla("c"), "a confirmed visual must skip vanilla");
        check(f.rebuilds.size() == 1, "confirmation must rebuild exactly once: " + f.rebuilds);
        check(f.reports.isEmpty(), "a late visual is not a failure, got " + f.reports);
    }

    private static void refusedAddExpires() {
        Fixture f = new Fixture();
        f.accept.set(false); // VisualizationManager missing / replaced: the add is refused
        f.lifecycle.submit("d");
        for (int i = 0; i <= FlywheelVisualRegistration.RETRY_DRAINS + 1; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.confirmedCount() == 0, "a refused add can never be confirmed");
        check(f.lifecycle.awaitingCount() == 0, "the refused key must leave the retry map");
        check(!f.lifecycle.shouldSkipVanilla("d"), "a refused add must keep the vanilla renderer");
        check(f.rebuilds.isEmpty(), "a refused key was never skipped, so no rebuild: " + f.rebuilds);
        check(f.reports.size() == 1 && f.reports.get(0).contains("never accepted"),
                "an expired refusal must be reported once, got " + f.reports);
    }

    private static void storageReplacementReleasesConfirmed() {
        Fixture f = new Fixture();
        f.lifecycle.submit("a");
        f.lifecycle.submit("b");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 2, "both visuals confirmed");
        f.rebuilds.clear();
        f.reports.clear();

        // Resource reload / world change: Flywheel drops its managers, taking every visual with them.
        f.storage = new Object();
        f.visuals.clear();
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 0, "a replaced storage must release every confirmation");
        check(!f.lifecycle.shouldSkipVanilla("a"), "released keys must go back to the vanilla renderer");
        check(f.rebuilds.size() == 2 && f.rebuilds.contains("a") && f.rebuilds.contains("b"),
                "releasing must rebuild every affected section, got " + f.rebuilds);
        check(f.reports.size() == 1 && f.reports.get(0).contains("replaced its visual storage"),
                "the release must be reported once, got " + f.reports);

        // The next compile re-submits and the cycle confirms again.
        f.rebuilds.clear();
        f.lifecycle.submit("a");
        f.lifecycle.submit("b");
        f.lifecycle.tick();
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 2, "re-submitted visuals must be confirmed again");
        check(f.lifecycle.shouldSkipVanilla("a"), "restored visual must skip vanilla again");
        check(f.rebuilds.size() == 2, "restoration must rebuild each section once: " + f.rebuilds);
    }

    private static void resetHandsBack() {
        Fixture f = new Fixture();
        f.lifecycle.submit("a");
        f.lifecycle.submit("b");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 2, "both visuals confirmed");
        f.pendingVisual.set(true); // its visual has not been created yet
        f.lifecycle.submit("e");
        f.lifecycle.tick();
        check(f.lifecycle.pendingConfirmCount() == 1, "the third key must be pending");
        f.rebuilds.clear();
        f.lifecycle.reset();
        check(f.lifecycle.confirmedCount() == 0, "reset must clear confirmations");
        check(f.lifecycle.pendingConfirmCount() == 0, "reset must clear the pending stage");
        check(!f.lifecycle.shouldSkipVanilla("a"), "after reset vanilla must draw the block again");
        check(f.rebuilds.size() == 2 && f.rebuilds.contains("a") && f.rebuilds.contains("b"),
                "reset must rebuild every confirmed section, got " + f.rebuilds);
        check(f.lifecycle.awaitingCount() == 0, "reset must drop the retry map");
    }

    private static void staleKeysAreNeverSkipped() {
        Fixture f = new Fixture();
        f.lifecycle.submit("worldA");
        f.lifecycle.tick();
        f.lifecycle.tick();
        check(f.lifecycle.shouldSkipVanilla("worldA"), "confirmed in the current level");
        f.stale.add("worldA"); // world unloaded / entity removed
        check(!f.lifecycle.shouldSkipVanilla("worldA"), "a stale key must never skip vanilla");
        f.rebuilds.clear();
        f.lifecycle.reset();
        check(f.rebuilds.isEmpty(), "reset must not rebuild sections of an unloaded world: " + f.rebuilds);

        // Pending stage: an entry of a world that unloaded is dropped silently, not reported as a Flywheel failure.
        Fixture g = new Fixture();
        g.pendingVisual.set(true);
        g.lifecycle.submit("worldB");
        g.lifecycle.tick();
        check(g.lifecycle.pendingConfirmCount() == 1, "accepted entry is pending");
        g.stale.add("worldB");
        g.lifecycle.tick();
        check(g.lifecycle.pendingConfirmCount() == 0, "a stale pending entry must be dropped");
        check(g.lifecycle.confirmedCount() == 0, "a stale entry must never be confirmed");
        check(g.reports.isEmpty(), "an unloaded world is not a registration failure, got " + g.reports);
    }

    private static void reentrantTickIsGuarded() {
        Fixture f = new Fixture();
        // A rebuild request that immediately recompiles a section can re-enter the lifecycle in the same frame.
        f.onRebuild = () -> f.lifecycle.tick();
        f.lifecycle.submit("a");
        f.lifecycle.tick();
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "a re-entrant tick must not confirm the key twice");
        check(f.rebuilds.size() == 1, "a re-entrant tick must not duplicate the rebuild, got " + f.rebuilds);
        check(f.lifecycle.pendingConfirmCount() == 0, "a re-entrant tick must not resurrect pending entries");
    }

    private static void concurrentSubmitsAreConfinedToDrain() throws Exception {
        Fixture f = new Fixture();
        Set<Thread> drainThreads = ConcurrentHashMap.newKeySet();
        f.onAdd = () -> drainThreads.add(Thread.currentThread());
        int workers = 6;
        int keys = 120;
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            int base = w * keys;
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < keys; i++) {
                    f.lifecycle.submit("k" + (base + i));
                }
            });
            t.start();
            threads.add(t);
        }
        start.countDown();
        // tick() is a render-thread call: only submit() crosses threads. Draining from a second thread would
        // model something the game never does and would make the single-thread invariant below untestable.
        for (int i = 0; i < 400; i++) {
            f.lifecycle.tick();
            boolean alive = false;
            for (Thread t : threads) {
                if (!t.isAlive()) continue;
                alive = true;
                try {
                    t.join(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!alive) break;
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (int i = 0; i < 400 && f.lifecycle.confirmedCount() < workers * keys; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.confirmedCount() == workers * keys,
                "every submitted visual must be confirmed, got " + f.lifecycle.confirmedCount());
        check(drainThreads.size() == 1, "adds must run on a single (client) thread, saw " + drainThreads);
        check(f.adds.get() == workers * keys, "each key must be added once, got " + f.adds.get());
    }

    /**
     * T26-F1: a new block entity at the position of a removed one must not inherit the old visual. The fixture models
     * Flywheel's storage as a per-instance map, so a fresh key that was never visualised cannot be confirmed even though
     * its position was.
     */
    private static void replacedBlockEntityAtTheSamePositionIsNotConfirmed() {
        Fixture f = new Fixture();
        f.lifecycle.submit("wall[1]");
        f.lifecycle.tick();
        check(f.lifecycle.shouldSkipVanilla("wall[1]"), "the original block entity must be confirmed");

        // The block entity is replaced in place: the old instance is removed (isCurrent false, so it is swept) and the
        // new instance is a different key that Flywheel's storage does not know yet.
        f.stale.add("wall[1]");
        f.visuals.remove("wall[1]");
        f.lifecycle.tick();
        check(!f.lifecycle.shouldSkipVanilla("wall[2]"), "a replaced block entity must not be skipped before its visual exists");

        f.lifecycle.submit("wall[2]");
        f.lifecycle.tick();
        check(f.lifecycle.shouldSkipVanilla("wall[2]"), "the replacement is confirmed once its own visual exists");
        check(f.rebuilds.contains("wall[2]"), "confirming the replacement must rebuild its section");
        check(!f.lifecycle.shouldSkipVanilla("wall[1]"), "the removed block entity must never be skipped");
    }

    /** T26-F2: a departed block entity is dropped from the confirmed set without a rebuild and without a report. */
    private static void departedBlockEntityIsSweptWithoutRebuild() {
        Fixture f = new Fixture();
        f.lifecycle.submit("machine");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "the machine must be confirmed");

        f.stale.add("machine");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 0, "a departed block entity must be swept from the confirmed set");
        check(f.rebuilds.size() == 1, "sweeping a departed block entity must not request another rebuild, got " + f.rebuilds);
        check(f.reports.isEmpty(), "sweeping a departed block entity must be silent, got " + f.reports);
        check(!f.lifecycle.shouldSkipVanilla("machine"), "a departed block entity must never be skipped");
    }

    /** T26-F4: {@code recreateAll} can drop a visual while the storage object stays the same. */
    private static void visualLostToRecreateAllRestoresVanilla() {
        Fixture f = new Fixture();
        f.lifecycle.submit("press");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "the press must be confirmed");

        // Same storage identity, visual gone: what a failing factory during Storage.recreateAll looks like.
        f.visuals.remove("press");
        for (int i = 0; i < FlywheelVisualLifecycle.REVALIDATE_BATCH + 1 && f.lifecycle.confirmedCount() > 0; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.confirmedCount() == 0, "a lost visual must be released");
        check(!f.lifecycle.shouldSkipVanilla("press"), "vanilla must be restored for a block entity whose visual is gone");
        check(f.rebuilds.contains("press"), "restoring vanilla needs the section rebuilt");
        check(f.reports.size() == 1 && f.reports.get(0).contains("lost"),
                "the loss must be reported once, got " + f.reports);

        // The next compile re-submits and Flywheel creates the visual again: the block goes back to Flywheel.
        f.lifecycle.submit("press");
        f.lifecycle.tick();
        check(f.lifecycle.shouldSkipVanilla("press"), "a re-created visual must be confirmed again");
    }

    /** T26-F3: a rebuild request that throws must not escape {@code tick()}, which runs before the engine's guard. */
    private static void failingRebuildCallbackDoesNotEscapeTheTick() {
        Fixture f = new Fixture();
        f.onRebuild = () -> {
            throw new IllegalStateException("synthetic rebuild failure");
        };
        f.lifecycle.submit("saw");
        f.lifecycle.tick();
        check(f.reports.size() == 1 && f.reports.get(0).contains("could not request a section rebuild"),
                "a failing rebuild callback must be reported once, got " + f.reports);
        // The visual exists, so Flywheel draws the block; the failed rebuild only means its section still contains the
        // vanilla renderer as well, i.e. the block is drawn twice until that section is rebuilt for another reason.
        check(f.lifecycle.confirmedCount() <= 1, "a failed rebuild must not corrupt the confirmed set");

        // The guard must be released: the next tick runs normally and a later confirmation still works.
        f.onRebuild = () -> { };
        f.lifecycle.submit("saw");
        for (int i = 0; i < FlywheelVisualLifecycle.CONFIRM_TICKS + 2; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.shouldSkipVanilla("saw"), "the lifecycle must keep working after a failed tick");
    }

    /**
     * T26-F1: the lifecycle fixture keys its visuals, so it cannot tell an identity lookup from a positional one. This
     * reads the lookup the bridge really uses against the shipped Flywheel jar: if {@code Storage.visuals} ever became
     * unreachable, the bridge would silently fall back to {@code visualAtPos} and a replaced block entity could inherit
     * the previous visual. Failing here means the identity guarantee is gone, not merely untested.
     */
    private static void identityLookupResolvesOnTheShippedJar() throws Exception {
        Class<?> lookup = Class.forName("net.vulkanmod.compat.sable.flywheel.FlywheelBlockEntityBridge$StorageLookup");
        Method available = lookup.getDeclaredMethod("available");
        available.setAccessible(true);
        check(Boolean.TRUE.equals(available.invoke(null)),
                "the Flywheel visual storage lookup must resolve on the shipped jar");

        Field handle = lookup.getDeclaredField("VISUALS");
        handle.setAccessible(true);
        Field visuals = (Field) handle.get(null);
        check(visuals != null, "Storage.visuals must be reachable, otherwise the bridge confirms by position");
        check(visuals.getDeclaringClass().getName().equals("dev.engine_room.flywheel.impl.visualization.storage.Storage"),
                "the identity lookup must read Storage.visuals, got " + visuals.getDeclaringClass().getName());
        check(Map.class.isAssignableFrom(visuals.getType()),
                "Storage.visuals must be a Map, got " + visuals.getType().getName());

        // A real storage instance must expose that map through the bridge helper, empty until a visual is created.
        Method resolve = lookup.getDeclaredMethod("visuals", Object.class);
        resolve.setAccessible(true);
        Object storage = Class.forName("dev.engine_room.flywheel.impl.visualization.storage.BlockEntityStorage")
                .getDeclaredConstructor().newInstance();
        Object map = resolve.invoke(null, storage);
        check(map instanceof Map<?, ?>, "the bridge must read the identity map of a real BlockEntityStorage");
        check(((Map<?, ?>) map).isEmpty(), "a fresh BlockEntityStorage has no visuals");

        // The map's keys are block entity instances, so identity semantics depend on BlockEntity not overriding equality.
        Class<?> blockEntity = Class.forName("net.minecraft.world.level.block.entity.BlockEntity");
        check(blockEntity.getMethod("equals", Object.class).getDeclaringClass() == Object.class,
                "BlockEntity must keep identity equality, otherwise a visual cannot be found by its block entity");
        check(blockEntity.getMethod("hashCode").getDeclaringClass() == Object.class,
                "BlockEntity must keep identity hash codes, otherwise visualAtPos and visuals disagree");
    }

    /**
     * T29-F3: the positional fallback is gone. {@code visualAtPos} answers "is there a visual at this block position",
     * which is not the same question as "does the block entity I registered have a visual": on a same-position
     * replacement it confirms the predecessor (invisible or wrongly skipped block). The bridge must therefore depend on
     * the identity map alone, and when that map is unavailable keep vanilla for every block entity.
     */
    private static void positionalLookupPathIsGone() throws Exception {
        Class<?> lookup = Class.forName("net.vulkanmod.compat.sable.flywheel.FlywheelBlockEntityBridge$StorageLookup");
        for (Field field : lookup.getDeclaredFields()) {
            check(!field.getName().contains("VISUAL_AT_POS"),
                    "the bridge must not keep a positional visual lookup, found " + field.getName());
        }
        // Only the three identity lookups may remain; a positional visualAtPos lookup would show up as a fourth field.
        // (The outer bridge class is deliberately not loaded here: its static initialiser asks NeoForge's ModList.)
        int fields = lookup.getDeclaredFields().length;
        check(fields == 3, "the storage lookup must expose only blockEntities/getStorage/visuals, found " + fields);
    }

    /**
     * T29-F2: after a release the vanilla renderer is already gone from the section, so a refused rebuild means an
     * invisible block, not a doubly drawn one. The report has to say that, otherwise the operator has no way to tell a
     * cosmetic failure from a missing block.
     */
    private static void releaseRebuildFailureExplainsInvisibility() {
        Fixture f = new Fixture();
        f.lifecycle.submit("mixer");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "the mixer must be confirmed first");

        f.onRebuild = () -> {
            throw new IllegalStateException("synthetic rebuild failure");
        };
        f.visuals.remove("mixer");
        for (int i = 0; i < FlywheelVisualLifecycle.REVALIDATE_BATCH + 2 && f.lifecycle.confirmedCount() > 0; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.confirmedCount() == 0, "a lost visual must be released even when the rebuild fails");
        check(!f.lifecycle.shouldSkipVanilla("mixer"), "vanilla must be restored for the released block entity");
        check(f.reports.stream().anyMatch(report -> report.contains("stays invisible")),
                "a refused rebuild after a release must report that the block stays invisible, got " + f.reports);
    }

    private static final class Fixture {
        /** Keys that no longer belong to the current level; everything else is current. */
        final Set<String> stale = ConcurrentHashMap.newKeySet();
        /** Visuals that exist in Flywheel's storage, keyed the same way. */
        final Set<String> visuals = ConcurrentHashMap.newKeySet();
        final FlywheelVisualLifecycle<String> lifecycle;
        final List<String> rebuilds = new ArrayList<>();
        final List<String> reports = new ArrayList<>();
        final AtomicInteger adds = new AtomicInteger();
        /** Whether Flywheel's manager accepts the add (queue not torn down). */
        final AtomicBoolean accept = new AtomicBoolean(true);
        /** Whether the accepted add really produces a visual; {@code false} models a null factory result. */
        final AtomicBoolean createVisual = new AtomicBoolean(true);
        /** When set, the visual shows up only after the test puts it into {@link #visuals} itself. */
        final AtomicBoolean pendingVisual = new AtomicBoolean();
        /** Identity of the visual storage; replacing it models a resource reload / world change. */
        volatile Object storage = new Object();
        Runnable onAdd = () -> { };
        Runnable onRebuild = () -> { };

        Fixture() {
            this.lifecycle = new FlywheelVisualLifecycle<>(
                    key -> {
                        adds.incrementAndGet();
                        onAdd.run();
                        if (!accept.get()) {
                            return false;
                        }
                        if (createVisual.get() && !pendingVisual.get()) {
                            visuals.add(key);
                        }
                        return true;
                    },
                    key -> !stale.contains(key),
                    (ignoredStorage, key) -> visuals.contains(key),
                    () -> storage,
                    key -> {
                        rebuilds.add(key);
                        onRebuild.run();
                    },
                    reports::add);
        }
    }

    /**
     * t33: the confirmation window and the revalidation rotation are counted in {@link FlywheelVisualLifecycle#tick()}
     * calls, that is in client ticks — so they advance with no frame rendered at all, and they must not expire earlier
     * than the documented window.
     */
    private static void windowsAdvanceWithoutRenderFrames() {
        Fixture f = new Fixture();
        f.pendingVisual.set(true); // the add is accepted, but the factory creates nothing (a null visual)
        f.lifecycle.submit("frozen");
        for (int i = 0; i < FlywheelVisualLifecycle.CONFIRM_TICKS; i++) {
            f.lifecycle.tick();
        }
        check(f.lifecycle.pendingConfirmCount() == 1, "the window must not expire before CONFIRM_TICKS ticks");
        check(f.reports.isEmpty(), "nothing may be reported before the window is over, got " + f.reports);
        f.lifecycle.tick();
        check(f.lifecycle.pendingConfirmCount() == 0, "the window must expire on the tick after CONFIRM_TICKS");
        check(f.reports.size() == 1 && f.reports.get(0).contains("created none within"),
                "one report per expired key, got " + f.reports);

        // No render frame is involved anywhere: a plain tick still confirms a visual that exists by then.
        f.visuals.add("frozen");
        f.lifecycle.submit("frozen");
        f.lifecycle.tick();
        check(f.lifecycle.confirmedCount() == 1, "a plain tick must confirm a visual that exists");
    }

    /**
     * t33 regression: {@link FlywheelBlockEntityBridge#tick()} must be pumped by the client tick only. The render callback
     * used to call it as well, which made every window FPS-dependent and froze them while no frame was drawn.
     */
    private static void tickIsPumpedByTheClientTickOnly() throws Exception {
        Path root = Path.of("src/main/java/net/vulkanmod/compat/sable/flywheel");
        check(countCalls(Files.readString(root.resolve("VulkanFlywheelEngine.java"))) == 0,
                "the render callback must not pump the bridge");
        check(countCalls(Files.readString(root.resolve("VulkanFlywheelBootstrap.java"))) == 1,
                "the client tick must pump the bridge exactly once");
        int callers = 0;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (file.getFileName().toString().equals("FlywheelBlockEntityBridge.java")) continue;
                if (countCalls(Files.readString(file)) > 0) callers++;
            }
        }
        check(callers == 1, "exactly one class may pump the bridge, found " + callers);
    }

    /**
     * Regression: block entities with {@code canVisualize == true && skipVanillaRender == false} (such as Create
     * mechanical belt controllers) must still be queued to Flywheel while keeping their vanilla renderer.
     */
    private static void bridgeQueuesNonSkippingVisuals() throws Exception {
        String source = Files.readString(
                Path.of("src/main/java/net/vulkanmod/compat/sable/flywheel/FlywheelBlockEntityBridge.java"));
        check(source.contains("Flywheel.canVisualize(blockEntity)"),
                "bridge must check canVisualize before skipVanillaRender");
        check(source.contains("VISUAL_WITH_VANILLA.submit(blockEntity)"),
                "bridge must queue visual-with-vanilla block entities instead of dropping them");
        check(source.contains("VISUAL_WITH_VANILLA.drain()"),
                "bridge tick must drain visual-with-vanilla block entities");
        check(source.contains("VISUAL_WITH_VANILLA.clear()"),
                "bridge reset must clear visual-with-vanilla block entities");
    }

    /** Counts real call statements of the bridge pump, ignoring javadoc and line comments that only mention it. */
    private static int countCalls(String source) {
        int found = 0;
        for (String line : source.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue;
            if (trimmed.contains("FlywheelBlockEntityBridge.tick()")) found++;
        }
        return found;
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
