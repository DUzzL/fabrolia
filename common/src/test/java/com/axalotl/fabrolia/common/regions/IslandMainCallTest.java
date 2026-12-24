package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.utils.SyncItemPickup;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.parallelised.advancement.AdvancementOwnership;
import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import com.axalotl.fabrolia.common.utils.EffectMap;
import example.foreignmod.ForeignMod;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerLevel;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link IslandMainCall}: a real pool unit, a parked coordinator and Main's routed batch. */
@Isolated
final class IslandMainCallTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void mainMakesTheCallAndTheIslandGoesOnWithItsResultOrException() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            IllegalArgumentException refusal = ForeignMod.exception("the call fails");
            AtomicBoolean fenced = new AtomicBoolean();
            AtomicInteger answer = new AtomicInteger();
            AtomicReference<Throwable> caught = new AtomicReference<>();
            runUnits(f, List.of(() -> {
                answer.set(IslandMainCall.call("test call", () -> {
                    assertSame(f.main, Thread.currentThread());
                    fenced.set(f.runtime.currentThreadHoldsAllClaims() && FabroliaLocks.mainRunsForIsland());
                    return 42;
                }, () -> -1));
                try {
                    IslandMainCall.run("test call", () -> { throw refusal; });
                } catch (IllegalArgumentException thrown) {
                    caught.set(thrown);
                }
                assertSame(f.main, IslandMainCall.callNow("test call", Thread::currentThread));
            }));
            assertEquals(42, answer.get());
            assertTrue(fenced.get(), "Main holds every island and knows for whom it runs");
            assertSame(refusal, caught.get(), "the caller may catch it, as in vanilla");
            assertNull(f.pool.fatalFailureOrNull());
            assertFalse(FabroliaLocks.mainRunsForIsland());
        }
    }

    /** The mod's listener runs inside an effect tick, an item's consumption and the entity's own monitor. */
    @Test
    void mainNeedsNoneOfTheMonitorsOfTheParkedThread() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            EffectMap<String, Integer> effects = new EffectMap<>();
            SyncItemPickup.Guard item = new SyncItemPickup.Guard();
            Object entity = new Object();
            long takenBack = IslandCommands.MOD_CALLS_TAKEN_BACK.sum();
            AtomicBoolean consuming = new AtomicBoolean();
            Object shared = new Object();
            assertSame(shared, FabroliaLocks.tickLockOr(shared), "Main in its own tick");
            runUnits(f, List.of(() -> {
                assertSame(f.island.tickLock, FabroliaLocks.tickLockOr(shared), "no other island waits for it");
                effects.put("speed", 1);
                item.enterConsumption();
                synchronized (effects) {
                    synchronized (FabroliaLocks.entityLock(entity)) {
                        assertTrue(Thread.holdsLock(entity), "an island locks the entity itself");
                        IslandMainCall.run("test call", () -> {
                            effects.remove("speed");
                            effects.put("slowness", 2);
                            item.enterActivity();
                            consuming.set(item.consumingOnCurrentThread());
                            item.exitActivity();
                            synchronized (FabroliaLocks.entityLock(entity)) {
                                assertFalse(Thread.holdsLock(entity));
                                assertFalse(Thread.holdsLock(shared));
                                assertSame(FabroliaLocks.entityLock(entity), FabroliaLocks.tickLockOr(shared));
                            }
                        });
                    }
                }
                assertTrue(item.consumingOnCurrentThread());
                item.exitConsumption();
            }));
            assertEquals(Map.of("slowness", 2), effects);
            assertTrue(consuming.get(), "the same consumption, seen from Main");
            assertFalse(item.isLocked());
            assertEquals(takenBack, IslandCommands.MOD_CALLS_TAKEN_BACK.sum());
        }
    }

    @Test
    void aThreadThatCannotParkGoesOnAndMainMakesTheCallAfterTheTick() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            List<String> order = new CopyOnWriteArrayList<>();
            AtomicInteger answer = new AtomicInteger();
            runUnits(f, List.of(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                worker.commandStateInline = true;
                try {
                    answer.set(IslandMainCall.call("test call", () -> {
                        order.add(f.runtime.currentThreadHoldsAllClaims() ? "main, fenced" : "main");
                        return 42;
                    }, () -> -1));
                    IslandMainCall.run("test call", () -> { throw ForeignMod.exception("nobody catches it"); });
                    assertSame(worker, IslandMainCall.callNow("test call", Thread::currentThread),
                            "the caller cannot go on without the item that it takes");
                    order.add("island");
                } finally {
                    worker.commandStateInline = false;
                }
            }));
            assertEquals(-1, answer.get());
            f.pool.drainMainSafeAll(true);
            assertEquals(List.of("island", "main, fenced"), order);
            assertNull(f.pool.fatalFailureOrNull(), "a late exception is only logged");
        }
    }

    /** The mod synchronizes its listener. Main needs the claim of the second island, which waits there. */
    @Test
    void theCallWaitsForTheEndOfTheTickWhenAnotherIslandNeedsALockAroundIt() throws Exception {
        try (Fixture f = new Fixture(ServerLevel.class, 2, new long[]{1L << 20})) {
            f.pool.start();
            Object modLock = new Object();
            CountDownLatch locked = new CountDownLatch(1);
            AtomicReference<Thread> second = new AtomicReference<>();
            List<String> order = new CopyOnWriteArrayList<>();
            AtomicInteger answer = new AtomicInteger();
            long takenBack = IslandCommands.MOD_CALLS_TAKEN_BACK.sum();
            runUnits(f, List.of(() -> {
                synchronized (modLock) {
                    locked.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while ((second.get() == null || second.get().getState() != Thread.State.BLOCKED)
                            && System.nanoTime() < deadline) Thread.onSpinWait();
                    answer.set(IslandMainCall.call("test call", () -> order.add("main") ? 42 : 0, () -> -1));
                }
                order.add("first island");
            }, () -> {
                RegionPreparationRoutedCommandTest.await(locked, "the first island did not take the lock");
                second.set(Thread.currentThread());
                synchronized (modLock) {
                    order.add("second island");
                }
            }));
            assertEquals(-1, answer.get());
            assertEquals(takenBack + 1, IslandCommands.MOD_CALLS_TAKEN_BACK.sum());
            assertFalse(order.contains("main"));
            f.pool.drainMainSafeAll(true);
            assertEquals("main", order.getLast());
            assertEquals(3, order.size());
            assertNull(f.pool.fatalFailureOrNull());
        }
    }

    /** Nobody could go on any more: a stop that names the lock instead of a server that hangs. */
    @Test
    void aLockAroundTheCallThatMainItselfNeedsStopsWithItsName() throws Exception {
        boolean tripped = FabroliaConfig.asyncFailClosedTripped;
        try (Fixture f = new Fixture()) {
            f.pool.start();
            Object modLock = new Object();
            Throwable failure = null;
            try {
                runUnits(f, List.of(() -> {
                    synchronized (modLock) {
                        IslandMainCall.run("test call", () -> { synchronized (modLock) { Thread.onSpinWait(); } });
                    }
                }));
            } catch (Throwable thrown) {
                failure = thrown;
            }
            assertNotNull(failure);
            assertNotNull(f.pool.fatalFailureOrNull());
            String message = String.valueOf(f.pool.fatalFailureOrNull().getMessage());
            assertTrue(message.contains("waits for java.lang.Object@") && message.contains(f.main.getName()), message);
        } finally {
            FabroliaConfig.asyncFailClosedTripped = tripped;
        }
    }

    /** A mod builds in the area of another island, one call per block. */
    @Test
    void callsInARowShareOneFence() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            long leased = IslandCommands.LEASE_CMDS.sum();
            runUnits(f, List.of(() -> callOften(f, () -> {})));
            assertTrue(IslandCommands.LEASE_CMDS.sum() - leased > CALLS / 2);
            leased = IslandCommands.LEASE_CMDS.sum();
            runUnits(f, List.of(() -> assertEquals(1, IslandMainCall.<Integer>call("test call", () -> 1, () -> 0))));
            assertEquals(leased, IslandCommands.LEASE_CMDS.sum(), "a single call holds nobody longer than its fence");
        }
    }

    /** Main cannot end its claim, rebuild or save before that unit ends. */
    @Test
    void callsInARowShareOneFenceWhileMainWaitsForTheirIsland() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            long leased = IslandCommands.LEASE_CMDS.sum();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            assertTrue(f.pool.enqueueUnit(() -> RegionPreparationRoutedCommandTest.islandUnit(
                    f, f.island, 9_000L, failure, done, () -> {
                        entered.countDown();
                        callOften(f, () -> {});
                    })));
            RegionPreparationRoutedCommandTest.await(entered, "the unit did not start");
            IslandCommands.mainClaim(f.island);
            try {
                assertNull(failure.get());
                assertTrue(IslandCommands.LEASE_CMDS.sum() - leased > CALLS / 2);
            } finally {
                IslandCommands.mainRelease(f.island);
            }
        }
    }

    /** As {@link #aLockAroundTheCallThatMainItselfNeedsStopsWithItsName}, for a later call of the row. */
    @Test
    void aLockThatMainNeedsBetweenCallsInARowStopsWithItsNameToo() throws Exception {
        boolean tripped = FabroliaConfig.asyncFailClosedTripped;
        try (Fixture f = new Fixture()) {
            f.pool.start();
            Object modLock = new Object();
            Throwable failure = null;
            try {
                runUnits(f, List.of(() -> {
                    synchronized (modLock) {
                        callOften(f, () -> {
                            if (TestUnsafe.getUnchecked(IslandCommands.class, null, "LEASE") == null) return;
                            synchronized (modLock) { Thread.onSpinWait(); }
                        });
                    }
                }));
            } catch (Throwable thrown) {
                failure = thrown;
            }
            assertNotNull(failure);
            assertNotNull(f.pool.fatalFailureOrNull());
            String message = String.valueOf(f.pool.fatalFailureOrNull().getMessage());
            assertTrue(message.contains("waits for java.lang.Object@") && message.contains(f.main.getName()), message);
        } finally {
            FabroliaConfig.asyncFailClosedTripped = tripped;
        }
    }

    private static final int CALLS = 2_000;

    private static void callOften(Fixture f, Runnable body) {
        for (int i = 0; i < CALLS; i++) {
            int number = i;
            assertEquals(number, IslandMainCall.<Integer>call("test call", () -> {
                assertSame(f.main, Thread.currentThread());
                assertTrue(f.runtime.currentThreadHoldsAllClaims());
                body.run();
                return number;
            }, () -> -1));
        }
    }

    /**
     * A mod awards an advancement in its end-of-tick handler, in the tick of another player's island or on a
     * thread of its own.
     */
    @Test
    void anAdvancementChangeOffItsOwnerRunsWhileNoIslandTicks() throws Exception {
        Field asyncLive = TestUnsafe.field(RegionScheduler.class, "asyncLive");
        boolean live = asyncLive.getBoolean(null);
        try (Fixture f = new Fixture()) {
            f.pool.start();
            asyncLive.setBoolean(null, true);
            List<Boolean> quiescent = new CopyOnWriteArrayList<>();
            Runnable change = () -> AdvancementOwnership.runQuiescent("reload", () -> quiescent.add(
                    Thread.currentThread() == f.main && AdvancementOwnership.quiescentContext()));
            assertFalse(AdvancementOwnership.quiescentContext());
            change.run();
            assertFalse(IslandCommands.fenceWindowHeld(), "Main's handler gives the fence back");
            runUnits(f, List.of(change));
            assertEquals(List.of(true, true), quiescent);

            assertNull(onModThread(f, change));
            assertEquals(List.of(true, true, true), quiescent, "the thread waits for the server thread");
        } finally {
            asyncLive.setBoolean(null, live);
        }
    }

    /** A teleport or respawn on a mod's thread is Main's; the mod gets its result or exception, as in vanilla. */
    @Test
    void aCallOnAModsOwnThreadRunsOnMain() throws Exception {
        try (Fixture f = new Fixture()) {
            f.pool.start();
            AtomicInteger answer = new AtomicInteger();
            assertNull(onModThread(f, () -> {
                assertTrue(IslandMainCall.besideMain());
                assertFalse(IslandMainCall.inIslandTick());
                answer.set(IslandMainCall.call("test call", () -> {
                    assertSame(f.main, Thread.currentThread());
                    return 42;
                }, () -> -1));
            }));
            assertEquals(42, answer.get());
            IllegalArgumentException refusal = ForeignMod.exception("the call fails");
            assertSame(refusal, onModThread(f, () -> IslandMainCall.run("test call", () -> { throw refusal; })));

            // The fixture's close puts this back.
            TestUnsafe.field(RegionScheduler.class, "active").setBoolean(null, false);
            AtomicReference<Thread> ran = new AtomicReference<>();
            Thread stopping = new Thread(() -> IslandMainCall.run("test call", () -> ran.set(Thread.currentThread())));
            stopping.start();
            stopping.join(5_000L);
            assertSame(stopping, ran.get(), "without islands it is vanilla's call");
        }
    }

    /** Fabrolia's own mistake: a region worker outside an island's tick owns no player. */
    @Test
    void aWorkerWithoutAnIslandMayNotChangeAdvancements() throws Exception {
        try (Fixture f = new Fixture()) {
            AtomicReference<Throwable> refused = new AtomicReference<>();
            AtomicBoolean entered = new AtomicBoolean();
            Field asyncLive = TestUnsafe.field(RegionScheduler.class, "asyncLive");
            boolean live = asyncLive.getBoolean(null);
            asyncLive.setBoolean(null, false);
            try {
                Thread worker = new RegionWorkerThread(() -> {
                    try {
                        AdvancementOwnership.runQuiescent("reload", () -> entered.set(true));
                    } catch (IllegalStateException thrown) {
                        refused.set(thrown);
                    }
                }, "worker without an island");
                worker.start();
                worker.join(5_000L);
            } finally {
                asyncLive.setBoolean(null, live);
            }
            assertNotNull(refused.get());
            assertFalse(entered.get(), "vanilla is not entered there");
        }
    }

    /** Runs {@code body} on a plain thread of a running server while this thread is Main; its exception or null. */
    static Throwable onModThread(Fixture f, Runnable body) throws Exception {
        TestUnsafe.field(net.minecraft.server.MinecraftServer.class, "running").setBoolean(f.server, true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        }, "a mod's thread");
        thread.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.isAlive()) {
            for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
            assertTrue(System.nanoTime() < deadline, "the mod's thread did not get its answer");
            thread.join(1L);
        }
        return failure.get();
    }

    @Test
    void offAWorkerTheCallIsVanillas() {
        assertEquals(42, IslandMainCall.<Integer>call("test call", () -> 42, () -> -1));
        assertFalse(IslandMainCall.inIslandTick());
        assertNull(IslandMainCall.runningIsland());
    }

    /** One unit per body, the first on the fixture's own island, while this thread is Main. */
    static void runUnits(Fixture f, List<Runnable> bodies) {
        runUnits(f, bodies, () -> {
            for (TickTask task; (task = f.tasks.poll()) != null;) task.run();
        });
    }

    /** With something else for Main to do than its tasks, such as a wait of its own. */
    static void runUnits(Fixture f, List<Runnable> bodies, Runnable main) {
        CountDownLatch done = new CountDownLatch(bodies.size());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < bodies.size(); i++) {
            IslandRegistry.PIsland island = i == 0 ? f.island : f.extra.get(i - 1);
            Runnable body = bodies.get(i);
            assertTrue(f.pool.enqueueUnit(() -> RegionPreparationRoutedCommandTest.islandUnit(
                    f, island, 9_000L, failure, done, body)));
        }
        // Only a hang takes this long: on slow cores two islands that take turns need seconds.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            while (!done.await(1, TimeUnit.MILLISECONDS)) {
                main.run();
                assertTrue(System.nanoTime() < deadline, "the units did not complete");
            }
        } catch (InterruptedException stopped) {
            throw new AssertionError(stopped);
        }
        if (failure.get() != null) throw new AssertionError("island unit failed", failure.get());
    }
}
