package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.testsupport.TestSources;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Audit D-14: Main rejoining a loaded raider to its raid holds the raid island's claim. */
@Isolated
final class RaiderLoadClaimTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void aRaiderWithoutRaidLoadsInline() {
        AtomicBoolean loaded = new AtomicBoolean();
        RaiderLoadClaim.runLoad(null, OptionalInt.empty(), () -> loaded.set(true));
        assertTrue(loaded.get());
    }

    @Test
    void loadClaimsTheRaidIslandOnMain() throws Exception {
        String mixin = TestSources.fabroliaSource("common/mixin/entity/RaiderMixin.java");
        assertTrue(mixin.contains("@WrapMethod(method = \"readAdditionalSaveData\")")
                && mixin.contains("input.getInt(\"RaidId\")")
                && mixin.contains("RaiderLoadClaim.runLoad(level,"));
        String helper = TestSources.fabroliaSource("common/regions/RaiderLoadClaim.java");
        int owner = helper.indexOf("rs.islandOwnerOfChunk(ChunkPos.pack(raid.getCenter()))");
        int held = helper.indexOf("IslandCommands.mainFenceOwns(owner)", owner);
        int claim = helper.indexOf("IslandCommands.mainClaim(owner);", held);
        int load = helper.indexOf("load.run();", claim);
        int release = helper.indexOf("IslandCommands.mainRelease(owner);", load);
        assertTrue(owner >= 0 && held > owner && claim > held && load > claim && release > load);
    }

    /**
     * 2026-10-30 wedge: a raider load pumped from a still-ACQUIRING global fence
     * found its island claimed by this very thread (frame ledger, not MAIN_HELD,
     * and fenceWindowHeld is false before HELD) and spun in mainClaim until the
     * watchdog killed the server.
     */
    @Test
    void anAcquiringFenceFrameOwnsItsClaimedIslandsExactly() throws Exception {
        Class<?> frameClass = Class.forName(IslandCommands.class.getName() + "$GlobalFenceFrame");
        var ctor = frameClass.getDeclaredConstructor(Thread.class, IslandRegistry.PIsland.class);
        ctor.setAccessible(true);
        Object frame = ctor.newInstance(Thread.currentThread(), null);
        var claims = frameClass.getDeclaredField("claims");
        claims.setAccessible(true);
        var active = IslandCommands.class.getDeclaredField("ACTIVE_FENCE");
        active.setAccessible(true);

        IslandRegistry.PIsland claimed = new IslandRegistry.PIsland(901L, 0L);
        IslandRegistry.PIsland other = new IslandRegistry.PIsland(902L, 0L);
        Object previous = active.get(null);
        try {
            assertFalse(IslandCommands.mainFenceOwns(claimed), "no frame owns nothing");
            active.set(null, frame);
            assertFalse(IslandCommands.mainFenceOwns(claimed), "not claimed yet");
            claimed.unitClaim.set(true);
            claimed.noteClaim("fence");
            @SuppressWarnings("unchecked")
            java.util.List<IslandRegistry.PIsland> list = (java.util.List<IslandRegistry.PIsland>) claims.get(frame);
            list.add(claimed);
            // Still ACQUIRING: the window is not held, yet the claimed island is ours.
            assertFalse(IslandCommands.fenceWindowHeld());
            assertTrue(IslandCommands.mainFenceOwns(claimed));
            assertFalse(IslandCommands.mainFenceOwns(other), "an island the frame did not claim");
            // The non-reentrant claim must fail loud instead of waiting on itself.
            assertThrows(IllegalStateException.class, () -> IslandCommands.mainClaim(claimed));
            assertFalse(IslandCommands.mainClaimScoped(claimed), "scoped claim inherits the fence");
            // A foreign thread never borrows the frame.
            boolean[] foreign = new boolean[1];
            Thread t = new Thread(() -> foreign[0] = IslandCommands.mainFenceOwns(claimed));
            t.start();
            t.join();
            assertFalse(foreign[0]);
        } finally {
            active.set(null, previous);
            claimed.clearClaim();
            claimed.unitClaim.set(false);
        }
    }

    @Test
    void raiderLoadPumpedDuringLevelQuiesceInheritsAlreadyClaimedIsland() throws Exception {
        runDuringLevelQuiescePump((f, free, busy, loaded) ->
                RaiderLoadClaim.runLoad(f.level, OptionalInt.of(1), () -> loaded.set(true)));
    }

    @Test
    void nestedLevelQuiesceDuringPumpRetriesAndKeepsAllClaims() throws Exception {
        runDuringLevelQuiescePump((f, free, busy, ran) -> {
            boolean took = f.runtime.quiesceAllIslands();
            if (took) f.runtime.releaseAllIslands();
            ran.set(true);
        });
    }

    @FunctionalInterface
    private interface PumpTask {
        void run(RegionPreparationRoutedCommandTest.Fixture f,
                 IslandRegistry.PIsland free, IslandRegistry.PIsland busy, AtomicBoolean ran);
    }

    private static void runDuringLevelQuiescePump(PumpTask task) throws Exception {
        BlockPos near = new BlockPos(8, 64, 8);
        BlockPos far = new BlockPos(40_000, 64, 40_000);
        RegionGrid grid = new RegionGrid(RegionGrid.DEFAULT_SHIFT);
        Object prevGrid = TestUnsafe.get(RegionScheduler.class, null, "grid");
        boolean prevAsyncLive = (boolean) TestUnsafe.get(RegionScheduler.class, null, "asyncLive");
        try (var f = new RegionPreparationRoutedCommandTest.Fixture(
                ProbeLevel.class, 1, new long[]{grid.keyFor(ChunkPos.pack(far))})) {
            Queue<Runnable> chunkTasks = installChunkPump(f, grid, near, far);
            f.pool.start();
            List<IslandRegistry.PIsland> order = new ArrayList<>(f.runtime.islandRegistry.islands());
            IslandRegistry.PIsland free = order.get(0);
            IslandRegistry.PIsland busy = order.get(1);
            ((ProbeLevel) f.level).raids = new OneRaid(free == f.island ? near : far);
            busy.unitClaim.set(true);
            AtomicBoolean ran = new AtomicBoolean();
            chunkTasks.add(() -> task.run(f, free, busy, ran));

            CountDownLatch done = new CountDownLatch(1);
            Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(60);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    busy.unitClaim.set(false);
                }
            });
            Thread watchdog = new Thread(() -> {
                try {
                    if (!done.await(2, TimeUnit.SECONDS)) {
                        f.pool.publishFatalFailure(new AssertionError("level quiesce hung in chunk pump"));
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            releaser.start();
            watchdog.start();
            try {
                assertTrue(f.runtime.quiesceAllIslands());
                assertTrue(ran.get(), "pumped chunk task ran");
                assertTrue(f.runtime.currentThreadHoldsAllClaims());
                assertTrue(free.unitClaim.get(), "first island remains claimed");
                assertTrue(busy.unitClaim.get(), "second island remains claimed");
                assertFalse(IslandCommands.mainHoldsAnyClaim(), "no stale MAIN_HELD registration");
                f.runtime.releaseAllIslands();
            } finally {
                done.countDown();
                releaser.join();
                watchdog.join();
            }
            assertFalse(free.unitClaim.get());
            assertFalse(busy.unitClaim.get());
            assertFalse(IslandCommands.mainHoldsAnyClaim());
        } finally {
            TestUnsafe.set(RegionScheduler.class, null, "grid", prevGrid);
            TestUnsafe.set(RegionScheduler.class, null, "asyncLive", prevAsyncLive);
        }
    }

    private static Queue<Runnable> installChunkPump(RegionPreparationRoutedCommandTest.Fixture f,
                                                    RegionGrid grid, BlockPos near, BlockPos far) throws Exception {
        Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        ProbeChunks chunks = TestUnsafe.allocate(ProbeChunks.class);
        ServerChunkCache.MainThreadExecutor executor = TestUnsafe.allocate(ServerChunkCache.MainThreadExecutor.class);
        TestUnsafe.set(ServerChunkCache.class, chunks, "distanceManager", TestUnsafe.allocate(ProbeTickets.class));
        TestUnsafe.set(ServerChunkCache.class, chunks, "chunkMap", TestUnsafe.allocate(ProbeChunkMap.class));
        TestUnsafe.set(ServerChunkCache.class, chunks, "lightEngine", TestUnsafe.allocate(ProbeLight.class));
        TestUnsafe.set(ServerChunkCache.class, chunks, "mainThread", Thread.currentThread());
        TestUnsafe.set(ServerChunkCache.class, chunks, "mainThreadProcessor", executor);
        TestUnsafe.set(ServerChunkCache.MainThreadExecutor.class, executor, "this$0", chunks);
        TestUnsafe.set(BlockableEventLoop.class, executor, "pendingRunnables", tasks);
        ((ProbeLevel) f.level).chunks = chunks;
        TestUnsafe.set(Level.class, f.level, "dimension", Level.OVERWORLD);
        TestUnsafe.set(MinecraftServer.class, f.server, "levels", Map.of(Level.OVERWORLD, f.level));
        Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
        cells.put(grid.keyFor(ChunkPos.pack(near)), f.island.domain);
        cells.put(grid.keyFor(ChunkPos.pack(far)), f.extra.getFirst().domain);
        TestUnsafe.set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
        TestUnsafe.set(RegionizedServer.class, f.runtime, "quiescedIslands", new ArrayList<>());
        TestUnsafe.set(RegionScheduler.class, null, "grid", grid);
        TestUnsafe.set(RegionScheduler.class, null, "asyncLive", true);
        return tasks;
    }

    private static final class OneRaid extends Raids {
        private final Raid raid;

        OneRaid(BlockPos center) {
            this.raid = new Raid(center, Difficulty.NORMAL);
        }

        @Override
        public Raid get(int id) {
            return raid;
        }
    }

    private static final class ProbeLevel extends ServerLevel {
        ServerChunkCache chunks;
        Raids raids;

        private ProbeLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ServerChunkCache getChunkSource() { return chunks; }
        @Override public Raids getRaids() { return raids; }
    }

    private static final class ProbeChunks extends ServerChunkCache {
        private ProbeChunks() { super(null, null, null, null, null, null, 0, 0, false, null); }
    }

    private static final class ProbeChunkMap extends ChunkMap {
        private ProbeChunkMap() { super(null, null, null, null, null, null, null, null, null, null, 0, false); }
        @Override protected boolean promoteChunkMap() { return false; }
        @Override public void runGenerationTasks() {}
    }

    private static final class ProbeTickets extends DistanceManager {
        private ProbeTickets() { super(null, null, null); }
        @Override public boolean runAllUpdates(ChunkMap map) { return false; }
        @Override protected boolean isChunkToRemove(long chunk) { return false; }
        @Override protected ChunkHolder getChunk(long chunk) { return null; }
        @Override protected ChunkHolder updateChunkScheduling(long chunk, int level, ChunkHolder holder, int oldLevel) {
            return holder;
        }
    }

    private static final class ProbeLight extends ThreadedLevelLightEngine {
        private ProbeLight() { super(null, null, false, null, null); }
        @Override public void tryScheduleUpdate() {}
    }
}
