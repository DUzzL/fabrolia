package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTickRateManager;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;

import static org.junit.jupiter.api.Assertions.*;

@Isolated
class BlockEntityRegistrationRaceTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void registrationDuringWarmFoldSurvivesCarryRetirementAndColdReconstruction() throws Exception {
        registrationDuringFold(false);
    }

    @Test
    void registrationDuringColdFoldSurvivesCarryRetirementAndColdReconstruction() throws Exception {
        registrationDuringFold(true);
    }

    private static void registrationDuringFold(boolean cold) throws Exception {
        try (Fixture f = new Fixture()) {
            CounterTicker early = new CounterTicker(new BlockPos(1, 64, 1), f.level.lock);
            CounterTicker late = new CounterTicker(new BlockPos(2, 64, 1), f.level.lock);
            IslandBlockEntityTicks.setTickingBlockEntities(f.level, true);
            f.register(early);
            if (!cold) IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            SnapshotList pending = new SnapshotList();
            TestUnsafe.setField(f.level, Level.class, "pendingBlockEntityTickers", pending);
            // Ensure addAll obtains a nonempty snapshot in both warm and cold cases.
            if (cold) pending.add(early);
            else f.register(new CounterTicker(new BlockPos(3, 64, 1), f.level.lock));
            pending.armed = true;
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread maintenance = thread(() -> IslandBlockEntityTicks.preUnitMaintenance(
                    f.level, f.runtime), failure);
            RegionWorkerThread registration = new RegionWorkerThread(() -> {
                try { f.register(late); } catch (Throwable t) { failure.set(t); }
            }, "be-registration-race");
            registration.currentDomain = f.island.domain;
            try {
                maintenance.start();
                await(pending.captured);
                registration.start();
                awaitBlocked(registration);
            } finally {
                pending.release.countDown();
                maintenance.join(3_000);
                registration.join(3_000);
            }
            assertFalse(maintenance.isAlive());
            assertFalse(registration.isAlive());
            assertNull(failure.get());
            assertTrue(f.level.blockEntityTickers.contains(late)
                    || f.level.pendingBlockEntityTickers.contains(late));

            // The same-island registration ticks before Main has folded it.
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(1, late.ticks);
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(2, late.ticks, "folded and carried ticker must not tick twice");
            assertTrue(f.level.blockEntityTickers.contains(late));
            IslandBlockEntityTicks.setTickingBlockEntities(f.level, false);
            f.level.tickBlockEntities();
            assertEquals(3, late.ticks, "vanilla fallback lost or duplicated the registration");
            synchronized (f.level.lock) { f.runtime.releaseBeIndexForVanillaFallback(); }

            // Fallback discards the derived state, not the accepted registration.
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(4, late.ticks, "cold reconstruction lost the authoritative ticker");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void claimedMainRegistrationFollowsEarlierWorkerEvenBeforeFold(boolean fold) throws Exception {
        try (Fixture f = new Fixture()) {
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            Region adjacent = f.runtime.regionizer().regionForChunk(ChunkPos.pack(4, 0));
            adjacent.domain = f.island.domain;
            f.island.cells.add(adjacent.gridKey);
            var order = new ArrayList<String>();
            var first = new CounterTicker(new BlockPos(63, 64, 1), f.level.lock);
            var second = new CounterTicker(new BlockPos(65, 64, 1), f.level.lock);
            first.body = () -> order.add("worker");
            second.body = () -> order.add("Main");
            f.registerOnWorker(f.island, first);
            f.registerClaimed(second);
            if (fold) IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(List.of("worker", "Main"), order);
            order.clear();
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(List.of("worker", "Main"), order);
        }
    }

    @Test
    void coldRebuildNeverPublishesAnEmptyOrPartialIndexToAnEnteredUnit() throws Exception {
        try (Fixture f = new Fixture()) {
            CounterTicker first = new CounterTicker(new BlockPos(1, 64, 1), f.level.lock);
            CounterTicker second = new CounterTicker(new BlockPos(2, 64, 1), f.level.lock);
            f.register(first);
            f.register(second);
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            f.runtime.beCellsValid = false;
            first.pauseRebuild = true;
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread rebuilding = thread(() -> IslandBlockEntityTicks.preUnitMaintenance(
                    f.level, f.runtime), failure);
            first.rebuildThread = rebuilding;
            try {
                rebuilding.start();
                await(first.rebuilding);
                IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
                assertEquals(1, first.ticks);
                assertEquals(1, second.ticks);
            } finally {
                first.release.countDown();
                rebuilding.join(3_000);
            }
            assertFalse(rebuilding.isAlive());
            assertNull(failure.get());
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(2, first.ticks);
            assertEquals(2, second.ticks);
        }
    }

    @Test
    void capturedIndexPreservesCrossCellOrderThroughSleepRemovalAndColdRebuild() throws Exception {
        try (Fixture f = new Fixture()) {
            ArrayList<Integer> order = new ArrayList<>();
            CounterTicker first = new CounterTicker(new BlockPos(1, 64, 1), f.level.lock);
            CounterTicker sleeping = new CounterTicker(new BlockPos(65, 64, 1), f.level.lock);
            CounterTicker removed = new CounterTicker(new BlockPos(2, 64, 1), f.level.lock);
            CounterTicker last = new CounterTicker(new BlockPos(66, 64, 1), f.level.lock);
            CounterTicker[] tickers = {first, sleeping, removed, last};
            for (int i = 0; i < tickers.length; i++) {
                int id = i;
                tickers[i].body = () -> order.add(id);
                f.register(tickers[i]);
            }
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            ArrayList<BlockEntityTickerList> captured = new ArrayList<>(f.runtime.beCells.values());
            sleeping.sleeping = true;
            removed.removed = true;
            java.util.Queue<TickingBlockEntity> dead = new java.util.ArrayDeque<>();
            var gates = IslandBlockEntityTicks.ChunkTickGate.forLevel(f.level);
            IslandBlockEntityTicks.tickMerged(f.runtime, captured, dead, gates, null);
            assertEquals(java.util.List.of(0, 3), order);
            assertEquals(java.util.List.of(removed), new ArrayList<>(dead));

            // A stale unit keeps its ticker/sequence pairs after metadata release.
            synchronized (f.level.lock) { f.runtime.releaseBeIndexForVanillaFallback(); }
            f.level.blockEntityTickers.remove(removed);
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            sleeping.sleeping = false; // same registered wrapper, rebound to its live ticker
            order.clear();
            gates = IslandBlockEntityTicks.ChunkTickGate.forLevel(f.level);
            IslandBlockEntityTicks.tickMerged(f.runtime, captured, dead, gates, null);
            assertEquals(java.util.List.of(0, 1, 3), order);
            order.clear();
            // The pass snapshot gates by the ticker's CHUNK: (65,64,1) and
            // (66,64,1) share chunk (4,0); only that chunk leaves block-ticking.
            f.level.blockTicking = chunkKey -> chunkKey != net.minecraft.world.level.ChunkPos.pack(4, 0);
            IslandBlockEntityTicks.tickMerged(f.runtime, captured, dead,
                    IslandBlockEntityTicks.ChunkTickGate.forLevel(f.level), null);
            assertEquals(java.util.List.of(0), order,
                    "a non-block-ticking chunk skips exactly its own tickers");
            f.level.blockTicking = null;
            order.clear();
            IslandBlockEntityTicks.tickMerged(f.runtime,
                    new ArrayList<>(f.runtime.beCells.values()), dead, gates, null);
            assertEquals(java.util.List.of(0, 1, 3), order);
        }
    }

    @Test
    void unresolvedWorkerRegistrationStaysMainPendingUntilItWakes() throws Exception {
        try (Fixture f = new Fixture()) {
            CounterTicker sleeper = new CounterTicker(new BlockPos(1, 64, 1), f.level.lock);
            sleeper.sleeping = true;
            AtomicReference<Throwable> failure = new AtomicReference<>();
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try {
                    f.runtime.stashPendingBeAdd(sleeper);
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "be-posless-registration");
            worker.currentDomain = f.island.domain;
            worker.start();
            worker.join(5_000L);
            assertFalse(worker.isAlive());
            assertNull(failure.get());
            assertTrue(f.island.pendingUnitBes.isEmpty(),
                    "no position means no proof for a same-unit island mutation");
            f.runtime.drainPendingBeAdds();
            sleeper.sleeping = false;
            IslandBlockEntityTicks.tickMerged(f.runtime,
                    java.util.List.of(f.runtime.beCells.get(Long.MIN_VALUE)),
                    new java.util.ArrayDeque<>(),
                    IslandBlockEntityTicks.ChunkTickGate.forLevel(f.level), null);
            assertEquals(1, sleeper.ticks, "the unresolved registration must survive for Main");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aMovingPistonKeepsTickingAcrossTwoCutsBeforeTheNextFold(boolean ownerless) throws Exception {
        try (Fixture f = new Fixture(); var active = enableTopology(f)) {
            assertPistonProgressAcrossTwoCuts(f, ownerless);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejoiningTickerKeepsItsOrderWithATickerThatStayedOwned(boolean lostFirst) throws Exception {
        try (Fixture f = new Fixture(); var active = enableTopology(f)) {
            enterCell(f, 0);
            enterCell(f, 2);
            f.runtime.rebuildIslandsIfDirty();
            var firstOwner = f.runtime.islandOwnerOfChunk(0L);
            long leavingChunk = ChunkPos.pack(2 << 2, 0);
            assertSame(firstOwner, f.runtime.islandOwnerOfChunk(leavingChunk));
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);

            List<String> ran = new ArrayList<>();
            CounterTicker retained = new CounterTicker(new BlockPos(1, 64, 1), f.level.lock);
            CounterTicker rejoining = new CounterTicker(new BlockPos(129, 64, 1), f.level.lock);
            retained.body = () -> ran.add("retained");
            rejoining.body = () -> ran.add("rejoining");
            FutureTask<Void> registration = new FutureTask<>(() -> {
                f.register(lostFirst ? rejoining : retained);
                f.register(lostFirst ? retained : rejoining);
                return null;
            });
            RegionWorkerThread worker = new RegionWorkerThread(registration, "ordered-tickers");
            worker.currentDomain = firstOwner.domain;
            worker.start();
            registration.get(5, TimeUnit.SECONDS);

            f.runtime.onChunkFullTransition(leavingChunk, false, null);
            f.level.gameTime += 100;
            f.runtime.rebuildIslandsIfDirty();
            assertNull(f.runtime.islandOwnerOfChunk(leavingChunk));
            enterCell(f, 2);
            f.runtime.rebuildIslandsIfDirty();
            var rejoined = f.runtime.islandOwnerOfChunk(leavingChunk);
            assertSame(firstOwner, rejoined);

            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, rejoined);
            var expected = lostFirst ? List.of("rejoining", "retained") : List.of("retained", "rejoining");
            assertEquals(expected, ran, "a global interval must not reorder two registrations from one unit");
            ran.clear();
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, rejoined);
            assertEquals(expected, ran, "the regular fold keeps the same order and runs each wrapper once");
        }
    }

    @Test
    void aPetThatTeleportedBelongsOnlyToItsNewPartAfterASplit() throws Exception {
        try (Fixture f = new Fixture(); var active = enableTopology(f)) {
            for (int cell : new int[]{0, 2, 4}) enterCell(f, cell);
            f.runtime.rebuildIslandsIfDirty();
            long home = 0L, arrival = ChunkPos.pack(4 << 2, 0);
            assertSame(f.runtime.islandOwnerOfChunk(home), f.runtime.islandOwnerOfChunk(arrival));
            var pet = IslandRejoinTickMarkTest.tnt(f.runtime, 1, 0);
            pet.chunk = ChunkPos.unpack(arrival);

            f.runtime.onChunkFullTransition(ChunkPos.pack(2 << 2, 0), false, null);
            f.level.gameTime += 100;
            f.runtime.rebuildIslandsIfDirty();
            assertNotSame(f.runtime.islandOwnerOfChunk(home), f.runtime.islandOwnerOfChunk(arrival));
            assertFalse(f.runtime.regionizer().regionForChunk(home).entities.contains(pet));
            assertTrue(f.runtime.regionizer().regionForChunk(arrival).entities.contains(pet));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRebuildKeepsTheEarlierWorkerAheadOfClaimedMain(boolean replay) throws Exception {
        try (Fixture f = new Fixture(); var active = enableTopology(f)) {
            enterCell(f, 0);
            if (!replay) enterCell(f, 4);
            f.runtime.rebuildIslandsIfDirty();
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            var owners = f.runtime.islandRegistry.islands().iterator();
            var mainOwner = owners.next();
            var workerOwner = replay ? mainOwner : owners.next();
            var order = new ArrayList<String>();
            int workerX = (int) workerOwner.cells.iterator().nextLong() * 64;
            int mainX = (int) mainOwner.cells.iterator().nextLong() * 64;
            var first = new CounterTicker(new BlockPos(workerX + 1, 64, 0), f.level.lock);
            var second = new CounterTicker(new BlockPos(mainX + 2, 64, 0), f.level.lock);
            first.body = () -> order.add("worker");
            second.body = () -> order.add("Main");
            f.registerOnWorker(workerOwner, first);
            if (replay) f.runtime.deferCrossRegion(() -> f.register(second), second.pos);
            else f.registerClaimed(second);

            enterCell(f, 2);
            f.runtime.rebuildIslandsIfDirty();
            var owner = f.runtime.islandOwnerOfChunk(ChunkPos.pack(first.pos));
            assertSame(owner, f.runtime.islandOwnerOfChunk(ChunkPos.pack(second.pos)));
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, owner);
            assertEquals(List.of("worker", "Main"), order, "before the fold");
            order.clear();
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, owner);
            assertEquals(List.of("worker", "Main"), order, "after the fold");
        }
    }

    @Test
    void eachPassVisitsEligibleRegistrationsInOrderAcrossARebuildGap() throws Exception {
        List<String> failures = new ArrayList<>();
        // Bit i selects worker vs Main registration. Main-only additions become eligible on the fold.
        for (int workers = 0; workers < 4; workers++) {
            for (int leaving = 1; leaving <= 3; leaving++) {
                for (int fold = 0; fold < 3; fold++) {
                    try (Fixture f = new Fixture(); var active = enableTopology(f)) {
                        enterCell(f, 0);
                        enterCell(f, 2);
                        f.runtime.rebuildIslandsIfDirty();
                        var owner = f.runtime.islandOwnerOfChunk(0L);
                        IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
                        List<Integer> visits = new ArrayList<>();
                        List<Integer> eligible = new ArrayList<>();
                        for (int i = 0; i < 2; i++) {
                            int id = i;
                            int x = ((leaving >> i) & 1) * 128 + i + 1;
                            CounterTicker ticker = new CounterTicker(new BlockPos(x, 64, 1), f.level.lock);
                            ticker.body = () -> visits.add(id);
                            if ((workers & (1 << i)) != 0) {
                                FutureTask<Void> add = new FutureTask<>(() -> { f.register(ticker); return null; });
                                var worker = new RegionWorkerThread(add, "registration");
                                worker.currentDomain = owner.domain;
                                worker.start();
                                add.get(5, TimeUnit.SECONDS);
                                eligible.add(i);
                            } else {
                                f.register(ticker);
                            }
                        }
                        long lost = ChunkPos.pack(2 << 2, 0);
                        f.runtime.onChunkFullTransition(lost, false, null);
                        f.level.gameTime += 100;
                        f.runtime.rebuildIslandsIfDirty();
                        assertNull(f.runtime.islandOwnerOfChunk(lost));
                        if (fold == 0) IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
                        enterCell(f, 2);
                        f.runtime.rebuildIslandsIfDirty();
                        assertSame(owner, f.runtime.islandOwnerOfChunk(lost));
                        if (fold == 1) IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
                        for (int pass = 0; pass < 2; pass++) {
                            if (pass == 1 && fold == 2) IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
                            visits.clear();
                            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, owner);
                            List<Integer> expected = pass == 0 && fold == 2 ? eligible : List.of(0, 1);
                            if (!expected.equals(visits)) failures.add("workers=" + workers + ", leaving=" + leaving
                                    + ", fold=" + fold + ", pass=" + pass + ": expected " + expected + ", ran " + visits);
                        }
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), () -> String.join("\n", failures));
    }

    private static AutoCloseable enableTopology(Fixture f) throws Exception {
        MinecraftServer server = TestUnsafe.allocate(DedicatedServer.class);
        TestUnsafe.setUnchecked(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        TestUnsafe.setUnchecked(MinecraftServer.class, server, "tickRateManager", f.level.rate);
        TestUnsafe.setUnchecked(MinecraftServer.class, server, "levels", Map.of(Level.OVERWORLD, f.level));
        f.level.server = server;
        f.level.fabricatedBlockTicks = new TickDomainsProductionPathTest.TestLevelTicks<>();
        f.level.fabricatedFluidTicks = new TickDomainsProductionPathTest.TestLevelTicks<>();
        var active = TestUnsafe.field(RegionScheduler.class, "active");
        boolean wasActive = active.getBoolean(null);
        active.setBoolean(null, true);
        return () -> active.setBoolean(null, wasActive);
    }

    private static void assertPistonProgressAcrossTwoCuts(Fixture f, boolean ownerless) throws Exception {
        f.runtime.onChunkFullTransition(0L, true, null);
        if (!ownerless) {
            // Two increasingly large islands that can absorb the moving piston's cell in succession.
            for (int cell : new int[]{4, 5, -4, -5, -6, -7, -8}) enterCell(f, cell);
        }
        f.runtime.rebuildIslandsIfDirty();
        IslandRegistry.PIsland old = f.runtime.islandOwnerOfChunk(0L);
        assertNotNull(old);
        IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);

        BlockPos pos = new BlockPos(1, 64, 1);
        BlockState state = Blocks.MOVING_PISTON.defaultBlockState();
        var piston = new PistonMovingBlockEntity(pos, state,
                Blocks.QUARTZ_BLOCK.defaultBlockState(), Direction.EAST, true, false);
        CounterTicker wrapper = new CounterTicker(pos, f.level.lock) {
            @Override public boolean isRemoved() { return piston.isRemoved(); }
        };
        wrapper.body = () -> PistonMovingBlockEntity.tick(f.level, pos, state, piston);
        FutureTask<Void> first = new FutureTask<>(() -> {
            f.register(wrapper);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, old);
            return null;
        });
        RegionWorkerThread worker = new RegionWorkerThread(first, "new-moving-piston");
        worker.currentDomain = old.domain;
        worker.start();
        first.get(5, TimeUnit.SECONDS);
        assertEquals(0.5f, piston.getProgress(1.0f));
        assertEquals(1, wrapper.ticks);

        if (ownerless) {
            f.runtime.onChunkFullTransition(0L, false, null);
            f.level.gameTime += 100;
        } else {
            enterCell(f, 2);
        }
        f.runtime.rebuildIslandsIfDirty();
        IslandRegistry.PIsland intervening = f.runtime.islandOwnerOfChunk(0L);
        if (ownerless) {
            assertNull(intervening);
            f.runtime.onChunkFullTransition(0L, true, null);
        } else {
            assertNotNull(intervening);
            assertNotSame(old, intervening);
            enterCell(f, -2);
        }
        f.runtime.rebuildIslandsIfDirty();
        IslandRegistry.PIsland successor = f.runtime.islandOwnerOfChunk(0L);
        assertNotNull(successor);
        assertNotSame(intervening, successor);
        f.level.gameTime++;
        IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, successor);
        assertEquals(2, wrapper.ticks, "the first re-adopted phase still owes its moving piston a tick");
        assertEquals(1.0f, piston.getProgress(1.0f));
        assertEquals(f.level.gameTime, piston.getLastTicked());

        IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
        IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, successor);
        assertEquals(3, wrapper.ticks, "folding the wrapper must not run it twice in one phase");
        assertTrue(piston.isRemoved());
    }

    private static void enterCell(Fixture f, int x) {
        f.runtime.onChunkFullTransition(ChunkPos.pack(x << 2, 0), true, null);
    }

    private static final class SnapshotList extends ArrayList<TickingBlockEntity> {
        final CountDownLatch captured = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        boolean armed;
        @Override public Object[] toArray() {
            Object[] snapshot = super.toArray();
            if (armed) {
                armed = false;
                captured.countDown();
                await(release);
            }
            return snapshot;
        }
    }

    @Test
    void receivingHopperSeesOnlyWrappersAlreadyVisitedInThisPass() throws Exception {
        try (Fixture f = new Fixture()) {
            class ClockTicker extends CounterTicker implements net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper {
                long lastVisit;
                boolean asleep;
                ClockTicker(int x) { super(new BlockPos(x, 64, 1), f.level.lock); }
                public void lithium$setLastTickTime(long time) { lastVisit = time; }
                public long lithium$getLastTickTime() { return lastVisit; }
                public void lithium$startSleeping() { asleep = true; }
                public boolean lithium$isSleeping() { return asleep; }
                public void lithium$stopSleeping() { asleep = false; }
                @Override public void tick() { if (!asleep) super.tick(); }
            }
            ClockTicker before = new ClockTicker(1), after = new ClockTicker(2), border = new ClockTicker(16);
            CounterTicker sender = new CounterTicker(new BlockPos(3, 64, 1), f.level.lock);
            before.lithium$startSleeping();
            after.lithium$startSleeping();
            f.level.blockTicking = key -> key == 0;
            f.level.gameTime = 27;
            sender.body = () -> {
                assertEquals(27, before.lastVisit);
                assertEquals(0, after.lastVisit);
            };
            for (CounterTicker ticker : new CounterTicker[]{before, sender, after, border}) f.register(ticker);
            IslandBlockEntityTicks.preUnitMaintenance(f.level, f.runtime);
            IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
            assertEquals(1, sender.ticks);
            assertEquals(27, after.lastVisit);
            assertEquals(0, before.ticks + after.ticks);
            assertEquals(0, border.lastVisit);

            var receiver = new net.caffeinemc.mods.lithium.common.block.entity.SleepingBlockEntity() {
                public net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper lithium$getTickWrapper() { return after; }
                public void lithium$setTickWrapper(net.caffeinemc.mods.lithium.common.block.entity.TickingBlockEntityWrapper unused) { throw new AssertionError(); }
            };
            for (long newTime : new long[]{27, 11}) {
                LithiumBlockEntityTickTime.clearHopperVisit(receiver);
                f.level.gameTime = newTime;
                sender.body = () -> {
                    assertEquals(newTime, before.lastVisit);
                    assertTrue(after.lastVisit < newTime, "old owner must not count as a visit in the new pass");
                };
                IslandBlockEntityTicks.tickIslandCells(f.level, f.runtime, f.island);
                assertEquals(newTime, after.lastVisit);
                assertTrue(after.asleep);
            }
        }
    }

    private static class CounterTicker implements TickingBlockEntity {
        final BlockPos pos;
        final Object registryLock;
        final CountDownLatch rebuilding = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile Thread rebuildThread;
        volatile boolean pauseRebuild;
        int ticks;
        boolean sleeping;
        boolean removed;
        Runnable body;
        CounterTicker(BlockPos pos, Object registryLock) {
            this.pos = pos;
            this.registryLock = registryLock;
        }
        @Override public void tick() {
            assertFalse(Thread.holdsLock(registryLock), "ticker callback under registry exclusion");
            ticks++;
            if (body != null) body.run();
        }
        @Override public boolean isRemoved() { return removed; }
        @Override public BlockPos getPos() {
            if (pauseRebuild && Thread.currentThread() == rebuildThread) {
                rebuilding.countDown();
                await(release);
            }
            return sleeping ? null : pos;
        }
        @Override public String getType() { return "test:registry"; }
    }

    private static final class TestLevel extends TickDomainsProductionPathTest.TestLevel
            implements BlockEntityTickerAccess, BlockTickingPassAccess {
        MinecraftServer server;
        Object lock;
        ServerTickRateManager rate;
        long gameTime;
        /** Pass snapshot answer; null = every chunk block-ticking. */
        java.util.function.LongPredicate blockTicking;
        @Override public Object fabrolia$blockEntityTickerLock() { return lock; }
        @Override public MinecraftServer getServer() { return server; }
        @Override public List<Entity> getEntities(Entity excluded, AABB area) { return List.of(); }
        @Override public void removeBlockEntity(BlockPos pos) {}
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.AIR.defaultBlockState(); }
        @Override public ServerTickRateManager tickRateManager() { return rate; }
        @Override public long getGameTime() { return gameTime; }
        @Override public boolean shouldTickBlocksAt(BlockPos pos) { return true; }
        @Override public java.util.function.LongPredicate fabrolia$blockTickingPass() {
            java.util.function.LongPredicate pass = blockTicking;
            return pass != null ? pass : chunkKey -> true;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final TestLevel level;
        final RegionizedServer runtime;
        final IslandRegistry.PIsland island = new IslandRegistry.PIsland(101, 0);
        final Map<ServerLevel, RegionizedServer> runtimes;
        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
            level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
            level.lock = new Object();
            level.rate = new ServerTickRateManager(null);
            TestUnsafe.setField(level, Level.class, "blockEntityTickers", new ArrayList<TickingBlockEntity>());
            TestUnsafe.setField(level, Level.class, "pendingBlockEntityTickers", new ArrayList<TickingBlockEntity>());
            runtime = new RegionizedServer(level, new RegionGrid(2));
            runtime.asyncActive = true;
            Region region = runtime.regionizer().regionForChunk(0L);
            island.domain.owner = island;
            region.domain = island.domain;
            island.cells.add(region.gridKey);
            Field mapField = RegionScheduler.class.getDeclaredField("PER_LEVEL");
            mapField.setAccessible(true);
            runtimes = (Map<ServerLevel, RegionizedServer>) mapField.get(null);
            runtimes.put(level, runtime);
        }
        void register(TickingBlockEntity ticker) {
            IslandBlockEntityTicks.registerTicker(level, ticker, () -> level.addBlockEntityTicker(ticker));
        }
        void registerOnWorker(IslandRegistry.PIsland owner, TickingBlockEntity ticker) throws Exception {
            var registration = new FutureTask<Void>(() -> register(ticker), null);
            var worker = new RegionWorkerThread(registration, "register-first");
            worker.currentDomain = owner.domain;
            worker.start();
            registration.get(5, TimeUnit.SECONDS);
        }
        void registerClaimed(TickingBlockEntity ticker) {
            Object fence = new Object();
            runtime.installGlobalFenceIntent(fence);
            runtime.publishGlobalAllClaimsOwnership(fence);
            try {
                register(ticker);
            } finally {
                runtime.clearGlobalAllClaimsOwnership(fence);
                runtime.clearGlobalFenceIntent(fence);
            }
        }
        @Override public void close() { runtimes.remove(level); }
    }

    private static Thread thread(Runnable body, AtomicReference<Throwable> failure) {
        return new Thread(() -> {
            try { body.run(); } catch (Throwable t) { failure.set(t); }
        }, "be-maintenance-race");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(3, TimeUnit.SECONDS), "timed out at registry race boundary");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED
                && System.nanoTime() < deadline) Thread.sleep(1);
        assertEquals(Thread.State.BLOCKED, thread.getState(), "registration escaped the pending flush");
    }
}
