package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.api.fastutil.Int2ObjectConcurrentHashMap;
import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.entity.MobConversionPortalReservationMixin;
import com.axalotl.fabrolia.common.mixin.entity.breed.BreedGoalMixin;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.goal.BreedGoal;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.*;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/** Actual 26.3 explosion callbacks must see completed block removal on a grid boundary. */
@Isolated
@Timeout(20)
class IslandEntityPhaseScopeTest {
    private static final int SIDE = 1 << RegionGrid.DEFAULT_SHIFT;
    private static final int CELL_BLOCKS = SIDE << 4;
    private static final BlockPos SOURCE = new BlockPos(CELL_BLOCKS - 1, 64, 16);
    private static final BlockPos TARGET = new BlockPos(CELL_BLOCKS, 64, 16);
    private static final BlockPos FOREIGN = new BlockPos(3 * CELL_BLOCKS, 64, 16);
    private static final BlockPos GLOBAL = new BlockPos(4 * CELL_BLOCKS, 64, 16);

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aLeashLookupCannotBorrowAnUnrelatedIslandsTransientView() throws Exception {
        try (Fixture f = new Fixture()) {
            TransferProbe holder = TransferProbe.indexed(f, 76, SOURCE);
            var other = new MobTurn.State();
            holder.fabrolia$mobState(other);
            TestUnsafe.set(MobTurn.State.class, other, "turn", new MobTurn());
            onWorker(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                worker.currentDomain = f.other.domain;
                worker.islandDispatchInFlight = true;
                var turn = new MobTurn();
                turn.enter(worker, null, reason -> fail(reason));
                try {
                    assertNull(MobTurn.published(holder), "the other island may clear this state during the lookup");
                } finally { turn.leave(worker); }
            });
        }
    }

    @Test
    void publicationDoesNotReadPushabilityInADetachedChunk() throws Exception {
        try (Fixture f = new Fixture()) {
            installCut(f, TestUnsafe.allocate(TickingChunkMap.class));
            TransferProbe actor = TransferProbe.indexed(f, 77, SOURCE);
            var turn = new MobTurn();
            turn.publish(actor, 0);
            assertNull(actor.fabrolia$mobState(), "an absent FULL holder forbids even a ladder lookup");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deathDuringAConversionIsNotAnIntentionalDeathConversion(boolean aliveAtRequest) throws Exception {
        try (Fixture f = new Fixture()) {
            var conversion = TestUnsafe.allocate(Conversion.class);
            conversion.live = aliveAtRequest;
            var dispatch = java.util.Arrays.stream(MobConversionPortalReservationMixin.class.getDeclaredMethods())
                    .filter(m -> m.getName().equals("fabrolia$departedMobDoesNotConvert")).findFirst().orElseThrow();
            dispatch.setAccessible(true);
            onWorker(() -> {
                var owner = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(owner);
                var domain = f.own.domain;
                try (var serial = IslandEntityPhaseScope.enter(f.runtime, f.own)) {
                    assertTrue(f.source.tryClaimIslandEntityPhase(owner, domain, domain.epoch));
                    serial.selectRegion(f.source);
                    var resolver = new OrderIdResolver(1);
                    var lane = new OrderIds.Producer().get(resolver);
                    try {
                        onWorker(() -> {
                            var worker = (RegionWorkerThread) Thread.currentThread();
                            var turn = new MobTurn();
                            worker.currentDomain = domain;
                            worker.currentRegion = f.source;
                            worker.unitRuntime = f.runtime;
                            worker.islandDispatchInFlight = true;
                            turn.enter(worker, owner, reason -> conversion.live = false);
                            try {
                                Operation<net.minecraft.world.entity.Mob> original = ignored -> {
                                    conversion.converted = true;
                                    return null;
                                };
                                dispatch.invoke(conversion, null, null, null, null, original);
                                assertEquals(!aliveAtRequest, conversion.converted);
                                assertSame(lane, new OrderIds.Producer().get(resolver),
                                        "an ordered continuation cannot consume a new producer lane");
                            } finally { turn.leave(worker); }
                        });
                    } finally {
                        f.source.release(owner);
                        f.source.finishClaimTransaction();
                    }
                } finally { f.releaseUnit(owner); }
            });
        }
    }

    private static final class Conversion extends MobConversionPortalReservationMixin {
        boolean live, converted;
        @Override protected boolean fabrolia$liveConversionSource() { return live; }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 600})
    void birthPrecedesTheInitiatorsAgeAndLoveStep(int love) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Parent first = TestUnsafe.allocate(Parent.class);
            Parent mate = TestUnsafe.allocate(Parent.class);
            for (Parent animal : List.of(first, mate)) {
                TestUnsafe.set(Entity.class, animal, "position", Vec3.ZERO);
                animal.setInLoveTime(love);
            }
            var goal = new BirthGoal(first, mate);
            var dispatch = BreedGoalMixin.class.getDeclaredMethod("fabrolia$oneBirthPerPair", BreedGoal.class, Operation.class);
            dispatch.setAccessible(true);
            onWorker(() -> {
                var owner = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(owner);
                var domain = fixture.own.domain;
                try (var serial = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                    assertTrue(fixture.source.tryClaimIslandEntityPhase(owner, domain, domain.epoch));
                    serial.selectRegion(fixture.source);
                    try {
                        var turn = new MobTurn();
                        onWorker(() -> {
                            var helper = (RegionWorkerThread) Thread.currentThread();
                            helper.currentDomain = domain;
                            helper.currentRegion = fixture.source;
                            helper.unitRuntime = fixture.runtime;
                            helper.islandDispatchInFlight = true;
                            turn.enter(helper, owner, reason -> assertSame(owner, fixture.own.claimHolder));
                            try {
                                Operation<Void> birth = ignored -> {
                                    first.cooldown = mate.cooldown = 6000;
                                    first.resetLove();
                                    mate.resetLove();
                                    return null;
                                };
                                dispatch.invoke(goal, null, birth);
                                // AgeableMob.aiStep and Animal.aiStep run after the virtual breed call.
                                if (first.cooldown > 0) first.cooldown--;
                                if (first.isInLove()) first.setInLoveTime(first.getInLoveTime() - 1);
                            } finally {
                                turn.leave(helper);
                            }
                        });
                        turn.apply(first);
                        assertEquals(5999, first.cooldown);
                        assertEquals(6000, mate.cooldown);
                        assertFalse(first.isInLove());
                        assertFalse(mate.isInLove());
                    } finally {
                        fixture.source.release(owner);
                        fixture.source.finishClaimTransaction();
                    }
                } finally {
                    fixture.releaseUnit(owner);
                }
            });
        }
    }

    private static final class BirthGoal extends BreedGoalMixin {
        BirthGoal(Animal first, Animal mate) {
            animal = first;
            partner = mate;
        }
    }

    private static final class Parent extends Cow {
        int cooldown;
        private Parent() { super(null, null); }
        @Override public boolean isAlive() { return true; }
        @Override public boolean isPanicking() { return false; }
    }

    @Test
    void offModeDoesNotReplaceEntityLocksWithAPrivateTurnMonitor() throws Exception {
        onWorker(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            worker.mobTurn = new MobTurn();
            Object shared = new Object();
            assertSame(shared, FabroliaLocks.entityLock(shared));
            assertSame(shared, FabroliaLocks.tickLockOr(shared));
        });
    }

    @Test
    void aMobPickedUpByALaterCartDoesNotGetASecondBody() throws Exception {
        try (Fixture f = new Fixture()) {
            TransferProbe rider = TransferProbe.indexed(f, 75, SOURCE);
            rider.fabrolia$mobState(new MobTurn.State());
            onWorker(() -> {
                var owner = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(owner);
                try (var serial = IslandEntityPhaseScope.enter(f.runtime, f.own)) {
                    var turn = new MobTurn();
                    owner.islandDispatchInFlight = true;
                    turn.enter(owner, null, reason -> fail(reason));
                    try { assertTrue(MobTurn.admitBody(rider)); }
                    finally {
                        turn.leave(owner);
                        owner.islandDispatchInFlight = false;
                    }
                    assertFalse(MobTurn.admitBody(rider), "later serial cart enumerates the live passenger list");
                    assertTrue(rider.fabrolia$tryMarkRegionTick(f.own.domain.tickToken()),
                            "the list entry still owes its independent despawn check");
                } finally { f.releaseUnit(owner); }
            });
        }
    }

    @Test
    void trackingCanBorrowOnlyTheClaimOfItsOwnLiveLevelCoordinator() throws Exception {
        try (Fixture fixture = new Fixture()) {
            onWorker(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                try {
                    assertTrue(fixture.runtime.unitPinsTrackingTopology());
                    assertFalse(fixture.otherRuntime.unitPinsTrackingTopology());
                    onWorker(() -> {
                        var helper = (RegionWorkerThread) Thread.currentThread();
                        helper.currentDomain = fixture.own.domain;
                        assertFalse(fixture.runtime.unitPinsTrackingTopology());
                    });
                    fixture.own.clearClaim();
                    assertFalse(fixture.runtime.unitPinsTrackingTopology());
                    fixture.own.noteClaim("resumed");
                    assertTrue(fixture.runtime.unitPinsTrackingTopology());
                    fixture.own.retired = true;
                    assertFalse(fixture.runtime.unitPinsTrackingTopology());
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    void trackerPagesUseTheSampledIslandModeAndFallBackOnTheOwner() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var pool = new RegionWorkerPool(2);
            var done = new FutureTask<Void>(() -> {
                var owner = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(owner);
                try {
                    FabroliaConfig.islandEntityParallel = true;
                    try (var scope = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        scope.parallelCalculations = false; // The already-admitted unit sampled off.
                        assertTrackerSnapshotFallsBackToOwner(owner);
                    }

                    FabroliaConfig.islandEntityParallel = false;
                    assertNoDenseFanOut(owner);
                    try (var scope = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        scope.parallelCalculations = true; // The already-admitted unit sampled on.
                        assertTrackerPreparationFansOut(owner);

                        FabroliaConfig.enableRegionThreading = false;
                        assertNoDenseFanOut(owner);
                        FabroliaConfig.enableRegionThreading = true;
                        FabroliaConfig.disabled = true;
                        assertNoDenseFanOut(owner);
                    }
                } finally {
                    fixture.releaseUnit(owner);
                }
                return null;
            });
            pool.start();
            try {
                assertTrue(pool.enqueueUnit(done));
                done.get(6, TimeUnit.SECONDS);
            } finally {
                pool.stop();
            }
        }
    }

    private static void assertTrackerSnapshotFallsBackToOwner(Thread owner) {
        int entries = 32_768;
        boolean[] offered = {false};
        var tracker = Int2ObjectConcurrentHashMap.<Integer>withSharedSnapshots((size, stripes, prepare) -> {
            assertSame(owner, Thread.currentThread());
            offered[0] = true;
            RegionWorkerThread.prepareTrackerPages(size, stripes,
                    i -> fail("a serial island pass prepared a tracker stripe on the helper lane"));
        });
        for (int i = 0; i < entries; i++) tracker.put(i, Integer.valueOf(i));

        var missing = new BitSet(entries);
        missing.set(0, entries);
        for (int entity : tracker.values()) {
            assertTrue(missing.get(entity), "duplicate or unexpected tracker entity");
            missing.clear(entity);
        }
        assertTrue(offered[0], "the cold snapshot must reach the production preparation seam");
        assertTrue(missing.isEmpty(), "the owner must still capture every cold page");
    }

    private static void assertNoDenseFanOut(RegionWorkerThread owner) {
        RegionWorkerThread.prepareTrackerPages(32_768, 7,
                i -> fail("off mode still prepared tracker pages on the helper lane"));
        assertFalse(owner.tryRankSensor(4, (from, to) -> fail("off mode still ranked sensor runs")));
    }

    private static void assertTrackerPreparationFansOut(Thread owner) {
        int stripes = 7;
        var visits = new AtomicIntegerArray(stripes);
        var preparers = ConcurrentHashMap.<Thread>newKeySet();
        var entered = new CountDownLatch(2);
        RegionWorkerThread.prepareTrackerPages(32_768, stripes, i -> {
            if (preparers.add(Thread.currentThread())) {
                entered.countDown();
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS),
                            "the owner started preparing, but no helper entered");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            assertEquals(1, visits.incrementAndGet(i), "tracker stripe prepared twice");
        });
        assertTrue(preparers.stream().anyMatch(thread -> thread != owner),
                "eligible dense preparation must reach a second worker");
        for (int i = 0; i < stripes; i++) assertEquals(1, visits.get(i), "tracker stripe not joined");
    }

    @Test
    void completeVanillaTntCallbackPrimesOnceAcrossTheGridBoundary() throws Exception {
        try (Fixture fixture = new Fixture()) {
            // The baseline runs the same actual 26.3 callbacks without worker deferral.
            fixture.level.resetBlock();
            hitTwice(fixture.level);
            PrimedTnt baseline = onlyTnt(fixture.level);
            int expectedFuse = baseline.getFuse();
            Vec3 expectedVelocity = baseline.getDeltaMovement();

            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                worker.currentRegion = fixture.source;
                try {
                    // Reproduce the original bug with the actual production guard.
                    fixture.level.resetBlock();
                    hitTwice(fixture.level);
                    assertEquals(2, fixture.level.entities.size());
                    assertTrue(fixture.level.block.is(Blocks.TNT));
                    assertEquals(2, fixture.own.domain.deferredOps.size());
                    assertNotEquals(fixture.level.entities.get(0).getUUID(),
                            fixture.level.entities.get(1).getUUID());

                    fixture.own.domain.deferredOps.clear();
                    fixture.level.resetBlock();
                    try (var serial = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        serial.selectRegion(fixture.source);
                        assertTrue(fixture.source.tryClaimIslandEntityPhase(worker, fixture.own.domain, fixture.own.domain.epoch));
                        try {
                            hitTwice(fixture.level);
                            PrimedTnt actual = onlyTnt(fixture.level);
                            assertEquals(expectedFuse, actual.getFuse());
                            assertEquals(expectedVelocity, actual.getDeltaMovement());
                            assertTrue(fixture.level.block.isAir());
                            assertTrue(fixture.own.domain.deferredOps.isEmpty());
                        } finally {
                            fixture.source.release(worker);
                            fixture.source.finishClaimTransaction();
                        }
                    }
                    assertSame(fixture.runtime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.level, TARGET));
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    void exactClaimAndSuccessfulCurrentQueueReceiptAreRequired() throws Exception {
        try (Fixture fixture = new Fixture()) {
            assertThrows(IllegalStateException.class,
                    () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                worker.currentDomain = fixture.own.domain;
                assertThrows(IllegalStateException.class,
                        () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                fixture.claimUnit(worker);
                try {
                    EpochDomain domain = fixture.own.domain;
                    CompletableFuture<Void> successful = domain.islandEntityQueueBarrier;
                    for (CompletableFuture<Void> unfinished : List.<CompletableFuture<Void>>of(
                            new CompletableFuture<>(),
                            CompletableFuture.failedFuture(new IllegalStateException("queue failure")))) {
                        domain.islandEntityQueueBarrier = unfinished;
                        assertThrows(IllegalStateException.class,
                                () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                        assertNull(worker.exclusiveEntityPhase);
                    }
                    CompletableFuture<Void> cancelled = new CompletableFuture<>();
                    cancelled.cancel(false);
                    domain.islandEntityQueueBarrier = cancelled;
                    assertThrows(IllegalStateException.class,
                            () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                    domain.islandEntityQueueBarrier = successful;
                    domain.islandEntityQueueEpoch--;
                    assertThrows(IllegalStateException.class,
                            () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                    domain.islandEntityQueueEpoch++;
                    fixture.own.claimHolder = new Thread();
                    assertThrows(IllegalStateException.class,
                            () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                    fixture.own.claimHolder = worker;
                    fixture.own.retired = true;
                    assertThrows(IllegalStateException.class,
                            () -> IslandEntityPhaseScope.enter(fixture.runtime, fixture.own));
                    fixture.own.retired = false;
                    try (var ignored = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        assertTrue(IslandEntityPhaseScope.owns(fixture.source));
                        assertTrue(IslandEntityPhaseScope.owns(fixture.target));
                        assertFalse(IslandEntityPhaseScope.owns(fixture.foreign));
                    }
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    void nestedScopeCloseRestoresOuterSelectedRegion() throws Exception {
        try (Fixture fixture = new Fixture()) {
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                try {
                    try (var outer = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        outer.selectRegion(fixture.source);
                        assertSame(fixture.source, worker.currentRegion);
                        try (var inner = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                            inner.selectRegion(fixture.target);
                            assertSame(fixture.target, worker.currentRegion);
                        }
                        assertSame(fixture.source, worker.currentRegion,
                                "closing a nested scope must restore the outer scope's selectedRegion");
                    }
                    assertNull(worker.currentRegion);
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    void completedQueueSealOnlyReopensForItsAuthenticatedEntityCoordinator() throws Exception {
        try (Fixture fixture = new Fixture()) {
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                EpochDomain domain = fixture.own.domain;
                long epoch = domain.epoch;
                fixture.source.sealedDoneEpoch = fixture.source.doneEpoch = epoch;
                try {
                    assertFalse(fixture.source.tryClaim(worker, domain, epoch));
                    assertNull(fixture.source.currentWorker());
                    assertThrows(IllegalStateException.class,
                            () -> fixture.source.tryClaimIslandEntityPhase(worker, domain, epoch));
                    try (var ignored = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                        assertFalse(fixture.source.tryClaim(worker, domain, epoch),
                                "ordinary queue consumers remain sealed inside the exclusive pass");
                        assertThrows(IllegalStateException.class,
                                () -> fixture.source.tryClaimIslandEntityPhase(
                                        new RegionWorkerThread(() -> {}, "foreign-worker"), domain, epoch));
                        assertFalse(fixture.source.tryClaimIslandEntityPhase(worker, domain, epoch - 1));
                        assertNull(fixture.source.currentWorker());
                        assertTrue(fixture.source.tryClaimIslandEntityPhase(worker, domain, epoch));
                        assertSame(worker, fixture.source.currentWorker());
                        assertFalse(fixture.source.tryClaimIslandEntityPhase(worker, domain, epoch),
                                "exclusive authority does not permit a duplicate region claim");
                        fixture.source.release(worker);
                        assertNull(fixture.source.currentWorker());
                        assertThrows(IllegalStateException.class,
                                () -> fixture.foreign.tryClaimIslandEntityPhase(worker,
                                        fixture.other.domain, fixture.other.domain.epoch));
                    }
                    assertFalse(fixture.source.tryClaim(worker, domain, epoch));
                    assertThrows(IllegalStateException.class,
                            () -> fixture.source.tryClaimIslandEntityPhase(worker, domain, epoch));
                } finally {
                    if (fixture.source.currentWorker() == worker) fixture.source.release(worker);
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    @Timeout(30)
    void strictPreflightSurvivesTwoSuccessiveEightSecondClaimHolders() throws Exception {
        try (Fixture f = new Fixture()) {
            RegionWorkerPool pool = new RegionWorkerPool(1);
            Object previousPool = TestUnsafe.getUnchecked(RegionScheduler.class, null, "pool");
            var firstClaim = new java.util.concurrent.CountDownLatch(1);
            var releaseFirst = new java.util.concurrent.CountDownLatch(1);
            var first = new FutureTask<Void>(() -> {
                assertTrue(f.own.unitClaim.compareAndSet(false, true));
                f.own.noteClaim("first holder");
                firstClaim.countDown();
                try {
                    assertTrue(releaseFirst.await(25, TimeUnit.SECONDS));
                } finally {
                    f.own.clearClaim();
                    f.own.unitClaim.set(false);
                }
                return null;
            });
            var constructor = IslandTickUnit.GlobalSprintRequest.class.getDeclaredConstructor(
                    RegionizedServer.class, IslandRegistry.PIsland.class, long.class);
            constructor.setAccessible(true);
            var request = constructor.newInstance(f.runtime, f.own, f.own.logicalTick);
            f.own.globalSprintRequest = request;
            f.own.globalSprintFenced = true;
            pool.start();
            try {
                TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", pool);
                Thread.ofPlatform().daemon().start(first);
                assertTrue(firstClaim.await(3, TimeUnit.SECONDS));
                var waiter = new FutureTask<>(request::awaitClaims);
                Thread worker = Thread.ofPlatform().daemon().start(waiter);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (java.util.concurrent.locks.LockSupport.getBlocker(worker) != request) {
                    assertFalse(waiter.isDone());
                    assertTrue(System.nanoTime() < deadline, "strict request never reached BUSY");
                    Thread.onSpinWait();
                }
                // Model real elapsed contention, not time used as a thread-start oracle.
                assertThrows(java.util.concurrent.TimeoutException.class, () -> waiter.get(8, TimeUnit.SECONDS));
                synchronized (f.own.unitAdmissionLock) {
                    releaseFirst.countDown();
                    first.get(2, TimeUnit.SECONDS);
                    assertTrue(f.own.unitClaim.compareAndSet(false, true));
                    f.own.noteClaim("second holder");
                }
                try {
                    assertThrows(java.util.concurrent.TimeoutException.class, () -> waiter.get(8, TimeUnit.SECONDS));
                } finally {
                    f.own.clearClaim();
                    f.own.unitClaim.set(false);
                }
                assertNull(waiter.get(3, TimeUnit.SECONDS), "exact request acquired source only");
                assertTrue(f.own.unitClaim.get());
                assertFalse(request.receipt.isDone());
                assertEquals(request.fromLogicalTick, f.own.logicalTick);
            } finally {
                releaseFirst.countDown();
                f.own.globalSprintRequest = null;
                f.own.globalSprintFenced = false;
                f.own.unitClaim.set(false);
                try {
                    pool.stop(() -> pool.drainMainSafeAll(true));
                } finally {
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", previousPool);
                }
            }
        }
    }

    @Test
    void borrowedOwnerCallbackWritesInlineOnlyDuringTheExactSerialPhase() throws Exception {
        try (Fixture f = new Fixture()) {
            var pool = new RegionWorkerPool(1);
            Object previousPool = TestUnsafe.getUnchecked(RegionScheduler.class, null, "pool");
            Object previousAsyncLive = TestUnsafe.getUnchecked(RegionScheduler.class, null, "asyncLive");
            pool.start();
            try {
                TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", pool);
                TestUnsafe.setUnchecked(RegionScheduler.class, null, "asyncLive", true);
                onWorker(() -> {
                    RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                    f.claimUnit(worker);
                    try (var window = new CopperIslandClaims.Window(f.own, false)) {
                        assertTrue(window.test(f.other));
                        assertFalse(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                        try (var phase = IslandEntityPhaseScope.enter(f.runtime, f.own)) {
                            for (Region stamp : new Region[]{null, f.source}) {
                                phase.selectRegion(stamp);
                                if (stamp != null) assertTrue(stamp.tryClaimIslandEntityPhase(worker, f.own.domain, f.own.domain.epoch));
                                f.level.resetBlock();
                                assertTrue(RegionScheduler.ownsCurrentContext(f.level, TARGET));
                                assertTrue(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                                com.axalotl.fabrolia.common.api.FabroliaIslandApi.executeOnOwner(f.level, FOREIGN,
                                        () -> f.level.setBlock(FOREIGN, Blocks.AIR.defaultBlockState(), 3, 512));
                                assertTrue(f.level.block.isAir());
                                assertTrue(f.other.domain.deferredOps.isEmpty());
                                if (stamp != null) {
                                    worker.currentRegion = f.target; // same-domain helper, not a serial visit
                                    assertFalse(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                                    assertSame(f.runtime, CrossRegionGuard.crossRegionTargetOrNull(f.level, FOREIGN));
                                    worker.currentRegion = stamp;
                                    stamp.release(worker);
                                    stamp.finishClaimTransaction();
                                }
                            }
                            phase.selectRegion(null);
                            assertFalse(RegionScheduler.ownsCurrentContext(f.otherLevel, FOREIGN));
                            worker.currentRegion = f.foreign;
                            assertFalse(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                            worker.currentRegion = null;
                            f.own.domain.islandEntityQueueEpoch--;
                            assertFalse(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                            assertSame(f.runtime, CrossRegionGuard.crossRegionTargetOrNull(f.level, FOREIGN));
                            f.own.domain.islandEntityQueueEpoch++;
                            f.other.claimHolder = new Thread();
                            assertFalse(RegionScheduler.ownsCurrentContext(f.level, FOREIGN));
                            f.other.claimHolder = worker;
                        }
                    } finally {
                        f.releaseUnit(worker);
                    }
                });
            } finally {
                try {
                    pool.stop(() -> pool.drainMainSafeAll(true));
                } finally {
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", previousPool);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "asyncLive", previousAsyncLive);
                }
            }
        }
    }

    @Test
    void foreignOwnersAndDimensionsRemainProtectedEvenWithoutARegionStamp() throws Exception {
        try (Fixture fixture = new Fixture()) {
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                try (var ignored = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                    assertNull(worker.currentRegion);
                    assertNull(CrossRegionGuard.crossRegionTargetOrNull(fixture.level, SOURCE));
                    assertNull(CrossRegionGuard.crossRegionTargetOrNull(fixture.level, TARGET));
                    assertSame(fixture.runtime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.level, FOREIGN));
                    assertSame(fixture.runtime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.level, GLOBAL));
                    assertSame(fixture.otherRuntime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.otherLevel, TARGET));
                    worker.currentRegion = fixture.foreign;
                    assertFalse(IslandEntityPhaseScope.owns(fixture.source),
                            "a nested foreign helper cannot inherit the coordinator's scope");
                    assertSame(fixture.runtime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.level, TARGET));
                    worker.currentRegion = null;
                    fixture.own.unitClaim.set(false);
                    assertSame(fixture.runtime,
                            CrossRegionGuard.crossRegionTargetOrNull(fixture.level, TARGET));
                    fixture.own.unitClaim.set(true);
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    @Test
    void nestedScopesCloseInStrictStackOrderAndExceptionRestoresOuterAuthority() throws Exception {
        try (Fixture fixture = new Fixture()) {
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                fixture.claimUnit(worker);
                try {
                    var outer = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own);
                    var inner = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own);
                    assertThrows(IllegalStateException.class, outer::close);
                    assertSame(inner, worker.exclusiveEntityPhase);
                    inner.close();
                    assertSame(outer, worker.exclusiveEntityPhase);
                    assertThrows(IllegalStateException.class, inner::close);
                    RuntimeException primary = new RuntimeException("entity callback failed");
                    assertSame(primary, assertThrows(RuntimeException.class, () -> {
                        try (var ignored = IslandEntityPhaseScope.enter(fixture.runtime, fixture.own)) {
                            throw primary;
                        }
                    }));
                    assertSame(outer, worker.exclusiveEntityPhase);
                    outer.close();
                    assertNull(worker.exclusiveEntityPhase);
                    assertThrows(IllegalStateException.class, outer::close);
                } finally {
                    fixture.releaseUnit(worker);
                }
            });
        }
    }

    /**
     * The island cut read from its regions' indexes equals the filter of the whole list it
     * replaced: same entities, same list order, same phase order. Ids are shuffled against the
     * list order; members leave and re-enter (tail), are re-put in place, replaced under their id,
     * re-keyed while a stale entry stays in the old region's index, and some sit in a foreign island.
     */
    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1L, 2L, 3L, 4L, 5L})
    void islandCutFromRegionIndexesMatchesTheFilterOfTheWholeList(long seed) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f);
            List<Object> trace = new ArrayList<>();
            var random = new java.util.Random(seed);
            Region[] regions = {f.source, f.target, f.foreign};
            int[] chunkX = {0, SIDE, 3 * SIDE};
            List<Integer> ids = new ArrayList<>();
            for (int id = 1; id <= 400; id++) ids.add(id);
            java.util.Collections.shuffle(ids, random);
            List<VisitProbe> live = new ArrayList<>();
            List<VisitProbe> removed = new ArrayList<>();
            int next = 0;
            for (int step = 0; step < 600; step++) {
                int op = random.nextInt(10);
                if (op < 4 && next < 300) {
                    int r = random.nextInt(3);
                    VisitProbe probe = VisitProbe.at(ids.get(next++), regions[r], chunkX[r], trace);
                    cut.enter(f, probe);
                    live.add(probe);
                } else if (op == 4 && !live.isEmpty()) {
                    VisitProbe probe = live.remove(random.nextInt(live.size()));
                    cut.leave(probe);
                    removed.add(probe);
                } else if (op == 5 && !removed.isEmpty()) {
                    VisitProbe probe = removed.remove(random.nextInt(removed.size()));
                    cut.enter(f, probe);
                    live.add(probe);
                } else if (op == 6 && !live.isEmpty()) {
                    cut.enter(f, live.get(random.nextInt(live.size())));
                } else if (op == 7 && !live.isEmpty()) {
                    int i = random.nextInt(live.size());
                    int r = random.nextInt(3);
                    VisitProbe replacement = VisitProbe.at(live.get(i).getId(), regions[r], chunkX[r], trace);
                    cut.enter(f, replacement);
                    live.set(i, replacement);
                } else if (op >= 8 && !live.isEmpty()) {
                    VisitProbe probe = live.get(random.nextInt(live.size()));
                    int r = random.nextInt(3);
                    TestUnsafe.setUnchecked(Entity.class, probe, "chunkPosition", new ChunkPos(chunkX[r], 0));
                    probe.key = regions[r].gridKey;
                    probe.capturedRegion = regions[r];
                    if (regions[r].entities.add(probe)) regions[r].entityCount.incrementAndGet();
                }
            }
            // The replaced filter: the whole list, keyed regions of this domain, first-seen phases.
            var ownership = f.runtime.arrivalOwnerSnapshot();
            List<Object> expected = new ArrayList<>();
            List<Region> expectedPhases = new ArrayList<>();
            for (Entity entity : cut.fabrolia$snapshotEntities()) {
                long key = ((RegionKeyed) entity).fabrolia$getRegionKey();
                Region region = f.runtime.regionizer().peekByGridKey(key);
                if (ownership.get(key) != f.own.domain || region == null || region.domain != f.own.domain
                        || region.state() != RegionState.ACTIVE) continue;
                expected.add(entity.getId());
                if (!expectedPhases.contains(region)) expectedPhases.add(region);
            }
            assertTrue(expected.size() > 50, "the walk must leave a sizeable cut");
            List<Object> expectedTrace = new ArrayList<>();
            for (Region region : expectedPhases) expectedTrace.add(region);
            expectedTrace.addAll(expected);
            for (Region region : expectedPhases) expectedTrace.add(region);
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(worker);
                Object oldHook = TestUnsafe.getUnchecked(RegionTickHooks.class, null, "hook");
                try {
                    RegionTickHooks.register(new RegionTickHooks.Hook() {
                        @Override public void preEntityTick(Region r) { trace.add(r); }
                        @Override public void postEntityTick(Region r) { trace.add(r); }
                    });
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.own, false);
                    assertEquals(expectedTrace, trace);
                    assertIdleVisitsReleased(worker);
                } finally {
                    TestUnsafe.setUnchecked(RegionTickHooks.class, null, "hook", oldHook);
                    f.releaseUnit(worker);
                }
            });
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void oversizedCutVisitsEveryEntityAndUnwindsBothClaimsOnPostFailure(boolean parallel) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f);
            List<Object> trace = new ArrayList<>();
            List<Entity> members = new ArrayList<>();
            for (int id = 1; id <= 8_192; id++) members.add(VisitProbe.at(id, f.source, 0, trace));
            members.add(VisitProbe.at(8_193, f.target, SIDE, trace));
            cut.set(f, members);
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(worker);
                Object oldHook = TestUnsafe.getUnchecked(RegionTickHooks.class, null, "hook");
                Object oldFailure = TestUnsafe.getUnchecked(RegionScheduler.class, null, "orphanFatalFailure");
                Object oldPool = TestUnsafe.getUnchecked(RegionScheduler.class, null, "pool");
                Object oldTransition = TestUnsafe.getUnchecked(RegionScheduler.class, null, "transitionPool");
                AssertionError primary = new AssertionError("second post failed");
                try {
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", null);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "transitionPool", null);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", null);
                    RegionTickHooks.register(new RegionTickHooks.Hook() {
                        @Override public void preEntityTick(Region r) { trace.add(r); }
                        @Override public void postEntityTick(Region r) {
                            trace.add(r);
                            if (r == f.target) throw primary;
                        }
                    });
                    assertSame(primary, assertThrows(AssertionError.class,
                            () -> f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel)));
                    assertSame(primary, assertThrows(AssertionError.class, RegionScheduler::throwWorkerFailureIfAny));
                    int n = members.size();
                    assertEquals(n + 4, trace.size());
                    assertEquals(List.of(f.source, f.target), trace.subList(0, 2));
                    for (int i = 0; i < n; i++) assertEquals(i + 1, trace.get(i + 2));
                    assertEquals(List.of(f.source, f.target), trace.subList(n + 2, n + 4));
                    for (Region region : List.of(f.source, f.target)) {
                        assertNull(region.currentWorker());
                        assertEquals(0, region.activeClaimTransactions());
                    }
                    assertNull(worker.currentRegion);
                    assertIdleVisitsReleased(worker);
                } finally {
                    TestUnsafe.setUnchecked(RegionTickHooks.class, null, "hook", oldHook);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", oldFailure);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "transitionPool", oldTransition);
                    TestUnsafe.setUnchecked(RegionScheduler.class, null, "pool", oldPool);
                    f.releaseUnit(worker);
                }
            });
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void nestedPreHookCannotReplaceOuterVisitsOrReassignTheirCapturedPhases(boolean parallel) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f);
            List<Object> trace = new ArrayList<>();
            VisitProbe first = VisitProbe.at(30, f.source, 0, trace);
            VisitProbe second = VisitProbe.at(20, f.target, SIDE, trace);
            VisitProbe third = VisitProbe.at(10, f.source, 0, trace);
            VisitProbe nested = VisitProbe.at(40, f.target, SIDE, trace);
            cut.set(f, List.of(first, second, third));
            onWorker(() -> {
                RegionWorkerThread worker = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(worker);
                Object oldHook = TestUnsafe.getUnchecked(RegionTickHooks.class, null, "hook");
                try {
                    RegionTickHooks.register(new RegionTickHooks.Hook() {
                        @Override public void preEntityTick(Region r) {
                            assertSame(worker, r.currentWorker());
                            assertSame(r, worker.currentRegion);
                            trace.add(r == f.source ? "pre source" : "pre target");
                            if (r == f.source) {
                                // The unclaimed target is still the visit's captured phase after a same-island rekey.
                                second.fabrolia$setRegionKey(f.source.gridKey);
                                cut.set(f, List.of(nested));
                                f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel);
                            }
                        }

                        @Override public void postEntityTick(Region r) {
                            assertSame(worker, r.currentWorker());
                            assertSame(r, worker.currentRegion);
                            trace.add(r == f.source ? "post source" : "post target");
                        }
                    });
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel);
                    assertEquals(List.of("pre source", "pre target", 40, "post target",
                            "pre target", 30, 20, 10, "post source", "post target"), trace);
                    assertNull(worker.currentRegion);
                    assertEquals(0, f.source.activeClaimTransactions());
                    assertEquals(0, f.target.activeClaimTransactions());
                    assertIdleVisitsReleased(worker);
                    trace.clear();
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel);
                    assertEquals(List.of("pre target", 40, "post target"), trace);
                    assertIdleVisitsReleased(worker);
                } finally {
                    TestUnsafe.setUnchecked(RegionTickHooks.class, null, "hook", oldHook);
                    f.releaseUnit(worker);
                }
            });
        }
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void reindexedForeignEntityKeepsItsTickForTheDestinationIsland(boolean parallel) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f, TickingChunkMap.create());
            TransferProbe first = TransferProbe.indexed(f, 1, SOURCE);
            TransferProbe moved = TransferProbe.indexed(f, 2, TARGET);
            first.bodyOwner = f.source;
            first.afterTick = () -> {
                moved.chunk = ChunkPos.containing(FOREIGN);
                f.runtime.reindexTeleportedTree(moved);
                moved.bodyOwner = f.foreign;
            };
            cut.set(f, List.of(first, moved));
            markQueueJoined(f.other.domain, f.own.domain.epoch);

            onWorker(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(worker);
                try {
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel);
                } finally {
                    f.releaseUnit(worker);
                }
                assertEquals(1, first.ticks, "the earlier body performed the transfer");
                assertEquals(f.foreign.gridKey, moved.fabrolia$getRegionKey());
                assertFalse(f.target.entities.contains(moved));
                assertTrue(f.foreign.entities.contains(moved));
                assertEquals(0, moved.ticks, "the old cut cannot run the transferred body");
                assertEquals(Long.MIN_VALUE, moved.marked, "the old cut cannot spend a tick token");

                f.claimUnit(worker, f.other);
                try {
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.other, parallel);
                } finally {
                    f.releaseUnit(worker, f.other);
                }
                assertEquals(1, moved.ticks, "the destination island still owes this body a tick");
                assertEquals(f.other.domain.tickToken(), moved.marked);
            });
        }
    }

    /** Islands keep their own time: a rocket, an item in a gateway or a teleported mob can come to one that is behind. */
    @ParameterizedTest(name = "the other island is parked in front of its entity phase: {0}")
    @ValueSource(booleans = {false, true})
    void anIslandBehindLeavesOutTheTickAMovedEntityHasHad(boolean parked) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f, TickingChunkMap.create());
            TransferProbe moved = TransferProbe.indexed(f, 1, SOURCE);
            TransferProbe pulled = TransferProbe.indexed(f, 2, TARGET);
            cut.set(f, List.of(moved, pulled));
            enterEntityPhase(f.own, 743);
            enterEntityPhase(f.other, 743);
            if (parked) f.other.domain.unitGameTime = 744;

            enterEntityPhase(f.own, 744);
            moveOnTick(f, moved, List.of(moved, pulled));
            tickEntities(f, f.own);
            assertEquals(1, moved.ticks);
            assertEquals(0, pulled.ticks, "it left before its turn");

            moved.afterTick = null;
            enterEntityPhase(f.other, 744);
            tickEntities(f, f.other);
            assertEquals(1, moved.ticks, "its tick 744 was the one on the island it left");
            assertEquals(1, pulled.ticks, "this one has not had it");
            enterEntityPhase(f.other, 745);
            tickEntities(f, f.other);
            assertEquals(2, moved.ticks, "and from there on it ticks as before");
            assertEquals(2, pulled.ticks);
        }
    }

    @Test
    void anEntityLeavesOutEachTickItHasHad() throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f, TickingChunkMap.create());
            TransferProbe moved = TransferProbe.indexed(f, 1, SOURCE);
            cut.set(f, List.of(moved));
            enterEntityPhase(f.other, 740);
            f.other.logicalTick = 740;
            enterEntityPhase(f.own, 744);
            moveOnTick(f, moved, List.of(moved));
            tickEntities(f, f.own);
            moved.afterTick = null;
            for (long l = 741; l <= 744; l++) {
                enterEntityPhase(f.other, l);
                tickEntities(f, f.other);
                assertEquals(1, moved.ticks, "tick " + l);
            }
            enterEntityPhase(f.other, 745);
            tickEntities(f, f.other);
            assertEquals(2, moved.ticks);
        }
    }

    @Test
    void anOverloadedIslandTicksAMovedEntityAtOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f, TickingChunkMap.create());
            TransferProbe moved = TransferProbe.indexed(f, 1, SOURCE);
            cut.set(f, List.of(moved));
            enterEntityPhase(f.other, 739);
            f.other.logicalTick = 739;
            enterEntityPhase(f.own, 744);
            moveOnTick(f, moved, List.of(moved));
            tickEntities(f, f.own);
            moved.afterTick = null;
            enterEntityPhase(f.other, 740);
            tickEntities(f, f.other);
            assertEquals(2, moved.ticks, "a mob must not stand still until the island has made up its lag");
        }
    }

    @Test
    void anIslandInStepTicksAMovedEntityInItsNextUnit() throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f, TickingChunkMap.create());
            TransferProbe moved = TransferProbe.indexed(f, 1, SOURCE);
            cut.set(f, List.of(moved));
            enterEntityPhase(f.other, 744);
            enterEntityPhase(f.own, 744);
            moveOnTick(f, moved, List.of(moved));
            tickEntities(f, f.own);

            moved.afterTick = null;
            tickEntities(f, f.other);
            assertEquals(1, moved.ticks, "the rest of a pass that has had this tick does not add one");
            enterEntityPhase(f.other, 745);
            tickEntities(f, f.other);
            assertEquals(2, moved.ticks);
        }
    }

    /** {@code body} brings {@code all} to the other island in its tick, as Main's tick under the fence can. */
    private static void moveOnTick(Fixture f, TransferProbe body, List<TransferProbe> all) {
        body.bodyOwner = f.source;
        body.afterTick = () -> {
            for (TransferProbe probe : all) {
                probe.bodyOwner = null;
                probe.chunk = ChunkPos.containing(FOREIGN);
                f.runtime.reindexMovedTree(probe);
                probe.bodyOwner = f.foreign;
            }
        };
    }

    /** What a unit of tick {@code l} does up to its entity phase. */
    private static void enterEntityPhase(IslandRegistry.PIsland island, long l) {
        island.logicalTick = l - 1;
        island.domain.unitGameTime = l;
        island.domain.beginEntityPhase();
        markQueueJoined(island.domain, island.domain.epoch);
    }

    private static void tickEntities(Fixture f, IslandRegistry.PIsland island) throws Exception {
        onWorker(() -> {
            var worker = (RegionWorkerThread) Thread.currentThread();
            f.claimUnit(worker, island);
            try {
                f.runtime.tickIslandEntitiesInVanillaOrder(island, false);
            } finally {
                f.releaseUnit(worker, island);
            }
        });
        island.logicalTick = island.domain.unitGameTime;
    }

    @ParameterizedTest(name = "parallel entity calculations: {0}")
    @ValueSource(booleans = {false, true})
    void initialEntityClaimWaitsForAnUngroupedHaloDoneSeal(boolean parallel) throws Exception {
        try (Fixture f = new Fixture()) {
            PassCut cut = installCut(f);
            List<Object> trace = new ArrayList<>();
            cut.set(f, List.of(VisitProbe.at(1, f.target, SIDE, trace)));
            EpochDomain domain = f.own.domain;
            long epoch = domain.epoch;
            f.target.groupedEpoch = epoch - 1;
            f.target.doneEpoch = epoch;
            CountDownLatch retryReached = new CountDownLatch(1);
            var joined = new CompletableFuture<Void>() {
                private int checks;

                @Override public boolean isDone() {
                    // Scope entry and the first claim each authenticate against this join.
                    // Keep the actual seal held until the retry authenticates too.
                    if (++checks == 3) retryReached.countDown();
                    return super.isDone();
                }
            };
            joined.complete(null);
            domain.islandEntityQueueBarrier = joined;

            FutureTask<Void> pass = new FutureTask<>(() -> {
                var worker = (RegionWorkerThread) Thread.currentThread();
                f.claimUnit(worker);
                try {
                    f.runtime.tickIslandEntitiesInVanillaOrder(f.own, parallel);
                } finally {
                    f.releaseUnit(worker);
                }
                return null;
            });
            Thread coordinator = new RegionWorkerThread(pass, "island-entity-seal-regression");
            coordinator.setDaemon(true);
            try {
                assertAll(
                        () -> {
                            synchronized (f.target.admissionLock) {
                                assertTrue(f.target.tryBeginDoneSeal(epoch));
                                try {
                                    coordinator.start();
                                    assertTrue(retryReached.await(5, TimeUnit.SECONDS),
                                            "the first entity claim did not retry the in-flight seal");
                                    f.target.commitDoneSeal(domain, epoch);
                                } finally {
                                    f.target.releaseDoneSeal();
                                }
                            }
                        },
                        () -> pass.get(5, TimeUnit.SECONDS));
            } finally {
                coordinator.interrupt();
                coordinator.join(5_000L);
            }
            assertFalse(coordinator.isAlive());
            assertEquals(List.of(1), trace);
            assertEquals(epoch, f.target.entityEpoch);
            assertTrue(f.target.hasSealedDone(epoch));
            assertNull(f.target.currentWorker());
            assertEquals(0, f.target.activeClaimTransactions());
        }
    }

    private static void assertIdleVisitsReleased(RegionWorkerThread worker) {
        Object idle = worker.idleIslandVisits;
        assertNotNull(idle);
        for (String field : List.of("entities", "phases")) {
            Object[] refs = (Object[]) TestUnsafe.getUnchecked(idle.getClass(), idle, field);
            assertTrue(refs.length <= 4096, "a peak cut cannot pin its arrays on the worker");
            for (Object ref : refs) assertNull(ref, "a returned frame cannot retain world references");
        }
    }

    private static void markQueueJoined(EpochDomain domain, long epoch) {
        domain.epoch = domain.dispatchedEpoch = domain.entityDispatchCutEpoch = epoch;
        domain.queueOnlyEntityEpoch = domain.islandEntityQueueEpoch = epoch;
        domain.islandEntityQueueBarrier = CompletableFuture.completedFuture(null);
    }

    private static PassCut installCut(Fixture f) throws Exception {
        return installCut(f, (ChunkMap) unsafe().allocateInstance(ChunkMap.class));
    }

    private static PassCut installCut(Fixture f, ChunkMap map) throws Exception {
        PassCut cut = new PassCut();
        TestUnsafe.setUnchecked(ServerLevel.class, f.level, "entityTickList", cut);
        var chunks = (ServerChunkCache) unsafe().allocateInstance(ServerChunkCache.class);
        TestUnsafe.setUnchecked(ServerChunkCache.class, chunks, "chunkMap", map);
        TestUnsafe.setUnchecked(ServerLevel.class, f.level, "chunkSource", chunks);
        f.level.rate = new TickRateManager();
        return cut;
    }

    /**
     * Mixins aren't applied here. Keep the list's membership as EntityTickListMixin does: a linked
     * map numbered through {@link TickListMember}, each member in the index of the region its key names.
     */
    private static final class PassCut extends EntityTickList implements EntityTickListSnapshotAccess {
        final Int2ObjectLinkedOpenHashMap<Entity> members = new Int2ObjectLinkedOpenHashMap<>();
        private long lastSeq;

        void set(Fixture f, List<? extends Entity> entities) {
            for (Entity old : List.copyOf(members.values())) leave(old);
            for (Entity entity : entities) enter(f, entity);
        }

        void enter(Fixture f, Entity entity) {
            Entity previous = members.put(entity.getId(), entity);
            lastSeq = TickListMember.put(this, lastSeq, previous, entity);
            Region region = f.runtime.regionizer().peekByGridKey(((RegionKeyed) entity).fabrolia$getRegionKey());
            if (region != null && region.entities.add(entity)) region.entityCount.incrementAndGet();
        }

        void leave(Entity entity) {
            Entity removed = members.remove(entity.getId());
            if (removed != null) TickListMember.leave(removed, this);
        }

        @Override public List<Entity> fabrolia$snapshotEntities() { return List.copyOf(members.values()); }
    }

    /** Observe the real tick admission on its captured region, then decline the token. */
    private static final class VisitProbe extends PrimedTnt implements RegionKeyed, TickListMember {
        private AtomicReference<Place> place;
        private long key;
        private Region capturedRegion;
        private List<Object> trace;

        private VisitProbe() { super(null, null); }

        static VisitProbe at(int id, Region region, int chunkX, List<Object> trace) throws Exception {
            VisitProbe probe = (VisitProbe) unsafe().allocateInstance(VisitProbe.class);
            probe.place = new AtomicReference<>();
            TestUnsafe.setUnchecked(Entity.class, probe, "chunkPosition", new ChunkPos(chunkX, 0));
            probe.setId(id);
            probe.key = region.gridKey;
            probe.capturedRegion = region;
            probe.trace = trace;
            return probe;
        }

        @Override public AtomicReference<Place> fabrolia$tickListPlace() { return place; }
        @Override public long fabrolia$getRegionKey() { return key; }
        @Override public void fabrolia$setRegionKey(long key) { this.key = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) {
            var worker = (RegionWorkerThread) Thread.currentThread();
            assertSame(capturedRegion, worker.currentRegion);
            assertSame(worker, capturedRegion.currentWorker());
            trace.add(getId());
            return false;
        }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) {
            throw new AssertionError("unexpected carry");
        }
    }

    private static final class TransferProbe extends ItemEntity
            implements RegionKeyed, TickListMember, ParallelProcessor.TickGuard, MobTurn.Participant {
        private MobTurn.State publication;
        @Override public MobTurn.State fabrolia$mobState() { return publication; }
        @Override public void fabrolia$mobState(MobTurn.State state) { publication = state; }
        private AtomicReference<Place> place;
        private TestLevel world;
        private ChunkPos chunk;
        private Region bodyOwner;
        private EntityTickLease lease;
        private Runnable afterTick;
        private long key;
        private long marked;
        private byte syncCache;
        private int ticks;

        private TransferProbe() { super(null, null); }

        static TransferProbe indexed(Fixture f, int id, BlockPos pos) throws Exception {
            var probe = (TransferProbe) unsafe().allocateInstance(TransferProbe.class);
            probe.place = new AtomicReference<>();
            TestUnsafe.setUnchecked(Entity.class, probe, "passengers", ImmutableList.of());
            probe.setId(id);
            probe.world = f.level;
            probe.chunk = ChunkPos.containing(pos);
            probe.lease = new EntityTickLease();
            probe.key = NO_REGION;
            probe.marked = Long.MIN_VALUE;
            probe.syncCache = -1;
            f.runtime.indexAdd(probe);
            return probe;
        }

        @Override public Vec3 getDeltaMovement() { return Vec3.ZERO; }
        @Override public ChunkPos chunkPosition() {
            if (bodyOwner != null) {
                assertSame(bodyOwner, ((RegionWorkerThread) Thread.currentThread()).currentRegion,
                        "the former owner touched the transferred body's chunk");
            }
            return chunk;
        }

        @Override public void tick() {
            var worker = (RegionWorkerThread) Thread.currentThread();
            assertSame(bodyOwner, worker.currentRegion);
            assertSame(worker, bodyOwner.currentWorker());
            ticks++;
            if (afterTick != null) afterTick.run();
        }

        @Override public Level level() { return world; }
        @Override public EntityType<? extends ItemEntity> getType() { return EntityTypes.ITEM; }
        @Override public EntityTickLease fabrolia$tickLease() { return lease; }
        @Override public byte fabrolia$getSyncCache() { return syncCache; }
        @Override public void fabrolia$setSyncCache(byte value) { syncCache = value; }
        @Override public AtomicReference<Place> fabrolia$tickListPlace() { return place; }
        @Override public long fabrolia$getRegionKey() { return key; }
        @Override public void fabrolia$setRegionKey(long key) { this.key = key; }
        @Override public boolean fabrolia$tryMarkRegionTick(long token) {
            if (RegionKeyed.hasHadTick(marked, token)) return false;
            marked = token;
            return true;
        }
        @Override public boolean fabrolia$carryRegionTickMark(long from, long to) {
            if (marked != from) return false;
            marked = to;
            return true;
        }
    }

    private static final class TickingChunkMap extends ChunkMap {
        private TickingDistance distance;
        private ChunkHolder holder;

        private TickingChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }

        static TickingChunkMap create() throws InstantiationException {
            var map = (TickingChunkMap) unsafe().allocateInstance(TickingChunkMap.class);
            map.distance = (TickingDistance) unsafe().allocateInstance(TickingDistance.class);
            var holder = (FullHolder) unsafe().allocateInstance(FullHolder.class);
            holder.chunk = (LevelChunk) unsafe().allocateInstance(LevelChunk.class);
            map.holder = holder;
            return map;
        }

        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long key) { return holder; }
    }

    private static final class TickingDistance extends DistanceManager {
        private TickingDistance() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long key) { return true; }
        @Override protected boolean isChunkToRemove(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    private static final class FullHolder extends ChunkHolder {
        private LevelChunk chunk;
        private FullHolder() { super(null, 0, null, null, null, null); }
        @Override public ChunkAccess getChunkIfPresent(ChunkStatus status) {
            return status == ChunkStatus.FULL ? chunk : null;
        }
    }

    @Test
    void ordinaryVanillaBlastAndFinalMovementStayInsideTheExclusiveHalo() throws Exception {
        try (Fixture fixture = new Fixture()) {
            double edge = CELL_BLOCKS - 0.5;
            assertTrue(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    edge, 16, 0.8, 0, 4));
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    edge, 16, 0, 0, 128), "serialized large blasts cannot use a normal halo");
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    edge, 16, CELL_BLOCKS + 22, 0, 4), "the final movement can leave the owner before detonation");
        }
    }

    @Test
    void blastAdmissionRejectsForeignOrUnownedCellsEvenForAnOwnedCenter() throws Exception {
        try (Fixture fixture = new Fixture()) {
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    2 * CELL_BLOCKS - 0.5, 16, 0, 0, 4));
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    3 * CELL_BLOCKS - 0.5, 16, 0, 0, 4));
            fixture.own.retired = true;
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    CELL_BLOCKS - 0.5, 16, 0, 0, 4));
        }
    }

    @Test
    void negativeCoordinatesRequireTheirActualNegativeHaloCells() throws Exception {
        try (Fixture fixture = new Fixture()) {
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    -0.5, -0.5, 0, 0, 4));
            var domains = new Long2ObjectOpenHashMap<EpochDomain>();
            for (int x : new int[]{-SIDE, 0}) {
                for (int z : new int[]{-SIDE, 0}) {
                    domains.put(fixture.runtime.regionizer().grid.keyFor(x, z), fixture.own.domain);
                }
            }
            TestUnsafe.setUnchecked(RegionizedServer.class, fixture.runtime, "cellDomainSnapshot", domains);
            assertTrue(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    -0.5, -0.5, 0, 0, 4));
        }
    }

    @Test
    void invalidOrUnboundedBlastFootprintsTakeTheFencedLane() throws Exception {
        try (Fixture fixture = new Fixture()) {
            double edge = CELL_BLOCKS - 0.5;
            for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, 30_000_000}) {
                assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                        invalid, 16, 0, 0, 4));
            }
            for (float power : new float[]{Float.NaN, Float.POSITIVE_INFINITY, -1, 129}) {
                assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                        edge, 16, 0, 0, power));
            }
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    edge, 16, Double.NaN, 0, 4));
            assertFalse(TntExplosionFootprint.ownsFootprint(fixture.runtime, fixture.own,
                    edge, 16, 1_000_000, 1_000_000, 4));
        }
    }

    private static void hitTwice(TestLevel level) {
        Explosion explosion = new TestExplosion(level);
        for (int i = 0; i < 2; i++) {
            level.getBlockState(TARGET).onExplosionHit(level, TARGET, explosion, (stack, pos) -> {});
        }
    }

    private static PrimedTnt onlyTnt(TestLevel level) {
        assertEquals(1, level.entities.size());
        return assertInstanceOf(PrimedTnt.class, level.entities.get(0));
    }

    private static void onWorker(CheckedRunnable body) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> { body.run(); return null; });
        Thread worker = new RegionWorkerThread(task, "island-entity-scope-regression");
        worker.start();
        try { task.get(5, TimeUnit.SECONDS); }
        finally { worker.join(5_000); }
        assertFalse(worker.isAlive());
    }

    @FunctionalInterface
    private interface CheckedRunnable { void run() throws Exception; }

    private static final class Fixture implements AutoCloseable {
        final TestLevel level = TestLevel.create();
        final TestLevel otherLevel = TestLevel.create();
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(RegionGrid.DEFAULT_SHIFT));
        final RegionizedServer otherRuntime = new RegionizedServer(otherLevel, new RegionGrid(RegionGrid.DEFAULT_SHIFT));
        final IslandRegistry.PIsland own = new IslandRegistry.PIsland(1, 0);
        final IslandRegistry.PIsland other = new IslandRegistry.PIsland(2, 0);
        final Region source;
        final Region target;
        final Region foreign;
        final Map<ServerLevel, RegionizedServer> levels;
        final Object previousActive = TestUnsafe.getUnchecked(RegionScheduler.class, null, "active");
        final Object previousGrid = TestUnsafe.getUnchecked(RegionScheduler.class, null, "grid");
        final Object previousFailure = TestUnsafe.getUnchecked(RegionScheduler.class, null, "orphanFatalFailure");
        final boolean previousDisabled = FabroliaConfig.disabled;
        final boolean previousThreading = FabroliaConfig.enableRegionThreading;
        final boolean previousParallel = FabroliaConfig.islandEntityParallel;
        final boolean previousGuard = FabroliaConfig.fabroliaRedstoneCrossRegionGuard;

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            levels = (Map<ServerLevel, RegionizedServer>) TestUnsafe.getUnchecked(RegionScheduler.class, null, "PER_LEVEL");
            own.level = other.level = level;
            long sourceKey = runtime.regionizer().grid.keyFor(0, 0);
            long targetKey = runtime.regionizer().grid.keyFor(SIDE, 0);
            long foreignKey = runtime.regionizer().grid.keyFor(3 * SIDE, 0);
            own.cells.add(sourceKey);
            own.haloCells.add(targetKey);
            other.cells.add(foreignKey);
            Long2ObjectOpenHashMap<EpochDomain> domains = new Long2ObjectOpenHashMap<>();
            domains.put(sourceKey, own.domain);
            domains.put(targetKey, own.domain); // write halo
            domains.put(foreignKey, other.domain);
            TestUnsafe.setUnchecked(RegionizedServer.class, runtime, "cellDomainSnapshot", domains);
            runtime.asyncActive = true;
            source = runtime.regionizer().regionForGridKey(sourceKey);
            target = runtime.regionizer().regionForGridKey(targetKey);
            foreign = runtime.regionizer().regionForGridKey(foreignKey);
            markQueueJoined(own.domain, 8);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", null);
            levels.put(level, runtime);
            levels.put(otherLevel, otherRuntime);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "active", true);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "grid", runtime.regionizer().grid);
            FabroliaConfig.disabled = false;
            FabroliaConfig.enableRegionThreading = true;
            FabroliaConfig.fabroliaRedstoneCrossRegionGuard = true;
        }

        void claimUnit(RegionWorkerThread worker) { claimUnit(worker, own); }

        void claimUnit(RegionWorkerThread worker, IslandRegistry.PIsland island) {
            worker.currentDomain = island.domain;
            assertTrue(island.unitClaim.compareAndSet(false, true));
            island.noteClaim("exclusive-entity-scope-regression");
        }

        void releaseUnit(RegionWorkerThread worker) { releaseUnit(worker, own); }

        void releaseUnit(RegionWorkerThread worker, IslandRegistry.PIsland island) {
            assertNull(worker.exclusiveEntityPhase, "scope leaked after its entity pass");
            worker.currentRegion = null;
            worker.currentDomain = null;
            island.clearClaim();
            island.unitClaim.set(false);
        }

        @Override
        public void close() throws Exception {
            levels.remove(level, runtime);
            levels.remove(otherLevel, otherRuntime);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "active", previousActive);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "grid", previousGrid);
            TestUnsafe.setUnchecked(RegionScheduler.class, null, "orphanFatalFailure", previousFailure);
            FabroliaConfig.disabled = previousDisabled;
            FabroliaConfig.enableRegionThreading = previousThreading;
            FabroliaConfig.islandEntityParallel = previousParallel;
            FabroliaConfig.fabroliaRedstoneCrossRegionGuard = previousGuard;
        }
    }

    private static final class TestLevel extends ServerLevel {
        BlockState block;
        List<Entity> entities;
        RandomSource random;
        GameRules rules;
        TickRateManager rate;
        int ids;
        private TestLevel() { super(null, null, null, null, null, null, null, false); }

        static TestLevel create() {
            try {
                TestLevel level = (TestLevel) unsafe().allocateInstance(TestLevel.class);
                level.rules = new GameRules(FeatureFlags.DEFAULT_FLAGS);
                level.resetBlock();
                return level;
            } catch (InstantiationException exception) {
                throw new AssertionError(exception);
            }
        }

        void resetBlock() {
            block = Blocks.TNT.defaultBlockState();
            entities = new ArrayList<>();
            random = RandomSource.create(1);
        }

        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public TickRateManager tickRateManager() { return rate; }
        @Override public GameRules getGameRules() { return rules; }
        @Override public RandomSource getRandom() { return random; }
        @Override public int getNextEntityId() { return ++ids; }
        @Override public void tickNonPassenger(Entity entity) { entity.tick(); }
        @Override public BlockState getBlockState(BlockPos pos) { return block; }
        @Override public boolean addFreshEntity(Entity entity) { entities.add(entity); return true; }
        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
            RegionAccessDetector.onBlockWrite(this, pos);
            RegionizedServer deferred = CrossRegionGuard.crossRegionTargetOrNull(this, pos);
            if (deferred != null) deferred.deferCrossRegion(() -> block = state, pos.immutable());
            else block = state;
            return true;
        }
    }

    private record TestExplosion(TestLevel level) implements Explosion {
        @Override public BlockInteraction getBlockInteraction() { return BlockInteraction.DESTROY; }
        @Override public LivingEntity getIndirectSourceEntity() { return null; }
        @Override public Entity getDirectSourceEntity() { return null; }
        @Override public float radius() { return 4; }
        @Override public Vec3 center() { return new Vec3(CELL_BLOCKS - 0.5, 64, 16.5); }
        @Override public boolean canTriggerBlocks() { return false; }
        @Override public boolean shouldAffectBlocklikeEntities() { return true; }
    }
}
