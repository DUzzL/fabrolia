package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.google.common.collect.ImmutableList;
import com.mojang.datafixers.util.Either;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/**
 * A leash that leads into another island breaks in the mob's own tick, which removes the knot there: such a
 * tick takes the global fence.
 */
final class RemoteLeashFenceTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void aLeashIntoAnotherIslandRequiresTheGlobalFence() throws Exception {
        Fixture f = new Fixture();
        assertFalse(ParallelProcessor.leashedOutsideIsland(f.mob(null, null), f.runtime, f.home), "no leash");
        Leashed near = f.mob(f.holder(5, f.runtime.level), null);
        assertFalse(ParallelProcessor.leashedOutsideIsland(near, f.runtime, f.home));
        Leashed far = f.mob(f.holder(1029, f.runtime.level), null);
        assertTrue(ParallelProcessor.leashedOutsideIsland(far, f.runtime, f.home));
        assertFalse(ParallelProcessor.leashedOutsideIsland(far, f.runtime, f.other));
        ServerLevel nether = (ServerLevel) unsafe().allocateInstance(ServerLevel.class);
        assertFalse(ParallelProcessor.leashedOutsideIsland(f.mob(f.holder(1029, nether), null), f.runtime, f.home),
                "vanilla does nothing with a leash into another level, and it can last");
        assertFalse(ParallelProcessor.leashedOutsideIsland(far, null, f.home), "no runtime: nothing to fence");
    }

    @Test
    void aLoadedMobWhoseFenceIsInAnotherIslandRequiresTheGlobalFence() throws Exception {
        Fixture f = new Fixture();
        assertFalse(ParallelProcessor.leashedOutsideIsland(
                f.mob(null, new BlockPos(5, 64, 5)), f.runtime, f.home));
        Leashed far = f.mob(null, new BlockPos(1029, 64, 5));
        assertTrue(ParallelProcessor.leashedOutsideIsland(far, f.runtime, f.home));
        Leashed root = f.mob(null, null);
        passengers(root, far);
        assertTrue(ParallelProcessor.leashedOutsideIsland(root, f.runtime, f.home), "a passenger ticks with its vehicle");
    }

    /** A mob led by a player, saved and loaded again: its first tick ties it to the holder with that UUID. */
    @Test
    void aLoadedMobWhoseHolderIsInAnotherIslandRequiresTheGlobalFence() throws Exception {
        Fixture f = new Fixture();
        Leashed mob = f.mob(null, null);
        mob.leash = (Leashable.LeashData) unsafe().allocateInstance(Leashable.LeashData.class);
        UUID holder = new UUID(1L, 2L);
        mob.leash.delayedLeashInfo = Either.left(holder);
        assertFalse(ParallelProcessor.leashedOutsideIsland(mob, f.runtime, f.home), "nobody to tie it to yet");
        f.level.loaded = Map.of(holder, f.holder(5, f.level));
        assertFalse(ParallelProcessor.leashedOutsideIsland(mob, f.runtime, f.home));
        f.level.loaded = Map.of(holder, f.holder(1029, f.level));
        assertTrue(ParallelProcessor.leashedOutsideIsland(mob, f.runtime, f.home));
    }

    private static final class LoadedLevel extends ServerLevel {
        Map<UUID, Entity> loaded;
        private LoadedLevel() { super(null, null, null, null, null, null, null, false); }
        @Override public Entity getEntity(UUID uuid) { return loaded.get(uuid); }
    }

    private static final class Fixture {
        final LoadedLevel level;
        final RegionizedServer runtime;
        final ThreadedRegionizer regionizer;
        final IslandRegistry.PIsland home;
        final IslandRegistry.PIsland other;

        Fixture() throws Exception {
            level = (LoadedLevel) unsafe().allocateInstance(LoadedLevel.class);
            level.loaded = Map.of();
            runtime = (RegionizedServer) unsafe().allocateInstance(RegionizedServer.class);
            regionizer = new ThreadedRegionizer(level, new RegionGrid(3));
            regionizer.owner = runtime;
            set(RegionizedServer.class, runtime, "level", level);
            set(RegionizedServer.class, runtime, "regionizer", regionizer);
            runtime.asyncActive = true;
            home = island(1L, level);
            other = island(2L, level);
            Long2ObjectOpenHashMap<EpochDomain> cells = new Long2ObjectOpenHashMap<>();
            cells.put(regionizer.grid.keyFor(new ChunkPos(0, 0).pack()), home.domain);
            cells.put(regionizer.grid.keyFor(new ChunkPos(64, 0).pack()), other.domain);
            set(RegionizedServer.class, runtime, "cellDomainSnapshot", cells);
        }

        private static IslandRegistry.PIsland island(long id, ServerLevel level) {
            IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 100L);
            island.level = level;
            return island;
        }

        Entity holder(int x, ServerLevel level) throws Exception {
            Entity holder = (Entity) unsafe().allocateInstance(Pig.class);
            set(Entity.class, holder, "level", level);
            set(Entity.class, holder, "chunkPosition", new ChunkPos(x >> 4, 0));
            return holder;
        }

        Leashed mob(Entity holder, BlockPos fence) throws Exception {
            Leashed mob = (Leashed) unsafe().allocateInstance(Leashed.class);
            if (holder != null || fence != null) {
                mob.leash = (Leashable.LeashData) unsafe().allocateInstance(Leashable.LeashData.class);
                mob.leash.leashHolder = holder;
                mob.leash.delayedLeashInfo = fence == null ? null : Either.right(fence);
            }
            passengers(mob);
            return mob;
        }
    }

    private static final class Leashed extends Pig {
        Leashable.LeashData leash;
        private Leashed() { super(null, null); }
        @Override public Leashable.LeashData getLeashData() { return leash; }
    }

    private static void passengers(Entity root, Entity... passengers) throws Exception {
        field(Entity.class, "passengers").set(root, ImmutableList.copyOf(passengers));
    }
}
