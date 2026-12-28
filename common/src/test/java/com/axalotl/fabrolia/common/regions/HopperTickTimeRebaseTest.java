package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.mixin.lithium.FabroliaLithiumHopperSleepMixin;
import com.axalotl.fabrolia.common.mixin.timer.HopperTickTimeAccessor;
import com.axalotl.fabrolia.common.mixin.timer.PistonLastTickedAccessor;
import com.axalotl.fabrolia.common.mixin.world.ServerLevelEntityManagerAccessor;
import com.axalotl.fabrolia.common.parallelised.utils.TickingChunksAccess;
import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.caffeinemc.mods.lithium.common.tracking.entity.SectionedEntityMovementTracker;
import net.caffeinemc.mods.lithium.common.tracking.entity.SectionedInventoryEntityMovementTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.entity.Visibility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vanilla's {@code tryMoveInItem} gives an empty hopper 7 ticks of cooldown instead of 8 if it already
 * ticked in this pass ({@code tickedGameTime >= the sender's}). A tick under an earlier owner's clock,
 * which may have been ahead, is none.
 */
class HopperTickTimeRebaseTest {

    @BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static class Hopper extends HopperBlockEntity implements HopperTickTimeAccessor, HopperClockHeal {
        private long ticked = 1_300L;
        private final FabroliaLithiumHopperSleepMixin searches = new FabroliaLithiumHopperSleepMixin() {};

        @Override
        public void fabrolia$healSearchStamps(long now) {
            searches.fabrolia$healSearchStamps(now);
        }

        private Hopper(BlockPos pos) {
            super(pos, Blocks.HOPPER.defaultBlockState());
        }

        @Override
        public void fabrolia$setTickedGameTime(long value) {
            ticked = value;
        }
    }

    private static class Piston extends PistonMovingBlockEntity implements PistonLastTickedAccessor {
        private long ticked = 1_300L;

        private Piston(BlockPos pos) {
            super(pos, Blocks.MOVING_PISTON.defaultBlockState());
        }

        @Override
        public long getLastTicked() {
            return ticked;
        }

        @Override
        public void fabrolia$setLastTicked(long value) {
            ticked = value;
        }
    }

    private static class Manager extends PersistentEntitySectionManager<Entity> implements TickingChunksAccess {
        private EntitySectionStorage<EntityAccess> sections;

        private Manager() {
            super(Entity.class, null, null);
        }

        @Override
        public com.axalotl.fabrolia.api.fastutil.Long2IntConcurrentHashMap fabrolia$tickingChunks() {
            return null;
        }

        @Override
        public EntitySectionStorage<EntityAccess> fabrolia$sectionStorage() {
            return sections;
        }

        @Override
        public void fabrolia$finishStatusTransitions(boolean healthy) {}
    }

    private static class Chunk extends LevelChunk {
        private Map<BlockPos, BlockEntity> placed;

        private Chunk() {
            super(null, ChunkPos.ZERO);
        }

        @Override
        public Map<BlockPos, BlockEntity> getBlockEntities() {
            return placed;
        }
    }

    private static class Chunks extends ServerChunkCache {
        private LevelChunk chunk;

        private Chunks() {
            super(null, null, null, null, Runnable::run, null, 0, 0, false, null);
        }

        @Override
        public LevelChunk getChunkNow(int x, int z) {
            return x == 0 && z == 0 ? chunk : null;
        }
    }

    private static class TestLevel extends TickDomainsProductionPathTest.TestLevel
            implements ServerLevelEntityManagerAccessor {
        private Manager manager;
        private Chunks chunks;

        private TestLevel() {
            super();
        }

        @Override
        public PersistentEntitySectionManager<Entity> fabrolia$entityManager() {
            return manager;
        }

        @Override
        public ServerChunkCache getChunkSource() {
            return chunks;
        }
    }

    private static Region region(Hopper hopper, Piston piston) throws Exception {
        TestLevel level = TestUnsafe.allocate(TestLevel.class);
        level.manager = TestUnsafe.allocate(Manager.class);
        level.manager.sections = new EntitySectionStorage<>(EntityAccess.class, key -> Visibility.TICKING);
        level.chunks = TestUnsafe.allocate(Chunks.class);
        Chunk chunk = TestUnsafe.allocate(Chunk.class);
        chunk.placed = Map.of(hopper.getBlockPos(), hopper, piston.getBlockPos(), piston);
        level.chunks.chunk = chunk;
        Region region = new Region(level, 0L);
        region.fullChunks.add(ChunkPos.pack(0, 0));
        return region;
    }

    @Test
    void aCartArrivingAtTheNewClockHeadDefeatsAllOldFailedSearches() throws Exception {
        Hopper hopper = new Hopper(new BlockPos(3, 64, 5));
        Region region = region(hopper, new Piston(new BlockPos(4, 64, 5)));
        region.domain = new IslandRegistry.PIsland(1L, 101L).domain;
        // Lithium registers tracker classes at mod startup, outside the unit harness.
        var tracker = TestUnsafe.allocate(SectionedInventoryEntityMovementTracker.class);
        TestUnsafe.set(SectionedEntityMovementTracker.class, tracker, "sectionsNotListeningTo", new ArrayList<>());
        var fields = new String[]{"extractInventoryEntityFailedSearchTime",
                "insertInventoryEntityFailedSearchTime", "collectItemEntityAttemptTime"};
        for (String field : fields) {
            TestUnsafe.set(FabroliaLithiumHopperSleepMixin.class, hopper.searches, field, 101L);
        }
        TimerClocks.rebaseRegion(region, region.domain);
        assertEquals(101L, TestUnsafe.get(FabroliaLithiumHopperSleepMixin.class, hopper.searches, fields[0]));
        TimerClocks.rebaseRegion(region, new IslandRegistry.PIsland(2L, 100L).domain);
        // The new owner's head introduces a stationary cart before time advances to 101.
        TestUnsafe.set(SectionedEntityMovementTracker.class, tracker, "maxChangeTime", 100L);
        assertTrue(tracker.isUnchangedSince(101L));
        hopper.fabrolia$healSearchStamps(101L);
        for (String field : fields) {
            long lastSearch = (long) TestUnsafe.get(FabroliaLithiumHopperSleepMixin.class, hopper.searches, field);
            assertFalse(tracker.isUnchangedSince(lastSearch), field + " must allow a real search");
        }
    }

    @Test
    void aHopperHasNotTickedYetInTheFirstPassOfANewOwner() throws Exception {
        Hopper hopper = new Hopper(new BlockPos(3, 64, 5));
        Piston piston = new Piston(new BlockPos(4, 64, 5));
        Region region = region(hopper, piston);
        IslandRegistry.PIsland owner = new IslandRegistry.PIsland(1L, 1_300L);
        IslandRegistry.PIsland survivor = new IslandRegistry.PIsland(2L, 1_290L);
        region.domain = owner.domain;

        TimerClocks.rebaseRegion(region, owner.domain);
        assertEquals(1_300L, hopper.ticked, "the same clock goes on");
        assertEquals(1_300L, piston.ticked, "the same clock goes on");
        TimerClocks.rebaseRegion(region, survivor.domain);
        assertEquals(Long.MIN_VALUE, hopper.ticked, "its tick of 1300 is not one of the survivor's 1291");
        assertEquals(1_290L, piston.ticked, "the block moved in the last tick, not in the survivor's tick 1300");
        TimerClocks.rebaseRegion(region, new EpochDomain());
        assertEquals(Long.MIN_VALUE, piston.ticked, "nothing has moved yet in Main's running tick");
    }
}
