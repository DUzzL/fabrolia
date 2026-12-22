package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import static com.axalotl.fabrolia.common.regions.ScheduledTickIslandAdmission.HOLD_LIMIT_NANOS;
import static com.axalotl.fabrolia.common.regions.ScheduledTickIslandAdmission.HOLD_USED_UP;
import static com.axalotl.fabrolia.common.regions.ScheduledTickIslandAdmission.NOT_HELD;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a due redstone tick in a chunk that is not ready holds its island, and when it gets vanilla's
 * refusal (its container waits, everything else runs).
 */
class ScheduledTickHoldTest {
    private static final ChunkPos REFUSED = new ChunkPos(1, 1);
    private static final ChunkPos READY = new ChunkPos(2, 2);
    private static final long NOW = 100;

    @BeforeAll
    static void bootstrap() { TickDomainsProductionPathTest.bootstrapMinecraft(); }

    @Test
    void aChunkThatIsAboutToTickHoldsTheIsland() throws Exception {
        Fixture f = new Fixture(31);
        f.unit(() -> {
            assertFalse(f.preflight());
            assertFalse(f.run(true));
        });
        assertTrue(f.ran.isEmpty(), "no part of the unit runs");
        assertEquals(1L, f.refused.hold & 1L, "the hold has a start");
    }

    /** simulation-distance >= view-distance + 2: the clock's chunk is simulated but only loaded to FULL. */
    @Test
    void aChunkThatIsOnlyLoadedNeverHoldsTheIsland() throws Exception {
        Fixture f = new Fixture(33);
        f.unit(() -> {
            assertTrue(f.preflight());
            assertTrue(f.run(true));
        });
        assertEquals(List.of(f.other.pos()), f.ran, "everything else runs");
        assertSame(f.pulse, f.refused.peek(), "its own tick waits");
        assertEquals(NOT_HELD, f.refused.hold);
    }

    /** An entity file that cannot be read: the chunk never becomes ready. */
    @Test
    void aHoldEndsAtItsLimitAndStartsAfreshOnceTheChunkWasReady() throws Exception {
        Fixture f = new Fixture(31);
        f.refused.hold = System.nanoTime() - HOLD_LIMIT_NANOS | 1L;
        f.unit(() -> {
            assertTrue(f.preflight());
            assertTrue(f.run(true));
        });
        assertEquals(HOLD_USED_UP, f.refused.hold);
        assertEquals(List.of(f.other.pos()), f.ran);
        assertSame(f.pulse, f.refused.peek());

        f.ticks.check = chunk -> true;
        f.unit(() -> assertTrue(f.run(true)));
        assertEquals(List.of(f.other.pos(), f.pulse.pos()), f.ran, "the waiting tick runs");
        assertEquals(NOT_HELD, f.refused.hold);
    }

    @Test
    void aSprintFrameNeverHolds() throws Exception {
        Fixture f = new Fixture(31);
        f.unit(() -> assertTrue(f.run(false)));
        assertEquals(List.of(f.other.pos()), f.ran);
        assertSame(f.pulse, f.refused.peek());
        assertEquals(NOT_HELD, f.refused.hold);
    }

    @Test
    void holdStates() {
        long start = ScheduledTickIslandAdmission.nextHoldState(NOT_HELD, 10L);
        assertEquals(11L, start);
        assertEquals(start, ScheduledTickIslandAdmission.nextHoldState(start, start + HOLD_LIMIT_NANOS - 1));
        assertEquals(HOLD_USED_UP, ScheduledTickIslandAdmission.nextHoldState(start, start + HOLD_LIMIT_NANOS));
        assertEquals(HOLD_USED_UP, ScheduledTickIslandAdmission.nextHoldState(HOLD_USED_UP, 0L));
        assertTrue(ScheduledTickIslandAdmission.nextHoldState(NOT_HELD, -4L) < 0L, "nanoTime may be negative");
    }

    private static final class Fixture {
        final TestLevel level = TestUnsafe.allocate(TestLevel.class);
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(3));
        final TickDomainsProductionPathTest.TestLevelTicks<Block> ticks = new TickDomainsProductionPathTest.TestLevelTicks<>();
        final IslandRegistry.PIsland owner;
        final PulseTicks refused = new PulseTicks();
        final ScheduledTick<Block> pulse = tick(Blocks.OBSERVER, REFUSED);
        final ScheduledTick<Block> other = tick(Blocks.OBSERVER, READY);
        final List<BlockPos> ran = new ArrayList<>();

