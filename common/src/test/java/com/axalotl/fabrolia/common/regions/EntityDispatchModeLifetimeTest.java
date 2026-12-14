package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.SharedConstants;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real dispatch planner and ready consumer for queue-only dispatches.
 */
final class EntityDispatchModeLifetimeTest {
    private enum Step { QUEUE, HELP, PRE, POST }

    @Test
    void queueOnlyDispatchDoesNotGainAnEntityBodyWhenDesiredModeTurnsOn() throws Exception {
        try (Fixture fixture = new Fixture()) {
            FabroliaConfig.regionEventScheduler = false;
            fixture.enqueueQueueBody();
            CompletableFuture<Void> queueOnly = fixture.dispatch();
            FabroliaConfig.regionEventScheduler = true;
            fixture.drainWorker();
            fixture.healAndDrain();

            assertTrue(queueOnly.isDone());
            queueOnly.join();
            assertEquals(List.of(Step.QUEUE), fixture.entered);
            assertTrue(fixture.region.entityEpoch < fixture.domain.epoch);
            assertTrue(fixture.region.hasSealedDone(fixture.domain.epoch));
            fixture.assertNoLeakedWork();
        }
    }

    @Test
    void queueOnlyGroupRequeuesWhenItsNormalTaskAdmitsALateHelper() throws Exception {
        try (Fixture fixture = new Fixture()) {
            long epoch = fixture.domain.epoch;
            fixture.enqueueQueueBody(() -> assertTrue(RegionScheduler.enqueueHelpTask(
                    fixture.region, () -> {
                        assertFalse(fixture.region.hasSealedDone(epoch),
                                "the late helper ran after the dispatch sealed");
                        fixture.entered.add(Step.HELP);
                    })));
            CompletableFuture<Void> queueJoin = fixture.dispatch();
            CompletableFuture<Void> observed = queueJoin.thenRun(() -> {
                assertEquals(List.of(Step.QUEUE, Step.HELP), fixture.entered,
                        "the queue join did not wait for both bodies");
                assertTrue(fixture.region.hasSealedDone(epoch),
                        "the queue join completed without its region seal");
            });

            fixture.runWorker(() -> {
                // Pick the accepted group before any READY consumer can drain its FIFO.
                assertTrue(RegionScheduler.workerHelpBarrierDependenciesOnce());
                // The helper arrived after the group's help drain. Even if the
                // retry path has already helped READY, the first pass could not seal.
                assertFalse(queueJoin.isDone(), "the first group pass dropped its unsealed member");
                assertTrue(RegionScheduler.workerHelpBarrierDependenciesOnce(),
                        "the unsealed member's group was not re-queued");
            });

            assertTrue(observed.isDone(), "the retried group did not complete its queue join");
            observed.join();
            fixture.drainWorker();
            assertEquals(List.of(Step.QUEUE, Step.HELP), fixture.entered);
            fixture.assertNoLeakedWork();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final RegionWorkerPool pool = new RegionWorkerPool(1);
        final EpochDomain domain = new EpochDomain();
        final TestLevel level;
        final RegionizedServer runtime;
        final ThreadedRegionizer regionizer;
        final Region region;
        final List<Step> entered = new ArrayList<>();
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousPool;
        final Object previousActive;
        final Object previousOrphanFailure;
        final Object previousHook;
        final Object previousLastHeal;
        final Object previousHealInterval;
        final boolean previousEventScheduler = FabroliaConfig.regionEventScheduler;
        final boolean previousRegionThreading = FabroliaConfig.enableRegionThreading;
        Thread worker;
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) get(sun.misc.Unsafe.class, null, "theUnsafe");
            level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            level.rate = new ServerTickRateManager(null);
            level.chunkSource = (ServerChunkCache) unsafe.allocateInstance(ServerChunkCache.class);
            // getDistanceManager is a field read; the empty entity set never
            // dereferences its result. No chunks, tickets or entities are mocked.
            set(ServerChunkCache.class, level.chunkSource, "chunkMap",
                    unsafe.allocateInstance(ChunkMap.class));
            runtime = (RegionizedServer) unsafe.allocateInstance(RegionizedServer.class);
            domain.epoch = 8L;
            regionizer = new ThreadedRegionizer(level, new RegionGrid(3));
            regionizer.owner = runtime;
            set(RegionizedServer.class, runtime, "level", level);
            set(RegionizedServer.class, runtime, "globalDomain", domain);
            set(RegionizedServer.class, runtime, "regionizer", regionizer);
            set(RegionizedServer.class, runtime, "queueOnlyEntityEpoch", Long.MIN_VALUE);
            region = regionizer.regionForGridKey(0L);

            previousPool = get(RegionScheduler.class, null, "pool");
            previousActive = get(RegionScheduler.class, null, "active");
            previousOrphanFailure = get(RegionScheduler.class, null, "orphanFatalFailure");
            previousHook = get(RegionTickHooks.class, null, "hook");
            previousLastHeal = get(RegionScheduler.class, null, "lastHealNanos");
            previousHealInterval = get(RegionScheduler.class, null, "healIntervalNanos");
            levels = (Map<ServerLevel, RegionizedServer>) get(RegionScheduler.class, null, "PER_LEVEL");
            set(RegionWorkerPool.class, pool, "running", true);
            set(RegionWorkerPool.class, pool, "accepting", true);
            set(RegionScheduler.class, null, "pool", pool);
            set(RegionScheduler.class, null, "active", true);
            set(RegionScheduler.class, null, "orphanFatalFailure", null);
            levels.put(level, runtime);
            FabroliaConfig.regionEventScheduler = true;
            FabroliaConfig.enableRegionThreading = true;
            RegionTickHooks.register(new RegionTickHooks.Hook() {
                @Override
                public void preEntityTick(Region current) {
                    assertOwned(current);
                    entered.add(Step.PRE);
                }

                @Override
                public void postEntityTick(Region current) {
                    assertOwned(current);
                    entered.add(Step.POST);
                }
            });
        }

