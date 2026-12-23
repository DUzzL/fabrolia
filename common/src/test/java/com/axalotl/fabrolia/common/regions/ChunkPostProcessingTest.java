package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import example.foreignmod.ForeignMod;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ChunkPostProcessing} with a real island, claim and lane. */
@Isolated
final class ChunkPostProcessingTest {

    private static final ChunkPos HOME = new ChunkPos(1, 1);
    private static final ChunkPos NOBODYS = new ChunkPos(400, 400);
    /** The flags of vanilla's own call: the clients are left out. */
    private static final int VANILLA_FLAGS = 276;

    @BeforeAll
    static void bootstrapMinecraft() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void theWorkOfANewChunkHasTheClaimOfItsIsland() throws Exception {
        try (World world = new World()) {
            TestChunk chunk = world.newChunk(HOME);
            int[] runs = {0};
            Runnable work = () -> {
                runs[0]++;
                assertTrue(IslandCommands.mainHolds(world.home));
                assertEquals(VANILLA_FLAGS, ChunkPostProcessing.updateFlags(VANILLA_FLAGS), "nobody has the chunk yet");
            };
            ChunkPostProcessing.run(world.level, chunk, work);
            assertEquals(1, runs[0]);
            assertFalse(world.home.unitClaim.get());

            // A chunk callback while Main has the island already.
            assertTrue(IslandCommands.tryMainClaim(world.home));
            ChunkPostProcessing.run(world.level, chunk, work);
            assertTrue(IslandCommands.mainHolds(world.home));
            IslandCommands.mainRelease(world.home);
            assertEquals(2, runs[0]);
            assertTrue(world.f.tasks.isEmpty());
        }
    }

    @Test
    void aChunkWithNothingToDoOrWithoutAnIslandNeedsNoClaim() throws Exception {
        try (World world = new World()) {
            world.home.unitClaim.set(true);
            int[] runs = {0};
            TestChunk saved = world.newChunk(HOME);
            saved.marks[0].clear();
            ChunkPostProcessing.run(world.level, saved, () -> runs[0]++);
            assertEquals(1, runs[0]);
            ChunkPostProcessing.run(world.level, world.newChunk(NOBODYS), () -> runs[0]++);
            assertEquals(2, runs[0]);
            assertFalse(RegionScheduler.drainReadyMainTracking());

            saved.pending.put(BlockPos.ZERO, new CompoundTag());
            assertFalse(ChunkPostProcessing.isDone(saved));
            saved.pending.clear();
            assertTrue(ChunkPostProcessing.isDone(saved));
            TestUnsafe.set(ChunkAccess.class, saved, "upgradeData", TestUnsafe.allocate(UpgradeData.class));
            assertFalse(ChunkPostProcessing.isDone(saved));
        }
    }

    @Test
    void theWorkFollowsWhenTheTickOfTheIslandIsOver() throws Exception {
        try (World world = new World()) {
            TestChunk chunk = world.newChunk(HOME);
            int[] runs = {0};
            world.home.unitClaim.set(true);
            ChunkPostProcessing.run(world.level, chunk, () -> {
                runs[0]++;
                assertTrue(IslandCommands.mainHolds(world.home));
                assertEquals(VANILLA_FLAGS | 2, ChunkPostProcessing.updateFlags(VANILLA_FLAGS),
                        "clients that have the chunk must see the change");
            });
            world.runMainTasks();
            assertEquals(0, runs[0], "Main neither waits nor works beside the island");
            world.home.unitClaim.set(false);
            assertTrue(RegionScheduler.drainReadyMainTracking());
            assertEquals(1, runs[0]);
            assertFalse(world.home.unitClaim.get());
            assertEquals(VANILLA_FLAGS, ChunkPostProcessing.updateFlags(VANILLA_FLAGS));
            assertFalse(RegionScheduler.drainReadyMainTracking());
        }
    }

    @Test
    void aChunkThatIsGoneKeepsItsWorkForTheNextLoad() throws Exception {
        try (World world = new World()) {
            world.home.unitClaim.set(true);
            int[] runs = {0};
            ChunkPostProcessing.run(world.level, world.newChunk(HOME), () -> runs[0]++);
            world.newChunk(HOME);
            world.home.unitClaim.set(false);
            assertTrue(RegionScheduler.drainReadyMainTracking());
            assertEquals(0, runs[0]);
        }
    }

    /** Vanilla leaves the chunk as it is and goes on. */
    @Test
    void anExceptionInLateWorkDoesNotStopTheServer() throws Exception {
        try (World world = new World()) {
            world.home.unitClaim.set(true);
            ChunkPostProcessing.run(world.level, world.newChunk(HOME), () -> {
                throw ForeignMod.exception("a fluid of some mod");
            });
            world.home.unitClaim.set(false);
            assertTrue(RegionScheduler.drainReadyMainTracking());
            assertNull(RegionScheduler.workerFailureOrNull());
            assertFalse(world.home.unitClaim.get());
            assertEquals(VANILLA_FLAGS, ChunkPostProcessing.updateFlags(VANILLA_FLAGS));
        }
    }

    private static final class World implements AutoCloseable {
        final Fixture f = new Fixture(TestLevel.class, 1, new long[0]);
        final TestLevel level = (TestLevel) f.level;
        final IslandRegistry.PIsland home = f.island;

        World() throws Exception {
            f.pool.start();
            level.source = TestUnsafe.allocate(TestChunkSource.class);
            level.source.chunks = new HashMap<>();
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            cells.put(0L, home.domain);
            TestUnsafe.set(RegionizedServer.class, f.runtime, "cellDomainSnapshot", cells);
        }

        TestChunk newChunk(ChunkPos pos) throws Exception {
            TestChunk chunk = TestUnsafe.allocate(TestChunk.class);
            chunk.position = pos;
            chunk.marks = new ShortList[]{new ShortArrayList(new short[]{7}), null};
            chunk.pending = new HashMap<>();
            TestUnsafe.set(ChunkAccess.class, chunk, "pendingBlockEntities", chunk.pending);
            TestUnsafe.set(ChunkAccess.class, chunk, "postProcessing", chunk.marks);
            TestUnsafe.set(ChunkAccess.class, chunk, "upgradeData", UpgradeData.EMPTY);
            level.source.chunks.put(pos.pack(), chunk);
            return chunk;
        }

        void runMainTasks() {
            for (TickTask task; (task = f.tasks.poll()) != null; ) task.run();
        }

        @Override
        public void close() throws Exception {
            home.unitClaim.set(false);
            runMainTasks();
            RegionScheduler.cancelQueuedMainTracking(null);
            f.close();
        }
    }

    private static final class TestLevel extends ServerLevel {
        TestChunkSource source;

        private TestLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public ServerChunkCache getChunkSource() { return source; }
    }

    private static final class TestChunkSource extends ServerChunkCache {
        Map<Long, TestChunk> chunks;

        private TestChunkSource() {
            super(null, null, null, null, Runnable::run, null, 0, 0, false, null);
        }
        @Override public LevelChunk getChunkNow(int x, int z) { return chunks.get(ChunkPos.pack(x, z)); }
    }

    private static final class TestChunk extends LevelChunk {
        ChunkPos position;
        ShortList[] marks;
        Map<BlockPos, CompoundTag> pending;

        private TestChunk() { super(null, new ChunkPos(0, 0)); }
        @Override public ChunkPos getPos() { return position; }
    }
}
