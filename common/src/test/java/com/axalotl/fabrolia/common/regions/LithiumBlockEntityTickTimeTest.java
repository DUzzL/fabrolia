package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static java.util.concurrent.TimeUnit.SECONDS;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Executing test of the Lithium 0.27 tick-time mirror (LITHIUM-264.md): Fabrolia's block-entity
 * pass writes the pass's game time on a Lithium ticker wrapper right before its {@code tick()},
 * as Lithium's own {@code Level.tickBlockEntities} hook does, and only when the wrapper ticks.
 */
@Isolated
class LithiumBlockEntityTickTimeTest {
    private final List<BlockEntityRegistrationRaceTest.Fixture> fixtures = new ArrayList<>(2);
    private Field schedulerActive;
    private AtomicInteger verified;
    private boolean wasActive;
    private int wasVerified;

    @BeforeAll
    static void bootstrapMinecraft() {
        BlockEntityRegistrationRaceTest.bootstrapMinecraft();
    }

    @BeforeEach
    void admitVerifiedWrappers() throws ReflectiveOperationException {
        schedulerActive = TestUnsafe.field(RegionScheduler.class, "active");
        verified = TestUnsafe.getStatic(LithiumBlockEntityTickTime.class, "VERIFIED");
        wasActive = schedulerActive.getBoolean(null);
        wasVerified = verified.getAndSet(7);
        schedulerActive.setBoolean(null, true);
    }

    @AfterEach
    void restoreSchedulerAndVerification() throws IllegalAccessException {
        for (var fixture : fixtures) fixture.close();
        schedulerActive.setBoolean(null, wasActive);
        verified.set(wasVerified);
    }

    private Model model(boolean optimized) throws Exception {
        var fixture = new BlockEntityRegistrationRaceTest.Fixture();
        fixtures.add(fixture);
        return new Model(optimized, fixture.runtime);
    }

    /** A ticker with Lithium's wrapper interface (in game: LevelChunk$RebindableTickingBlockEntityWrapper). */
    private static final class WrapperTicker implements TickingBlockEntity, TickingBlockEntityWrapper {
        long lastTickTime = -7L;
        long seenAtTick = Long.MIN_VALUE;
        int ticks;

        @Override public void tick() {
            ticks++;
            seenAtTick = lastTickTime;
        }
        @Override public boolean isRemoved() { return false; }
        @Override public BlockPos getPos() { return new BlockPos(1, 64, 1); }
        @Override public String getType() { return "test:wrapper"; }
        @Override public void lithium$setLastTickTime(long time) { lastTickTime = time; }
        @Override public long lithium$getLastTickTime() { return lastTickTime; }
        @Override public void lithium$startSleeping() { }
        @Override public boolean lithium$isSleeping() { return false; }
        @Override public void lithium$stopSleeping() { }
    }

    private static final class PlainTicker implements TickingBlockEntity {
        int ticks;
        @Override public void tick() { ticks++; }
        @Override public boolean isRemoved() { return false; }
        @Override public BlockPos getPos() { return new BlockPos(2, 64, 1); }
        @Override public String getType() { return "test:plain"; }
    }

    private static void pass(IslandBlockEntityTicks.ChunkTickGate gate, TickingBlockEntity... tickers) {
        IslandBlockEntityTicks.tickMerged(null, List.of(List.of(tickers)), new ArrayDeque<>(), gate);
    }

    @Test
    void lithiumIsOnTheTestClasspath() {
        assertTrue(LithiumBlockEntityTickTime.PRESENT);
    }

