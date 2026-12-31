package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.server.ReentrantBlockableEventLoopAccessor;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.TickTask;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.EntityTickList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.allocate;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;

/** Exercises autonomous island units across a queue join and resume on real pool workers. */
@Isolated
@Timeout(15)
final class IslandUnitContinuationTest {
    private static final long INITIAL_TICK = 41L;
    private static final ChunkPos FIRST_CHUNK = ChunkPos.ZERO;
    private static final ChunkPos NEIGHBOR_CHUNK = new ChunkPos(8, 0);
    private static final ChunkPos OTHER_CHUNK = new ChunkPos(32, 0);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void waitingMainTicksTheReleasedIslandBeforeItsNextTurn() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            var server = allocate(WaitingServer.class);
            var tasks = new ConcurrentLinkedQueue<TickTask>();
            field(BlockableEventLoop.class, "pendingRunnables").set(server, tasks);
            field(MinecraftServer.class, "serverThread").set(server, Thread.currentThread());
            field(MinecraftServer.class, "tickRateManager").set(server, f.level.rate);
            field(MinecraftServer.class, "levels").set(server, Map.of(Level.OVERWORLD, f.level));
            field(ServerLevel.class, "server").set(f.level, server);
            var item = f.item(1, FIRST_CHUNK);
            List<Thread> ticks = new ArrayList<>();
            item.mainTick = () -> ticks.add(Thread.currentThread());
            f.memberSuccess = () -> RegionScheduler.queueMainSyncTick(item);
            MinecraftServer previous = RegionScheduler.getServer();
            field(RegionScheduler.class, "server").set(null, server);
            try {
                f.releaseMember.countDown();
                f.awaitDone(f.submit(f.island));
                RconCommandFenceScopeTest.runTopLevelMainWait(server, () -> tasks.forEach(TickTask::run));
                assertEquals(List.of(Thread.currentThread()), ticks,
                        "waiting for the overdue drain would batch this turn with the next one");
            } finally {
                try {
                    RegionScheduler.drainMainSyncTicks();
                } finally {
                    field(RegionScheduler.class, "server").set(null, previous);
                }
            }
        }
    }

    private static final class WaitingServer extends DedicatedServer implements ReentrantBlockableEventLoopAccessor {
        private WaitingServer() { super(null, null, null, null, null, null, null, null, null, null); }
        @Override public int fabrolia$getReentrantCount() { return 1; }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void oneWorkerYieldsAndCommitsOnlyTheOriginalTickAfterARepeatedCompletion(boolean parallel) throws Exception {
        try (Fixture f = new Fixture(1, parallel)) {
            Region first = f.addItem(1, FIRST_CHUNK);
            var receipt = f.submit(f.island);
            f.awaitSuspended(receipt);
            assertFalse(IslandCommands.tryMainClaim(f.island), "only physical ownership was suspended");
            assertFalse(f.island.tryClaimAutonomousWork(), "the logical claim still excludes new units");
            assertTrue(f.level.tickVisits.isEmpty(), "entities cannot tick before the member queue joins");
            var barrier = f.island.domain.islandEntityQueueBarrier;
            assertNotNull(barrier);
            assertFalse(barrier.isDone());

            f.releaseMember.countDown();
            f.awaitDone(receipt);
            assertFalse(barrier.complete(null), "the joined barrier was already terminal");
            f.pool.stop();
            assertEquals(IslandTickUnit.AttemptOutcome.ADVANCED, receipt.outcome());
            assertEquals(INITIAL_TICK, receipt.fromLogicalTick());
            assertEquals(INITIAL_TICK + 1, receipt.toLogicalTick());
            assertEquals(INITIAL_TICK + 1, f.island.logicalTick);
            assertEquals(1, f.island.unitsCompleted);
            assertEquals(List.of(new TickVisit(1, INITIAL_TICK + 1, first)), List.copyOf(f.level.tickVisits),
                    "the joined unit must tick its entity exactly once");
            assertTrue(f.island.tryClaimAutonomousWork(), "the completed tick released the claim");
            f.island.unitClaim.set(false);
        }
    }

    /** {@link AfterIslandTick}: C2ME takes a chunk apart only after the tick that may still be at work in it. */
    @Test
    void foreignWorkWaitsForTheTickThatRunsNow() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            long chunk = NEIGHBOR_CHUNK.pack();
            assertNull(AfterIslandTick.at(f.level, chunk), "no tick runs");
            var receipt = f.submit(f.island);
            f.awaitSuspended(receipt);
            assertNotNull(AfterIslandTick.at(f.level, chunk), "between two slices the tick is not over");
            assertNull(AfterIslandTick.at(f.level, OTHER_CHUNK.pack()), "the tick of another island");
            assertNull(AfterIslandTick.at(f.level, new ChunkPos(400, 400).pack()), "nobody's chunk");
            var end = f.island.afterTick.whenOver(f.island.unitClaim);
            assertFalse(end.isDone());

            f.releaseMember.countDown();
            f.awaitDone(receipt);
            end.get(5, SECONDS);
            assertNull(AfterIslandTick.at(f.level, chunk));
        }
    }

    @Test
    void aReleasedTickCannotWakeTheNextTicksTeardown() throws Exception {
        try (Fixture f = new Fixture(2, false)) {
            var first = f.submit(f.island);
            f.awaitSuspended(first);
            var released = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            // Pause the predecessor at its first notification, after it has let go of the claim.
            var waiting = new ConcurrentLinkedQueue<CompletableFuture<Void>>();
            field(AfterIslandTick.class, "waiting").set(f.island.afterTick, waiting);
            waiting.add(new CompletableFuture<>() {
                @Override public CompletableFuture<Void> completeAsync(java.util.function.Supplier<? extends Void> done) {
                    released.countDown();
                    RegionPreparationRoutedCommandTest.await(finish, "predecessor could not finish");
                    return super.completeAsync(done);
                }
            });
            var secondEntered = new CountDownLatch(1);
            var letSecondEnd = new CountDownLatch(1);
            try {
                f.releaseMember.countDown();
                assertTrue(released.await(5, SECONDS));
                f.level.chunks.head = () -> {
                    secondEntered.countDown();
                    RegionPreparationRoutedCommandTest.await(letSecondEnd, "successor could not end");
                };
                var second = f.submit(f.island);
                assertTrue(secondEntered.await(5, SECONDS));
                var teardown = f.island.afterTick.whenOver(f.island.unitClaim);
                finish.countDown();
                f.awaitDone(first);
                assertThrows(TimeoutException.class, () -> teardown.get(200, TimeUnit.MILLISECONDS),
                        "the successor still owns the chunk");
                letSecondEnd.countDown();
                f.awaitDone(second);
                teardown.get(5, SECONDS);
            } finally {
                finish.countDown();
                letSecondEnd.countDown();
            }
        }
    }

    @Test
    void anIslandThatWaitsForAChunkEndsTheWaitOfOthers() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            f.memberSuccess = () -> {
                // The chunk is ready only when the work that takes it apart stopped waiting for this tick.
                var chunk = f.island.afterTick.whenOver(f.island.unitClaim).orTimeout(5, SECONDS);
                ChunkBridgeWait.await(chunk, () -> null, true, () -> "[test]", () -> {});
                assertFalse(chunk.isCompletedExceptionally(), "the island's own wait did not end the other one");
            };
            f.releaseMember.countDown();
            f.awaitDone(f.submit(f.island));
        }
    }

    /** {@link OwedLight}: as in vanilla, where light changes between two ticks. */
    @Test
    void theLightEngineHearsOfATicksChangesBeforeTheNextTickCanStart() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            BlockPos lamp = FIRST_CHUNK.getBlockAt(3, 70, 4);
            var engine = OwedLightTest.Engine.create();
            f.level.chunks.light = engine;
            Runnable head = f.level.chunks.head;
            f.level.chunks.head = () -> {
                assertTrue(OwedLight.checkLater(f.level, lamp));
                head.run();
            };
            f.memberSuccess = () -> {
                assertTrue(OwedLight.sectionLater(f.level, lamp, false));
                assertTrue(engine.heard.isEmpty(), "in the middle of the tick");
            };
            engine.onHearing = () -> {
                assertEquals(INITIAL_TICK, f.island.logicalTick, "the next tick may start");
                assertTrue(f.island.unitClaim.get());
            };
            f.releaseMember.countDown();
            f.awaitDone(f.submit(f.island));
            assertEquals(3, engine.heard.size());
            assertEquals("start", engine.heard.getLast());
        }
    }

    @Test
    void bridgeWakeDoesNotRecycleARefusedDowngrade() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            var engine = OwedLightTest.Engine.create();
            f.level.chunks.light = engine;
            var receipt = f.submit(f.island);
            f.awaitSuspended(receipt);
            var main = new ConcurrentLinkedQueue<Runnable>();
            var order = new ArrayList<Long>();
            for (long key : List.of(FIRST_CHUNK.pack(), NEIGHBOR_CHUNK.pack())) {
                var wake = new AtomicReference<Runnable>();
                main.add(new AfterIslandTick.Teardown(f.level, key, wake::set, () -> false, () -> {
                    assertTrue(IslandCommands.mainHolds(f.island));
                    assertFalse(f.island.tryClaimAutonomousWork());
                    order.add(key);
                }, failure -> fail("contention is not cancellation", failure), main::add));
            }
            int callbacks = 0;
            try {
                for (int pump = 0; pump < 256 && !main.isEmpty(); pump++) {
                    f.island.afterTick.end(null);
                    main.remove().run();
                    callbacks++;
                }
                f.island.afterTick.end(null);
                assertEquals(2, callbacks, "a refused downgrade must remain asleep until the owner releases");
                assertTrue(main.isEmpty());
                assertTrue(order.isEmpty());
            } finally {
                f.releaseMember.countDown();
                f.awaitDone(receipt);
            }
            assertTrue(f.island.tryClaimAutonomousWork());
            main.remove().run();
            assertTrue(main.isEmpty(), "the second chunk cannot pass the re-parked head");
            f.island.releaseClaim();
            while (!main.isEmpty()) main.remove().run();
            assertTrue(order.isEmpty(), "the earlier light wait cannot cover this claim");
            engine.done.complete(null);
            while (!main.isEmpty()) main.remove().run();
            assertEquals(List.of(FIRST_CHUNK.pack(), NEIGHBOR_CHUNK.pack()), order);
            assertFalse(f.island.unitClaim.get());
        }
    }

    @Test
    void aTimedOutLightWaitDoesNotAllowTeardownOrWakeItsSuccessor() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            var engine = OwedLightTest.Engine.create();
            f.level.chunks.light = engine;
            assertTrue(f.island.tryClaimAutonomousWork());
            long chunk = FIRST_CHUNK.pack();
            AfterIslandTick.at(f.level, chunk).get(5, SECONDS);
            var wake = new AtomicReference<Runnable>();
            var main = new ConcurrentLinkedQueue<Runnable>();
            var saves = new ArrayList<Boolean>();
            new AfterIslandTick.Teardown(f.level, chunk, wake::set, () -> false,
                    () -> saves.add(IslandCommands.mainHolds(f.island)), failure -> fail(failure), main::add).run();
            assertTrue(saves.isEmpty());
            f.island.noteClaim("the server thread has the island, not a tick");
            assertNull(AfterIslandTick.at(f.level, chunk));
            f.island.clearClaim();
            f.island.releaseClaim();
            assertTrue(f.island.tryClaimAutonomousWork());
            main.remove().run();
            assertTrue(saves.isEmpty());
            assertTrue(main.isEmpty());
            f.island.releaseClaim();
            assertTrue(saves.isEmpty());
            f.island.light.addBlock(FIRST_CHUNK.getBlockAt(3, 70, 4).asLong(), 10);
            f.island.light.handOver(f.runtime);
            assertTrue(OwedLight.tellOfChunk(f.level, chunk), "another observer consumes the sent marker");
            main.remove().run();
            assertTrue(saves.isEmpty());
            engine.done.complete(null);
            engine.done = new CompletableFuture<>();
            f.island.light.addBlock(FIRST_CHUNK.getBlockAt(4, 70, 4).asLong(), 11);
            f.island.light.handOver(f.runtime);
            assertTrue(OwedLight.tellOfChunk(f.level, chunk));
            main.remove().run();
            assertTrue(saves.isEmpty(), "the second submission overtook the first barrier");
            assertTrue(main.isEmpty());
            engine.done.complete(null);
            engine.done = new CompletableFuture<>();
            var direct = FIRST_CHUNK.getBlockAt(5, 70, 4);
            engine.checkBlock(direct);
            OwedLight.submitted(f.level, direct);
            main.remove().run();
            assertTrue(saves.isEmpty(), "a direct light check arrived between ticks");
            engine.done.complete(null);
            main.remove().run();
            assertEquals(List.of(true), saves);
            assertNull(wake.get());
            assertTrue(f.runtime.islandRegistry.teardownLights.isEmpty());
        }
    }

    @Test
    void reticketReleasesTheHolderBeforeTheIslandCanFinishItsChunkLoad() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            assertTrue(f.island.tryClaimAutonomousWork());
            var wake = new AtomicReference<Runnable>();
            var main = new ConcurrentLinkedQueue<Runnable>();
            var renewed = new java.util.concurrent.atomic.AtomicBoolean();
            var failures = new ArrayList<Throwable>();
            new AfterIslandTick.Teardown(f.level, FIRST_CHUNK.pack(), wake::set, renewed::get,
                    () -> fail("renewed chunk unloaded"), failures::add, main::add).run();
            renewed.set(true);
            var notice = wake.get();
            notice.run();
            main.remove().run();
            assertTrue(f.island.unitClaim.get());
            assertNull(wake.get());
            assertInstanceOf(java.util.concurrent.CancellationException.class, failures.getFirst());
            f.island.releaseClaim();
            notice.run();
            while (!main.isEmpty()) main.remove().run();
            assertEquals(1, failures.size());
        }
    }

    @Test
    void lateLightWorkIsJoinedBeforeTheSameDowngradeRuns() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            var engine = OwedLightTest.Engine.create();
            f.level.chunks.light = engine;
            var wake = new AtomicReference<Runnable>();
            var main = new ConcurrentLinkedQueue<Runnable>();
            var saves = new ArrayList<Boolean>();
            var lamp = FIRST_CHUNK.getBlockAt(3, 70, 4);
            f.island.light.addBlock(lamp.asLong(), 10);
            new AfterIslandTick.Teardown(f.level, FIRST_CHUNK.pack(), wake::set, () -> false,
                    () -> saves.add(IslandCommands.mainHolds(f.island)), failure -> fail(failure), main::add).run();
            assertTrue(saves.isEmpty());
            assertFalse(f.island.unitClaim.get());
            assertTrue(main.isEmpty());
            engine.done.complete(null);
            while (!main.isEmpty()) main.remove().run();
            assertEquals(List.of(true), saves);
            assertNull(wake.get());
        }
    }

    @Test
    void aFatalAtTeardownAdmissionSignalsTheObserverBeforeItPropagates() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            var failure = new AssertionError("peer tick failed");
            assertSame(failure, f.pool.publishAndSelectFatal(failure));
            var notified = new ArrayList<Throwable>();
            var wake = new AtomicReference<Runnable>();
            var main = new ConcurrentLinkedQueue<Runnable>();
            assertSame(failure, assertThrows(AssertionError.class, () ->
                    new AfterIslandTick.Teardown(f.level, FIRST_CHUNK.pack(), wake::set, () -> false,
                            () -> fail("the teardown must not start"), notified::add, main::add).run()));
            assertEquals(List.of(failure), notified);
            assertFalse(f.island.unitClaim.get(), "fatal admission released the claim");
        }
    }

    @Test
    void ordinarySubmissionFromAnExactTurnDoesNotEnterOrReserveTheTick() throws Exception {
        try (Fixture f = new Fixture(1, false)) {
            f.pool.pauseExactTurnAndAwait(() -> {});
            try {
                var ordinary = IslandTickUnit.submitUnit(f.runtime, f.other);
                var deadline = IslandTickUnit.submitDeadlineUnit(f.runtime, f.other, System.nanoTime(), 0L);
                for (var receipt : List.of(ordinary, deadline)) {
                    assertTrue(receipt.isDone());
                    assertNull(receipt.failureOrNull());
                    assertEquals(IslandTickUnit.AttemptOutcome.NO_BODY, receipt.outcome());
                    assertEquals(200L, receipt.toLogicalTick());
                }
                assertEquals(200L, f.other.logicalTick);
                assertFalse(f.other.submitQueued.get());
                assertFalse(f.other.unitClaim.get());
            } finally {
                f.pool.resumeExactTurn();
            }
            f.awaitDone(f.submit(f.other));
            assertEquals(201L, f.other.logicalTick);
            assertEquals(1L, f.other.unitsCompleted);
        }
    }

    @Test
    void anotherIslandsClockCompletesWhileTheFirstWaitsForItsMembers() throws Exception {
        try (Fixture f = new Fixture(2, false)) {
            var waiting = f.submit(f.island);
            f.awaitSuspended(waiting);
            var independent = f.submit(f.other);
            f.awaitDone(independent);
            assertEquals(201L, f.other.logicalTick);
            assertEquals(1L, f.other.unitsCompleted);
            assertEquals(INITIAL_TICK, f.island.logicalTick);
            assertFalse(waiting.isDone());
            f.releaseMember.countDown();
            f.awaitDone(waiting);
            assertEquals(INITIAL_TICK + 1, f.island.logicalTick);
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void rootsFollowInsertionOrderAcrossRegionsIncludingABirthFromTheJoinedQueue(boolean parallel) throws Exception {
        try (Fixture f = new Fixture(2, parallel, true)) {
            // Neither ascending IDs nor a member-by-member pass can produce this order.
            Region east = f.addItem(30, NEIGHBOR_CHUNK);
            Region west = f.addItem(20, FIRST_CHUNK);
            f.addItem(10, NEIGHBOR_CHUNK);
            var newborn = f.item(1, FIRST_CHUNK);
            f.memberSuccess = () -> f.addItem(newborn);
            Region other = f.addItem(3, OTHER_CHUNK);
            var waiting = f.submit(f.island);
            f.awaitSuspended(waiting);

            var independent = f.submit(f.other);
            f.awaitDone(independent);
            var otherVisit = new TickVisit(3, 201L, other);
            assertEquals(List.of(otherVisit), List.copyOf(f.level.tickVisits));
            assertEquals(201L, f.other.logicalTick);
            assertEquals(INITIAL_TICK, f.island.logicalTick);
            assertFalse(waiting.isDone());

            f.releaseMember.countDown();
            f.awaitDone(waiting);
            f.pool.stop();

            assertEquals(List.of(otherVisit,
                    new TickVisit(30, INITIAL_TICK + 1, east),
                    new TickVisit(20, INITIAL_TICK + 1, west),
                    new TickVisit(10, INITIAL_TICK + 1, east),
                    new TickVisit(1, INITIAL_TICK + 1, west)), List.copyOf(f.level.tickVisits));
            assertEquals(INITIAL_TICK + 1, f.island.logicalTick);
            assertEquals(1L, f.island.unitsCompleted);
            assertEquals(1L, f.other.unitsCompleted);
            assertFalse(f.island.unitClaim.get());
            assertFalse(f.other.unitClaim.get());
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void failedMemberAbortsTheSuspendedTickWithoutAdvancingTheClock(boolean parallel) throws Exception {
        try (Fixture f = new Fixture(1, parallel)) {
            f.addItem(1, FIRST_CHUNK);
            AssertionError failure = new AssertionError("member failed");
            f.memberFailure = failure;
            var receipt = f.submit(f.island);
            f.awaitSuspended(receipt);
            f.releaseMember.countDown();
            await(() -> f.pool.fatalFailureOrNull() != null, "region failure was not observed");
            assertSame(failure, assertThrows(AssertionError.class, f.pool::stop));
            f.assertAborted(receipt, failure);
            assertTrue(f.level.tickVisits.isEmpty(), "failed member work prevents entity ticks");
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void resumedTailFailureDoesNotCommitTheCandidateTick(boolean parallel) throws Exception {
        try (Fixture f = new Fixture(1, parallel)) {
            Region first = f.addItem(1, FIRST_CHUNK);
            AssertionError failure = new AssertionError("deferred replay failed");
            f.island.domain.deferredOps.add(() -> { throw failure; });
            var receipt = f.submit(f.island);
            f.awaitSuspended(receipt);
            f.releaseMember.countDown();
            await(() -> f.pool.fatalFailureOrNull() != null, "tail failure was not observed");
            assertSame(failure, assertThrows(AssertionError.class, f.pool::stop));
            f.assertAborted(receipt, failure);
            assertEquals(List.of(new TickVisit(1, INITIAL_TICK + 1, first)), List.copyOf(f.level.tickVisits),
                    "deferred replay fails after the live entity tick");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final RegionWorkerPool pool;
        final RegionizedServer runtime;
        final TestLevel level;
        final Map<ServerLevel, RegionizedServer> levels;
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(41L, INITIAL_TICK);
        final IslandRegistry.PIsland other = new IslandRegistry.PIsland(42L, 200L);
        final CountDownLatch enteredMember = new CountDownLatch(1);
        final CountDownLatch releaseMember = new CountDownLatch(1);
        final EntitySnapshot membership = new EntitySnapshot();
        final Object previousActive;
        final Object previousFailure;
        final boolean previousParallel = FabroliaConfig.islandEntityParallel;
        final boolean previousEventScheduler = FabroliaConfig.regionEventScheduler;
        final boolean previousEnabled = FabroliaConfig.enableRegionThreading;
        AssertionError memberFailure;
        Runnable memberSuccess;

        Fixture(int workers, boolean parallel) throws Exception {
            this(workers, parallel, false);
        }

        @SuppressWarnings("unchecked")
        Fixture(int workers, boolean parallel, boolean eventScheduler) throws Exception {
            var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
            level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            level.eventLock = new Object();
            level.events = new ObjectLinkedOpenHashSet<>();
            level.pending = new ObjectLinkedOpenHashSet<>();
            level.tickVisits = new ConcurrentLinkedQueue<>();
            level.rate = new ServerTickRateManager(null);
            level.chunks = (TestChunks) unsafe.allocateInstance(TestChunks.class);
            var chunks = (TestChunkMap) unsafe.allocateInstance(TestChunkMap.class);
            chunks.distance = (TickingDistance) unsafe.allocateInstance(TickingDistance.class);
            chunks.distance.ticking = new LongOpenHashSet(new long[] {
                    FIRST_CHUNK.pack(), NEIGHBOR_CHUNK.pack(), OTHER_CHUNK.pack()
            });
            chunks.holder = (FullHolder) unsafe.allocateInstance(FullHolder.class);
            chunks.holder.chunk = (LevelChunk) unsafe.allocateInstance(LevelChunk.class);
            field(ServerChunkCache.class, "chunkMap").set(level.chunks, chunks);
            runtime = new RegionizedServer(level, new RegionGrid(3));
            runtime.asyncActive = true;
            island.level = level;
            island.domain.unitGameTime = INITIAL_TICK;
            other.level = level;
            other.domain.unitGameTime = other.logicalTick;
            long firstKey = runtime.regionizer().grid.keyFor(FIRST_CHUNK.pack());
            long neighborKey = runtime.regionizer().grid.keyFor(NEIGHBOR_CHUNK.pack());
            long otherKey = runtime.regionizer().grid.keyFor(OTHER_CHUNK.pack());
            island.cells.add(firstKey);
            island.cells.add(neighborKey);
            other.cells.add(otherKey);
            var mapping = new Long2ObjectOpenHashMap<EpochDomain>();
            mapping.put(firstKey, island.domain);
            mapping.put(neighborKey, island.domain);
            mapping.put(otherKey, other.domain);
            field(RegionizedServer.class, "cellDomainSnapshot").set(runtime, mapping);
            Region region = runtime.regionizer().regionForGridKey(firstKey);
            field(ServerLevel.class, "entityTickList").set(level, membership);
            level.chunks.head = () -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                if (worker.currentDomain != island.domain) return;
                assertSame(worker, island.claimHolder);
                assertEquals(INITIAL_TICK + 1, island.domain.unitGameTime);
                // Publish no independent ready entry: the dispatch cut must
                // discover the region's FIFO work and own its execution.
                region.queue().submit(() -> {
                    var memberWorker = (RegionWorkerThread) Thread.currentThread();
                    assertSame(region, memberWorker.currentRegion);
                    assertNull(memberWorker.currentDomain, "the head's coordinator context must not leak");
                    assertFalse(memberWorker.islandDispatchInFlight,
                            "member body did not run on the island head's waiting stack");
                    enteredMember.countDown();
                    try {
                        assertTrue(releaseMember.await(5, SECONDS), "member release timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    if (memberFailure != null) throw memberFailure;
                    if (memberSuccess != null) memberSuccess.run();
                });
            };
            previousActive = field(RegionScheduler.class, "active").get(null);
            previousFailure = field(RegionScheduler.class, "orphanFatalFailure").get(null);
            levels = (Map<ServerLevel, RegionizedServer>) field(RegionScheduler.class, "PER_LEVEL").get(null);
            assertNull(field(RegionScheduler.class, "pool").get(null), "requires no live scheduler generation");
            pool = new RegionWorkerPool(workers);
            FabroliaConfig.enableRegionThreading = true;
            FabroliaConfig.islandEntityParallel = parallel;
            FabroliaConfig.regionEventScheduler = eventScheduler;
            field(RegionScheduler.class, "pool").set(null, pool);
            field(RegionScheduler.class, "active").set(null, true);
            field(RegionScheduler.class, "orphanFatalFailure").set(null, null);
            levels.put(level, runtime);
            pool.start();
        }

        Region addItem(int id, ChunkPos chunk) throws Exception {
            return addItem(item(id, chunk));
        }

        TickItem item(int id, ChunkPos chunk) throws Exception {
            var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
            var entity = (TickItem) unsafe.allocateInstance(TickItem.class);
            entity.world = level;
            entity.lease = new EntityTickLease();
            entity.place = new AtomicReference<>();
            entity.regionKey = RegionKeyed.NO_REGION;
            entity.syncCache = -1;
            entity.setId(id);
            field(Entity.class, "passengers").set(entity, ImmutableList.of());
            field(Entity.class, "chunkPosition").set(entity, chunk);
            return entity;
        }

        Region addItem(TickItem entity) {
            membership.add(entity);
            runtime.indexAdd(entity);
            return runtime.regionizer().peekByGridKey(entity.fabrolia$getRegionKey());
        }

        IslandTickUnit.AttemptReceipt submit(IslandRegistry.PIsland owner) {
            var receipt = new IslandTickUnit.AttemptReceipt();
            var publication = new IslandTickUnit.UnitPublication(runtime, owner, receipt,
                    owner.logicalTick, false, Long.MIN_VALUE, 0L, null);
            assertTrue(owner.submitQueued.compareAndSet(false, true));
            publication.accept();
            assertTrue(pool.enqueueUnit(publication));
            return receipt;
        }

        void awaitSuspended(IslandTickUnit.AttemptReceipt receipt) throws InterruptedException {
            assertTrue(enteredMember.await(5, SECONDS), "unit did not reach member work");
            // With two workers the member may enter while the head is still
            // publishing. The ledger, not the member entry signal, proves yield.
            await(() -> island.claimHolder == null, "unit never detached its physical owner");
            assertTrue(island.unitClaim.get());
            assertFalse(island.domain.handlingTickPhase, "only the head runs vanilla's handlingTick window");
            assertFalse(receipt.isDone());
            assertEquals(INITIAL_TICK, island.logicalTick);
            assertEquals(INITIAL_TICK + 1, island.domain.unitGameTime);
        }

        void awaitDone(IslandTickUnit.AttemptReceipt receipt) {
            await(() -> receipt.isDone() || pool.fatalFailureOrNull() != null, "unit never completed");
            assertNull(pool.fatalFailureOrNull());
            assertNull(receipt.failureOrNull());
        }

        void assertAborted(IslandTickUnit.AttemptReceipt receipt, Throwable failure) {
            assertTrue(receipt.isDone());
            assertSame(failure, receipt.failureOrNull());
            assertNull(receipt.outcome());
            assertFalse(island.unitClaim.get());
            assertNull(island.claimHolder);
            assertEquals(INITIAL_TICK, island.logicalTick);
            assertEquals(INITIAL_TICK, island.domain.unitGameTime);
            assertEquals(0, island.unitsCompleted);
        }

        @Override public void close() throws Exception {
            releaseMember.countDown();
            try {
                Throwable failure = pool.fatalFailureOrNull();
                try {
                    if (!pool.isTerminated()) pool.stop();
                } catch (Throwable stopped) {
                    if (stopped != failure) throw stopped;
                }
            } finally {
                levels.remove(level, runtime);
                field(RegionScheduler.class, "pool").set(null, null);
                field(RegionScheduler.class, "active").set(null, previousActive);
                field(RegionScheduler.class, "orphanFatalFailure").set(null, previousFailure);
                FabroliaConfig.islandEntityParallel = previousParallel;
                FabroliaConfig.regionEventScheduler = previousEventScheduler;
                FabroliaConfig.enableRegionThreading = previousEnabled;
            }
        }
    }

    private static final class TestChunks extends ServerChunkCache
            implements IslandChunkPassAccess, IslandBlockUpdateAccess {
        Runnable head;
        ThreadedLevelLightEngine light;
        private TestChunks() { super(null, null, null, null, Runnable::run, null, 0, 0, false, null); }
        @Override public void fabrolia$tickIslandChunks(RegionizedServer runtime, IslandRegistry.PIsland island,
                                                        long islandTime) { head.run(); }
        @Override public ThreadedLevelLightEngine getLightEngine() { return light; }
        @Override public void fabrolia$publishWorldBorder() {}
        @Override public void fabrolia$flushIslandBlockUpdates(RegionizedServer runtime,
                                                               IslandRegistry.PIsland island) {}
    }

    private static final class TestLevel extends ServerLevel implements BlockEventQueueAccess, BlockTickingPassAccess {
        TestChunks chunks;
        ServerTickRateManager rate;
        Object eventLock;
        ObjectLinkedOpenHashSet<BlockEventData> events;
        ObjectLinkedOpenHashSet<BlockEventData> pending;
        ConcurrentLinkedQueue<TickVisit> tickVisits;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public ServerTickRateManager tickRateManager() { return rate; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public Object fabrolia$blockEventLock() { return eventLock; }
        @Override public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$blockEvents() { return events; }
        @Override public ObjectLinkedOpenHashSet<BlockEventData> fabrolia$pendingBlockEventIdentities() { return pending; }
        @Override public LongPredicate fabrolia$blockTickingPass() { return ignored -> false; }
        @Override public void tickNonPassenger(Entity entity) { entity.tick(); }
    }

    private record TickVisit(int entityId, long clock, Region region) {}

    /** Supply only the native chunk gates and mixin state absent in the test runtime. */
    private static final class TestChunkMap extends ChunkMap {
        TickingDistance distance;
        FullHolder holder;
        TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long key) {
            return distance.inEntityTickingRange(key) ? holder : null;
        }
        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
    }

    private static final class TickingDistance extends DistanceManager {
        LongOpenHashSet ticking;
        TickingDistance() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long key) { return ticking.contains(key); }
        @Override protected boolean isChunkToRemove(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    private static final class FullHolder extends ChunkHolder {
        LevelChunk chunk;
        FullHolder() { super(null, 0, null, null, null, null); }
        @Override public ChunkAccess getChunkIfPresent(ChunkStatus status) {
            return status == ChunkStatus.FULL ? chunk : null;
        }
    }

    private static final class TickItem extends ItemEntity
            implements RegionKeyed, TickListMember, ParallelProcessor.TickGuard {
        AtomicReference<Place> place;
        TestLevel world;
        EntityTickLease lease;
        byte syncCache;
        long regionKey;
        long tickToken;
        Runnable mainTick;
        TickItem() { super(null, null); }
        @Override public void tick() {
            if (mainTick != null) {
                mainTick.run();
                return;
            }
            var worker = (RegionWorkerThread) Thread.currentThread();
            Region region = worker.currentRegion;
            assertSame(worker, region.currentWorker());
            var owner = region.domain.owner;
            assertSame(worker, owner.claimHolder, "live ticks belong to the island coordinator");
            long clock = IslandClock.contextTime();
            assertEquals(owner.logicalTick + 1, clock);
            world.tickVisits.add(new TickVisit(getId(), clock, region));
        }
        @Override public Level level() { return world; }
        @Override public net.minecraft.world.phys.Vec3 getDeltaMovement() { return net.minecraft.world.phys.Vec3.ZERO; }
        @Override public EntityType<? extends ItemEntity> getType() { return EntityTypes.ITEM; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return syncCache; }
        @Override public void fabrolia$setSyncCache(byte value) { syncCache = value; }
        @Override public AtomicReference<Place> fabrolia$tickListPlace() { return place; }
        @Override public long fabrolia$getRegionKey() { return regionKey; }
        @Override public void fabrolia$setRegionKey(long key) { regionKey = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) {
            if (tickToken == token) return false;
            tickToken = token;
            return true;
        }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) {
            if (tickToken != from) return false;
            tickToken = to;
            return true;
        }
    }

    /** Mixins aren't applied here: number members in list order as EntityTickListMixin does. */
    private static final class EntitySnapshot extends EntityTickList implements EntityTickListSnapshotAccess {
        private long lastSeq;

        @Override public void add(Entity entity) {
            boolean listed = contains(entity);
            super.add(entity);
            if (!listed) ((TickListMember) entity).fabrolia$tickListPlace().set(new TickListMember.Place(this, ++lastSeq));
        }

        @Override public void remove(Entity entity) {
            super.remove(entity);
            TickListMember.leave(entity, this);
        }

        @Override public List<Entity> fabrolia$snapshotEntities() {
            var entities = new ArrayList<Entity>();
            forEach(entities::add);
            return List.copyOf(entities);
        }
    }

    private static void await(BooleanSupplier ready, String reason) {
        long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() - deadline < 0 && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(200_000L);
        }
        assertTrue(ready.getAsBoolean(), reason);
    }
}