        void assertOwned(Region current) {
            assertSame(region, current);
            RegionWorkerThread currentWorker = (RegionWorkerThread) Thread.currentThread();
            assertSame(currentWorker, current.currentWorker());
            assertSame(current, currentWorker.currentRegion);
        }

        void enqueueQueueBody() {
            enqueueQueueBody(() -> {});
        }

        void enqueueQueueBody(Runnable afterQueueEntry) {
            assertTrue(RegionScheduler.enqueueRegionTask(region, () -> {
                assertOwned(region);
                entered.add(Step.QUEUE);
                afterQueueEntry.run();
            }));
        }

        CompletableFuture<Void> dispatch() {
            List<Region> members = regionizer.snapshotAtEntityDispatchCut(domain);
            CompletableFuture<Void> result = runtime.dispatchEntityPhase(domain, members);
            assertTrue(domain.entityDispatchPublication.isAccepted());
            return result;
        }

        void drainWorker() throws Exception {
            runWorker(() -> {
                RegionWorkerThread current = (RegionWorkerThread) Thread.currentThread();
                for (int step = 0; step < 32; step++) {
                    if (!pool.workOnce(current, false)) return;
                }
                throw new AssertionError("dispatch lanes did not settle in 32 steps");
            });
        }

        void runWorker(Runnable body) throws Exception {
            startWorker(body);
            joinWorker();
        }

        void startWorker(Runnable body) {
            workerFailure.set(null);
            worker = new RegionWorkerThread(body, "dispatch-mode-lifetime");
            worker.setDaemon(true);
            worker.setUncaughtExceptionHandler((thread, thrown) -> workerFailure.set(thrown));
            worker.start();
        }

        void joinWorker() throws Exception {
            worker.join(5_000L);
            assertFalse(worker.isAlive(), "dispatch consumer did not finish");
            if (workerFailure.get() != null) throw new AssertionError(workerFailure.get());
        }

        void healAndDrain() throws Exception {
            // Admit the real Main-side healer without wall-clock sleeps. This
            // changes cadence only, never a dispatch/body/completion receipt.
            set(RegionScheduler.class, null, "lastHealNanos", System.nanoTime() - 1_000_000_000L);
            RegionScheduler.healColorGate();
            drainWorker();
        }

        void assertNoLeakedWork() {
            assertNull(region.currentWorker());
            assertEquals(0, region.activeClaimTransactions());
            assertTrue(region.queue().isEmpty());
            assertTrue(region.helpQueue.isEmpty());
            assertEquals(0, domain.entityDispatchPublication.readyReceiptCount());
            assertNull(pool.fatalFailureOrNull());
        }

        @Override
        public void close() throws Exception {
            try {
                Throwable cleanup = pool.fatalFailureOrNull();
                if (cleanup == null) cleanup = new IllegalStateException("fixture teardown");
                pool.publishFatalFailure(cleanup);
                if (worker != null && worker.isAlive()) {
                    worker.interrupt();
                    worker.join(5_000L);
                    assertFalse(worker.isAlive(), "dispatch worker survived failure cleanup");
                }
                if (!pool.isTerminated()) {
                    for (Region current : regionizer.snapshot()) {
                        RegionScheduler.cancelFailedGenerationRegionQueues(pool, current, cleanup);
                    }
                    try {
                        pool.stop(() -> {});
                    } catch (Throwable failure) {
                        if (failure != cleanup) throw failure;
                    }
                }
            } finally {
                levels.remove(level, runtime);
                set(RegionScheduler.class, null, "pool", previousPool);
                set(RegionScheduler.class, null, "active", previousActive);
                set(RegionScheduler.class, null, "orphanFatalFailure", previousOrphanFailure);
                set(RegionScheduler.class, null, "lastHealNanos", previousLastHeal);
                set(RegionScheduler.class, null, "healIntervalNanos", previousHealInterval);
                set(RegionTickHooks.class, null, "hook", previousHook);
                FabroliaConfig.regionEventScheduler = previousEventScheduler;
                FabroliaConfig.enableRegionThreading = previousRegionThreading;
            }
        }
    }

    /** Only world accessors reached by the real empty-entity body are supplied. */
    private static final class TestLevel extends ServerLevel {
        ServerTickRateManager rate;
        ServerChunkCache chunkSource;

        private TestLevel() {
            super(null, null, null, null, null, null, null, false);
            throw new AssertionError("allocated via Unsafe");
        }

        @Override public ServerTickRateManager tickRateManager() { return rate; }
        @Override public ServerChunkCache getChunkSource() { return chunkSource; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
    }

    private static Object get(Class<?> owner, Object target, String name)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Class<?> owner, Object target, String name, Object value)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
