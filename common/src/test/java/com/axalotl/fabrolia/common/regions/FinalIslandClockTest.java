package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.regions.RegionPreparationRoutedCommandTest.Fixture;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TaggedChunkTicks;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TestChunk;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TestLevel;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TestLevelData;
import com.axalotl.fabrolia.common.regions.TickDomainsProductionPathTest.TestLevelTicks;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Isolated
class FinalIslandClockTest {
    private static final long CHUNK = ChunkPos.pack(0, 0);

    @BeforeAll
    static void bootstrapMinecraft() {
        TickDomainsProductionPathTest.bootstrapMinecraft();
    }

    @Test
    void aSaveBetweenRetirementAndRegionRebasePacksAgainstTheFinalIslandClock() throws Exception {
        try (var f = new ClockFixture(true)) {
            BlockPos pos = new BlockPos(3, 64, 3);
            TaggedChunkTicks<Block> block = new TaggedChunkTicks<>();
            TaggedChunkTicks<Fluid> fluid = new TaggedChunkTicks<>();
            block.schedule(new ScheduledTick<>(Blocks.REPEATER, pos, 165L, TickPriority.NORMAL, 0));
            fluid.schedule(new ScheduledTick<>(Fluids.WATER, pos, 165L, TickPriority.NORMAL, 0));
            f.blocks.containers.put(CHUNK, block);
            f.fluids.containers.put(CHUNK, fluid);

            // The actual topology rebuild adopts and tags both lanes at L=100.
            var island = f.birth();
            assertEquals(100L, island.logicalTick);
            assertEquals(island.id, block.fabrolia$domainIsland());
            assertEquals(island.id, fluid.fabrolia$domainIsland());
            island.logicalTick = 160L;

            TestChunk chunk = TestChunk.alloc();
            chunk.fabricatedPos = new ChunkPos(0, 0);
            chunk.fabricatedBlockTicks = block;
            chunk.fabricatedFluidTicks = fluid;

            // Stop at the registry cut, before any region can rebase or record the retiring clock.
            f.runtime.islandRegistry.applyRebuildCells(List.of(), 170L);
            assertTrue(island.retired);
            TickDomains.packTicksConsistent(f.level, chunk, 170L, basis -> {
                assertEquals(List.of(5, 5), List.of(block.pack(basis).getFirst().delay(),
                        fluid.pack(basis).getFirst().delay()), "a retired owner still owes five ticks in both lanes");
                return null;
            });
            assertEquals(160L, TickDomains.resolveNow(f.level, island.id), "detached slices keep their clock");
        }
    }

    @Test
    void aRetiredSyncShadowNeverSuppliesATickDomainClock() throws Exception {
        try (var f = new ClockFixture(false)) {
            var shadow = f.birth();
            f.runtime.onChunkFullTransition(CHUNK, false, null);
            f.runtime.rebuildIslandsIfDirty();
            assertTrue(shadow.retired);
            assertThrows(IllegalStateException.class, () -> TickDomains.resolveNow(f.level, shadow.id),
                    "a sync-only shadow must not contribute a retained scheduled-tick clock");
        }
    }

    private static final class ClockLevel extends TestLevel {
        MinecraftServer server;

        @Override public MinecraftServer getServer() { return server; }
    }

    private static final class ClockFixture implements AutoCloseable {
        final Fixture scheduler = new Fixture(ClockLevel.class);
        final ClockLevel level = (ClockLevel) scheduler.level;
        final RegionizedServer runtime = new RegionizedServer(level, new RegionGrid(2));
        final TestLevelTicks<Block> blocks = new TestLevelTicks<>();
        final TestLevelTicks<Fluid> fluids = new TestLevelTicks<>();

        ClockFixture(boolean async) throws Exception {
            level.server = scheduler.server;
            level.fabricatedGameTime = 100L;
            level.fabricatedLevelData = new TestLevelData(100L);
            level.fabricatedBlockTicks = blocks;
            level.fabricatedFluidTicks = fluids;
            runtime.asyncActive = async;
            var tickRate = scheduler.server.tickRateManager();
            TestUnsafe.set(TickRateManager.class, tickRate, "isFrozen", true);
            tickRate.tick();
            scheduler.levels.put(level, runtime);
            scheduler.pool.start();
        }

        IslandRegistry.PIsland birth() {
            runtime.onChunkFullTransition(CHUNK, true, null);
            runtime.rebuildIslandsIfDirty();
            return runtime.islandRegistry.byCell(0);
        }

        @Override public void close() throws Exception {
            scheduler.levels.remove(level, runtime);
            scheduler.close();
        }
    }
}