        Fixture(int loadingLevel) throws Exception {
            level.fabricatedLevelData = new TickDomainsProductionPathTest.TestLevelData(NOW);
            level.fabricatedGameTime = NOW;
            level.chunks = TestUnsafe.allocate(ServerChunkCache.class);
            TestChunkMap map = TestUnsafe.allocate(TestChunkMap.class);
            map.holder = TestUnsafe.allocate(LoadingHolder.class);
            map.holder.level = loadingLevel;
            map.distance = TestUnsafe.allocate(AlwaysSimulated.class);
            TestUnsafe.set(ServerChunkCache.class, level.chunks, "chunkMap", map);
            long cell = runtime.regionizer().grid.keyFor(REFUSED.pack());
            runtime.islandRegistry.applyRebuildCells(List.of(LongArrayList.of(cell)), NOW);
            owner = runtime.islandRegistry.byCell(cell);
            owner.level = level;
            Region region = runtime.regionizer().regionForGridKey(cell);
            region.fullChunkCount.set(1);
            region.domain = owner.domain;
            ticks.next.defaultReturnValue(Long.MAX_VALUE);
            ticks.check = chunk -> chunk != REFUSED.pack();
            install(refused, pulse);
            install(new PulseTicks(), other);
            runtime.blockTicksAccess = ticks;
            runtime.blockTicker = (BiConsumer<BlockPos, Block>) (pos, block) -> ran.add(pos);
        }

        private void install(PulseTicks container, ScheduledTick<Block> tick) {
            container.fabrolia$setDomain(owner.id, owner.gen);
            container.schedule(tick);
            long chunk = ChunkPos.pack(tick.pos());
            ticks.containers.put(chunk, container);
            ticks.next.put(chunk, NOW);
        }

        boolean preflight() { return IslandScheduledTicks.preflightIslandScheduled(runtime, owner.domain, NOW); }

        boolean run(boolean mayHold) {
            return IslandScheduledTicks.runIslandScheduled(runtime, owner.domain, NOW, mayHold);
        }

        void unit(Runnable body) throws Exception {
            Throwable[] failure = new Throwable[1];
            RegionWorkerThread worker = new RegionWorkerThread(() -> {
                try {
                    assertTrue(owner.tryClaimAutonomousWork());
                    owner.noteClaim("scheduled-hold-test");
                    body.run();
                } catch (Throwable thrown) {
                    failure[0] = thrown;
                } finally {
                    owner.clearClaim();
                    owner.unitClaim.set(false);
                }
            }, "scheduled-hold-worker");
            worker.currentDomain = owner.domain;
            worker.start();
            worker.join(10_000);
            assertFalse(worker.isAlive());
            if (failure[0] != null) throw new AssertionError(failure[0]);
        }

        private static ScheduledTick<Block> tick(Block type, ChunkPos chunk) {
            return new ScheduledTick<>(type, chunk.getBlockAt(5, 64, 5), NOW, TickPriority.NORMAL, chunk.x());
        }
    }

    private static final class PulseTicks extends LevelChunkTicks<Block>
            implements FabroliaTickDomain, CausalScheduledTickIndex {
        private long id;
        private long gen;
        long hold;
        @Override public long fabrolia$domainIsland() { return id; }
        @Override public long fabrolia$domainGen() { return gen; }
        @Override public void fabrolia$setDomain(long id, long gen) { this.id = id; this.gen = gen; }
        @Override public boolean fabrolia$mayContainPulseSensitiveTick() { return true; }
        @Override public void fabrolia$markPulseSensitiveTick() {}
        @Override public long fabrolia$holdState() { return hold; }
        @Override public void fabrolia$setHoldState(long state) { hold = state; }
    }

    private static final class TestLevel extends TickDomainsProductionPathTest.TestLevel {
        ServerChunkCache chunks;
        private TestLevel() { throw new AssertionError("allocated"); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
    }

    private static final class TestChunkMap extends ChunkMap {
        LoadingHolder holder;
        net.minecraft.server.level.DistanceManager distance;
        TestChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected ChunkHolder getVisibleChunkIfPresent(long key) { return holder; }
        @Override public net.minecraft.server.level.DistanceManager getDistanceManager() { return distance; }
    }

    private static final class AlwaysSimulated extends DistanceManager {
        AlwaysSimulated() { super(null, Runnable::run, Runnable::run); }
        @Override public boolean inEntityTickingRange(long key) { return true; }
        @Override protected boolean isChunkToRemove(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder getChunk(long key) { throw new AssertionError(); }
        @Override protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder chunk, int oldLevel) {
            throw new AssertionError();
        }
    }

    private static final class LoadingHolder extends ChunkHolder {
        int level;
        LoadingHolder() { super(null, 0, null, null, null, null); }
        @Override public int getTicketLevel() { return level; }
    }
}