    @Test
    void stampsThePassTimeBeforeTheTick() {
        WrapperTicker w = new WrapperTicker();
        PlainTicker p = new PlainTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 1234L), p, w);
        assertEquals(1, w.ticks);
        assertEquals(1, p.ticks);
        assertEquals(1234L, w.seenAtTick, "the wrapper must carry the pass time when it ticks");
        assertEquals(1234L, w.lithium$getLastTickTime());
    }

    @Test
    void noStampWhenTheChunkDoesNotTick() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> false, 1234L), w);
        assertEquals(0, w.ticks);
        assertEquals(-7L, w.lithium$getLastTickTime(), "Lithium stamps only wrappers whose tick() is called");
    }

    @Test
    void noStampWithoutAPassTime() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, LithiumBlockEntityTickTime.NONE), w);
        assertEquals(1, w.ticks);
        assertEquals(-7L, w.lithium$getLastTickTime());
    }

    @Test
    void laterPassesOverwrite() {
        WrapperTicker w = new WrapperTicker();
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 10L), w);
        pass(IslandBlockEntityTicks.ChunkTickGate.forTest(key -> true, 11L), w);
        assertEquals(11L, w.seenAtTick);
        assertEquals(2, w.ticks);
    }

    @Test
    void sleepReceiptsObserveThePassCursorAcrossClocksAndAdmissions() throws Exception {
        Model expected = model(false);
        Model actual = model(true);
        for (var model : List.of(expected, actual)) {
            model.run(120, null);
            model.run(121, null);
            model.on[0] = false;
            model.run(122, null);
            model.run(123, null);
            model.on[0] = true;
            model.tick(13).lithium$setLastTickTime(LithiumBlockEntityTickTime.NONE);
            // A successor island can be behind the former owner's clock.
            model.run(89, i -> {
                if (i != 12) return;
                model.observe(10, 12, 13, 14, 15);
                model.tick(10).lithium$stopSleeping();
                model.tick(12).lithium$startSleeping();
                model.tick(12).lithium$stopSleeping();
                model.tick(13).rebind();
                model.tick(14).lithium$stopSleeping();
                model.tick(14).lithium$startSleeping();
                model.tick(14).lithium$stopSleeping();
                model.observe(10, 12, 13, 14, 15);
            });
            assertEquals(List.of(12, 13, 14), model.turns);
            assertEquals(List.of(89L, 89L, Long.MIN_VALUE, 121L, 123L,
                    89L, 89L, Long.MIN_VALUE, 121L, 123L), model.observations);
            model.run(126, null);
            assertEquals(List.of(10, 12, 13, 14), model.turns);
        }
        assertEquivalent(expected, actual);
        assertTrue(actual.tick(4).removalReads < expected.tick(4).removalReads);
    }

    @Test
    void aStableSleepingChunkDoesNotReadAnyWrapperAndStillStampsItsHoppers() throws Exception {
        var expected = model(false);
        var actual = model(true);
        for (var model : List.of(expected, actual)) {
            model.tick(12).lithium$startSleeping();
            model.run(71, null);
            model.run(72, null);
            model.tickers.forEach(t -> t.removalReads = 0);
            model.run(73, null);
        }
        assertTrue(actual.tickers.stream().allMatch(t -> t.removalReads == 0 && t.rawTime == 71));
        assertEquivalent(expected, actual);
    }

    @Test
    void mainCanPublishListCopiesWakeAndRemoveWithThePassOwnerParked() throws Exception {
        Model expected = model(false);
        Model actual = model(true);
        for (var model : List.of(expected, actual)) model.warm();
        var parked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        FutureTask<Void> pending = new FutureTask<>(() -> {
            actual.run(82, i -> {
                if (i != 12) return;
                parked.countDown();
                await(resume);
                actual.observe(10, 14, 18, 80);
            });
            return null;
        });
        Thread.ofVirtual().start(pending);
        try {
            await(parked);
            publishDuringPass(actual);
        } finally {
            resume.countDown();
        }
        pending.get(5, SECONDS);
        expected.run(82, i -> {
            if (i != 12) return;
            publishDuringPass(expected);
            expected.observe(10, 14, 18, 80);
        });
        assertEquivalent(expected, actual);
        assertEquals(List.of(12, 14), actual.turns);
        assertEquals(List.of(18), actual.removals);
        assertEquals(List.of(82L, 81L, 81L, -7L), actual.observations);
        for (var model : List.of(expected, actual)) {
            model.prune(18);
            model.tick(16).lithium$stopSleeping();
            model.run(83, null);
        }
        assertEquivalent(expected, actual);
        assertEquals(List.of(10, 12, 14, 16, 80), actual.turns);
    }

    private static void publishDuringPass(Model model) {
        model.add(0, false);
        model.prune(20);
        model.tick(10).lithium$stopSleeping();
        model.tick(14).rebind();
        model.remove(18);
    }

    @Test
    void aChunkAlreadyDirtyAtAdmissionWalksSleepersAndDetachedWrappersStopReceivingVisits() throws Exception {
        var expected = model(false);
        var actual = model(true);
        for (var model : List.of(expected, actual)) {
            model.warm();
            model.remove(18);
            model.run(82, null);
            assertEquals(List.of(18), model.removals);
            model.prune(18);
            model.run(83, null);
            model.run(84, null);
            assertEquals(81, model.tick(18).lithium$getLastTickTime());
        }
        assertEquivalent(expected, actual);
    }

    @Test
    void reopeningAtALivePositionCutDoesNotStampTheUnvisitedSuffixOrKeepTheOldPass() throws Exception {
        var expected = model(false);
        var actual = model(true);
        for (var model : List.of(expected, actual)) {
            model.warm();
            model.run(82, i -> {
                if (i != 12) return;
                model.remove(18);
                IslandBlockEntityTicks.useLiveTickerPositions(model.runtime.level);
            });
            assertEquals(List.of(18), model.removals);
            assertEquals(81, model.tick(18).lithium$getLastTickTime());
            assertNull(model.cell().chunk(0).sleep.active, "the abandoned merge still owns the chunk");
        }
        assertEquivalent(expected, actual);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnownedWakeDuringScanDoesNotLeaveAStaleCut(boolean afterDeferring) throws Exception {
        var model = model(true);
        model.run(71, null);
        var target = model.tick(18);
        var read = new CountDownLatch(1);
        var woken = new CountDownLatch(1);
        Runnable park = () -> {
            read.countDown();
            await(woken);
        };
        if (afterDeferring) target.deferredSleepRead = park;
        else target.removalRead = park;
        var pending = new FutureTask<>(() -> model.run(72, null), null);
        Thread.ofVirtual().start(pending);
        try {
            await(read);
            target.lithium$stopSleeping();
        } finally {
            woken.countDown();
        }
        pending.get(5, SECONDS);
        model.run(73, null);
        assertEquals(List.of(12, 18), model.turns);
        assertEquals(73, target.lithium$getLastTickTime());
    }

    @Test
    void randomSleepWakeRebindRegistrationRemovalAndChunkTogglingMatchAFullWalk() throws Exception {
        var expected = model(false);
        var actual = model(true);
        for (int seed = 0; seed < 300; seed++) {
            expected.reset();
            actual.reset();
            compareSeed(expected, actual, seed);
        }
    }

    private static void compareSeed(Model expected, Model actual, int seed) {
        Random random = new Random(seed);
        for (int round = 0; round < 40; round++) {
            int id = random.nextInt(actual.tickers.size());
            int chunk = random.nextInt(2);
            int operation = random.nextInt(8);
            int[] targets = random.ints(actual.tickers.size(), 0, actual.tickers.size()).toArray();
            boolean[] wake = new boolean[targets.length];
            for (int i = 0; i < wake.length; i++) wake[i] = random.nextBoolean();
            long time = round % 7 == 0 ? round - 40L : round;
            for (var model : List.of(expected, actual)) {
                switch (operation) {
                    case 0 -> model.tick(id).lithium$startSleeping();
                    case 1 -> model.tick(id).lithium$stopSleeping();
                    case 2 -> model.tick(id).rebind();
                    case 3 -> model.add(chunk, id % 4 != 0);
                    case 4 -> model.remove(id);
                    case 5 -> model.on[chunk] = !model.on[chunk];
                    case 6 -> model.tick(id).lithium$setLastTickTime(LithiumBlockEntityTickTime.NONE);
                    default -> model.run(time, i -> {
                        int target = targets[i];
                        model.observe(target, i);
                        if (wake[i]) model.tick(target).lithium$stopSleeping();
                        else model.tick(target).lithium$startSleeping();
                    });
                }
                if (round % 11 == 0) {
                    for (int removed : model.removals) model.prune(removed);
                }
            }
            assertEquivalent(expected, actual);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void assertEquivalent(Model expected, Model actual) {
        assertEquals(expected.turns, actual.turns, "tick order");
        assertEquals(expected.removals, actual.removals, "sweep order");
        assertEquals(expected.observations, actual.observations, "observed tick times");
        for (int i = 0; i < expected.tickers.size(); i++) {
            assertEquals(expected.tick(i).lithium$getLastTickTime(), actual.tick(i).lithium$getLastTickTime(),
                    "last tick time of registration " + i);
        }
    }

    private static final class Model {
        private final boolean optimized;
        final RegionizedServer runtime;
        private IntConsumer duringTick;
        final List<SimTicker> tickers = new ArrayList<>();
        final List<Integer> turns = new ArrayList<>();
        final List<Integer> removals = new ArrayList<>();
        final List<Long> observations = new ArrayList<>();
        final boolean[] on = {true, true};
        private final ArrayDeque<TickingBlockEntity> removed = new ArrayDeque<>();

        Model(boolean optimized, RegionizedServer runtime) {
            this.optimized = optimized;
            this.runtime = runtime;
            reset();
        }

        void reset() {
            runtime.beCells.clear();
            runtime.dirtyBeChunks.clear();
            runtime.beChunkSkipping = true;
            runtime.beSleepSkipping = optimized;
            Arrays.fill(on, true);
            tickers.clear();
            removals.clear();
            var cell = new BlockEntityTickerCell.Builder();
            for (int i = 0; i < 80; i++) {
                var ticker = new SimTicker(this, i, i % 2, i != 12);
                tickers.add(ticker);
                cell.add(ticker.chunk, ticker, ticker.sequence);
            }
            runtime.beCells.put(0, cell.build());
        }

        BlockEntityTickerCell cell() {
            return runtime.beCells.get(0);
        }

        void warm() {
            run(80, null);
            run(81, null);
        }

        SimTicker tick(int id) {
            return tickers.get(id);
        }

        void add(int chunk, boolean sleeping) {
            int sequence = tickers.size();
            var t = new SimTicker(this, sequence, chunk, sleeping);
            tickers.add(t);
            runtime.beCells.put(0, cell().append(chunk, t, sequence));
        }

        void prune(int id) {
            runtime.beCells.put(0, cell().without(Set.of(tick(id))));
        }

        void remove(int id) {
            var t = tick(id);
            t.removed = true;
            IslandBlockEntityTicks.notePotentialRemoval(runtime.level, t.chunk);
        }

        void observe(int... ids) {
            for (int id : ids) observations.add(tick(id).lithium$getLastTickTime());
        }

        void run(long time, IntConsumer duringTick) {
            turns.clear();
            removals.clear();
            observations.clear();
            this.duringTick = duringTick;
            var cell = cell();
            var lists = List.of(cell.chunk(0), cell.chunk(1));
            IslandBlockEntityTicks.tickMerged(runtime, lists, removed,
                    IslandBlockEntityTicks.ChunkTickGate.forTest(k -> on[(int) k], time));
            while (!removed.isEmpty()) removals.add(((SimTicker) removed.remove()).sequence);
            this.duringTick = null;
        }
    }

    private static final class SimTicker implements TickingBlockEntity, TickingBlockEntityWrapper,
            LithiumBlockEntityTickTime.Ticker, LithiumBlockEntityTickTime.Verified {
        final Model model;
        final int sequence;
        final int chunk;
        final BlockPos position;
        volatile boolean sleeping;
        boolean removed;
        int removalReads;
        long rawTime = -7L;
        volatile LithiumBlockEntityTickTime.Visit visit;
        Runnable removalRead;
        Runnable deferredSleepRead;

        private SimTicker(Model model, int sequence, int chunk, boolean sleeping) {
            this.model = model;
            this.sequence = sequence;
            this.chunk = chunk;
            this.position = new BlockPos(chunk << 4, 64, 0);
            this.sleeping = sleeping;
        }

        void rebind() {
            if (lithium$isSleeping()) lithium$stopSleeping();
        }

        @Override public void tick() {
            if (sleeping) return;
            model.turns.add(sequence);
            if (model.duringTick != null) model.duringTick.accept(sequence);
        }
        @Override public boolean isRemoved() {
            removalReads++;
            if (removalRead != null) {
                Runnable hook = removalRead;
                removalRead = null;
                hook.run();
            }
            return removed;
        }
        @Override public BlockPos getPos() { return position; }
        @Override public String getType() { return "test:wrapper"; }
        @Override public void lithium$setLastTickTime(long time) {
            rawTime = time;
            LithiumBlockEntityTickTime.explicitVisit(this);
        }
        @Override public long lithium$getLastTickTime() {
            return LithiumBlockEntityTickTime.readVisit(rawTime, this);
        }
        @Override public void lithium$startSleeping() { sleeping = true; }
        @Override public boolean lithium$isSleeping() {
            boolean flag = sleeping;
            if (visit != null && deferredSleepRead != null) {
                Runnable hook = deferredSleepRead;
                deferredSleepRead = null;
                hook.run();
            }
            return flag;
        }
        @Override public void lithium$stopSleeping() {
            sleeping = false;
            LithiumBlockEntityTickTime.wake(this);
        }
        @Override public LithiumBlockEntityTickTime.Visit fabrolia$sleepVisit() { return visit; }
        @Override public void fabrolia$sleepVisit(LithiumBlockEntityTickTime.Visit next) { visit = next; }
    }
}
