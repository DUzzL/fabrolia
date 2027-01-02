package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.google.common.collect.ImmutableList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.wolf.Wolf;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import com.axalotl.fabrolia.common.testsupport.TestSources;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.set;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.field;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.getUnchecked;
import static com.axalotl.fabrolia.common.testsupport.TestUnsafe.unsafe;

/**
 * A pet needs the landing island unless its player has proved that the whole search will miss.
 */
final class PetOwnerTeleportFenceTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void farOwnerOnAnotherIslandRequiresTheGlobalFence() throws Exception {
        Fixture f = new Fixture();
        Pig foreignOwner = f.at(Pig.class, new Vec3(1032.5, 64, 8.5));   // chunk (64,0): other
        Pig gapOwner = f.at(Pig.class, new Vec3(2056.5, 64, 8.5));       // chunk (128,0): no owner
        Pig nearOwner = f.at(Pig.class, new Vec3(12.5, 64, 8.5));        // chunk (0,0): home, 4 blocks away
        Pig farHomeOwner = f.at(Pig.class, new Vec3(8.5, 64, 40.5));     // chunk (0,2): home, 32 blocks away

        assertTrue(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(foreignOwner), f.runtime, f.home));
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(foreignOwner), f.runtime, f.other),
                "the landing area is local when its owner island ticks the pet");
        assertTrue(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(gapOwner), f.runtime, f.home),
                "an unowned (global-domain) landing area is foreign to every island");
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(nearOwner), f.runtime, f.home),
                "closer than 12 blocks vanilla walks instead of teleporting");
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(farHomeOwner), f.runtime, f.home),
                "a teleport inside the ticking island stays on the worker lane");
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(null), f.runtime, f.home),
                "no resolved owner: nothing to follow");
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(foreignOwner), null, f.home),
                "no runtime: nothing to fence");
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(foreignOwner, f.runtime, f.home),
                "only tamable animals teleport to an owner");
        Pig netherOwner = f.at(Pig.class, new Vec3(1032.5, 64, 8.5));
        field(Entity.class, "level").set(netherOwner, Fixture.level(Level.NETHER));
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(netherOwner), f.runtime, f.home),
                "26.4: a pet does not teleport to an owner in another dimension");
    }

    @Test
    void landingSquareCrossingAChunkEdgeChecksTheNeighbour() throws Exception {
        Fixture f = new Fixture();
        // Owner chunk (64,0) belongs to other; 4 blocks west is unowned chunk (63,0).
        Pig edge = f.at(Pig.class, new Vec3(1025.5, 64, 8.5));
        assertTrue(ParallelProcessor.teleportsToOwnerOutsideIsland(f.pet(edge), f.runtime, f.other),
                "the +-3 landing attempts may leave the owner's chunk");
    }

    @Test
    void openSpaceAndFluidsCannotSupportLandingButOneBlockAtAnyHeightCan() {
        var centre = new BlockPos(-1, 70, 63);
        var world = EmptyBlockGetter.INSTANCE;
        assertTrue(RegionScheduler.noPetFloor(new PathTypeCache(), world, centre));
        for (var fluid : List.of(PathType.LAVA, PathType.WATER)) {
            var cache = new PathTypeCache();
            remember(cache, centre.below(), fluid);
            assertTrue(RegionScheduler.noPetFloor(cache, world, centre));
        }
        for (int y = -2; y <= 0; y++) {
            var cache = new PathTypeCache();
            remember(cache, centre.offset(-3, y, 3), PathType.BLOCKED);
            assertFalse(RegionScheduler.noPetFloor(cache, world, centre), "a pet still sees the old floor");
        }
    }

    @Test
    void ourLookLeavesNoTypesBehindForThePets() {
        var centre = new BlockPos(5, 70, 5);
        var cache = new PathTypeCache();
        assertTrue(RegionScheduler.noPetFloor(cache, EmptyBlockGetter.INSTANCE, centre));
        long key = centre.below().asLong();
        assertNull(cache.get(PathTypeCache.index(key), key));
    }

    private static void remember(PathTypeCache cache, BlockPos pos, PathType type) {
        int slot = PathTypeCache.index(pos.asLong());
        ((long[]) getUnchecked(PathTypeCache.class, cache, "positions"))[slot] = pos.asLong();
        ((PathType[]) getUnchecked(PathTypeCache.class, cache, "pathTypes"))[slot] = type;
    }

    @Test
    void oneOwnerTurnExpiresOnMovementReplacementClockGapOrSurvivingMerge() throws Exception {
        var f = new Fixture();
        var registry = new IslandRegistry();
        registry.applyRebuildCells(List.of(LongArrayList.of(0, 1), LongArrayList.of(5)), 100);
        var target = registry.byCell(0);
        var pos = new Vec3(8.5, 64, 8.5);
        ServerPlayer player = f.at(ServerPlayer.class, pos);
        target.domain.unitGameTime = 101;
        var proof = new RegionScheduler.PetMiss(player, f.runtime, target, target.cells, player.blockPosition(), 100, 7);
        assertTrue(proof.current(player, f.runtime, target, 8));
        assertFalse(proof.current(f.at(ServerPlayer.class, pos), f.runtime, target, 8));
        assertFalse(proof.current(player, f.runtime, target, 9));
        for (var inside : List.of(proof.at().offset(3, -2, -3), proof.at().offset(-3, 1, 3))) assertTrue(proof.covers(inside));
        for (var outside : List.of(proof.at().above(2), proof.at().below(3), proof.at().east(4), proof.at().north(4))) {
            assertFalse(proof.covers(outside));
        }
        target.domain.unitGameTime = 102;
        assertFalse(proof.current(player, f.runtime, target, 8));
        target.domain.unitGameTime = 101;
        set(Entity.class, player, "blockPosition", proof.at().east());
        assertFalse(proof.current(player, f.runtime, target, 8));
        set(Entity.class, player, "blockPosition", proof.at());
        set(Entity.class, player, "level", Fixture.level(Level.NETHER));
        assertFalse(proof.current(player, f.runtime, target, 8));
        set(Entity.class, player, "level", f.level);
        registry.applyRebuildCells(List.of(LongArrayList.of(0, 1, 2, 3, 4, 5)), 101);
        assertTrue(registry.byCell(0) == target);
        assertFalse(proof.current(player, f.runtime, target, 8));
    }

    @Test
    void twoClaimsCoverOnlyAnUnbrokenDestination() throws Exception {
        Fixture f = new Fixture();
        var chunks = (Chunks) unsafe().allocateInstance(Chunks.class);
        set(ServerLevel.class, f.level, "chunkSource", chunks);
        chunks.chunk = (LevelChunk) unsafe().allocateInstance(LevelChunk.class);
        var middle = new BlockPos(1064, 64, 40);
        f.other.cells.add(f.regionizer.grid.keyFor(64, 2));
        assertTrue(RegionScheduler.ownsPetLanding(f.runtime, f.other, middle));
        var edge = new BlockPos(1024, 64, 36);
        assertFalse(RegionScheduler.ownsPetLanding(f.runtime, f.other, edge), "unowned west neighbour");
        Region west = f.regionizer.regionForGridKey(f.regionizer.grid.keyFor(63, 2));
        west.domain = new IslandRegistry.PIsland(3, 100).domain;
        assertFalse(RegionScheduler.ownsPetLanding(f.runtime, f.other, edge), "third island");
        west.domain = f.other.domain;
        assertFalse(RegionScheduler.ownsPetLanding(f.runtime, f.other, edge), "halo cell");
        f.other.cells.add(west.gridKey);
        assertTrue(RegionScheduler.ownsPetLanding(f.runtime, f.other, edge), "one owner across a cell edge");
        assertFalse(RegionScheduler.ownsPetLanding(f.runtime, f.other, new BlockPos(1024, 64, 0)),
                "the north-west diagonal is not covered");
        chunks.chunk = null;
        assertFalse(RegionScheduler.ownsPetLanding(f.runtime, f.other, middle), "an unloaded destination is unknown");
    }

    private static final class Chunks extends ServerChunkCache {
        LevelChunk chunk;
        private Chunks() { super(null, null, null, null, null, null, 0, 0, false, null); }
        @Override public LevelChunk getChunkNow(int x, int z) { return chunk; }
    }

    @Test
    void unableToMoveToOwnerKeepsTheWorkerLane() throws Exception {
        Fixture f = new Fixture();
        Pet sitting = f.pet(f.at(Pig.class, new Vec3(1032.5, 64, 8.5)));
        field(TamableAnimal.class, "orderedToSit").set(sitting, true);
        assertFalse(ParallelProcessor.teleportsToOwnerOutsideIsland(sitting, f.runtime, f.home));
    }

    @Test
    void entityTickRoutesPetTeleportBeforeTheWorkerBody() throws Exception {
        String text = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int sleeper = text.indexOf("ParallelProcessor.sleepsOutsideIsland(e, this, region.domain.owner)");
        int pet = text.indexOf("ParallelProcessor.teleportsToOwnerOutsideIsland(e, this, region.domain.owner)", sleeper);
        int fenced = text.indexOf("RegionScheduler.queueMainSyncFencedTick(e,", pet);
        int plainMain = text.indexOf("ParallelProcessor.requiresMainThread(e)", pet);
        int workerBody = text.indexOf("ParallelProcessor.tickEntity(lvl, e, true)", pet);
        assertTrue(sleeper >= 0 && pet > sleeper && fenced > pet
                        && plainMain > fenced && workerBody > plainMain,
                "a cross-island pet teleport must reach the fenced MAIN_SYNC queue before the worker tick");
    }

    @Test
    void fencedBodyReindexesItsTreeBeforeTheFenceCloses() throws Exception {
        String scheduler = TestSources.fabroliaSource("common/regions/RegionScheduler.java");
        int label = scheduler.indexOf("\"globally fenced MAIN_SYNC entity tick\"");
        int body = scheduler.indexOf("runMainSyncEntityTask(queued);", label);
        int reindex = scheduler.indexOf("reindexMovedTree(queued.entity());", body);
        int close = scheduler.indexOf("});", body);
        assertTrue(label >= 0 && body > label && reindex > body && close > reindex,
                "the moved tree is re-keyed inside the fenced mutation, after its body");

        String server = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int method = server.indexOf("void reindexMovedTree(Entity e)");
        int move = server.indexOf("indexMove(e, from, current, true)", method);
        int passengers = server.indexOf("reindexMovedTree(passenger)", method);
        int end = server.indexOf("private void indexMove(", method);
        assertTrue(method >= 0 && move > method && passengers > move && end > passengers,
                "the re-key uses indexMove (tick-mark carry) for the whole tree");
    }

    @Test
    void sameLevelTeleportUnderAllClaimsReindexesBeforeTheOldIslandVisits() throws Exception {
        // teleport_storm --anchors: a fenced /tp left the old key, the old island's
        // lazy re-key moved the player into the running owner's index and the
        // owner ticked it as well ("A5 entity ordinal overlapped another island body").
        String mixin = TestSources.fabroliaSource("common/mixin/entity/EntityMixin.java");
        int hook = mixin.indexOf("method = \"teleportSetPosition(");
        int tail = mixin.indexOf("@At(\"TAIL\")", hook);
        int call = mixin.indexOf("RegionScheduler.reindexTeleportedTree(", tail);
        assertTrue(hook >= 0 && tail > hook && call > tail,
                "every same-level teleport ends in teleportSetPosition and re-keys at its tail");

        String scheduler = TestSources.fabroliaSource("common/regions/RegionScheduler.java");
        int entry = scheduler.indexOf("public static void reindexTeleportedTree(Entity e)");
        int guard = scheduler.indexOf("rs.currentThreadHoldsAllClaims()", entry);
        int rekey = scheduler.indexOf("rs.reindexTeleportedTree(e)", entry);
        assertTrue(entry >= 0 && guard > entry && rekey > guard,
                "only a thread holding every island claim of the level re-keys eagerly");

        String server = TestSources.fabroliaSource("common/regions/RegionizedServer.java");
        int method = server.indexOf("void reindexTeleportedTree(Entity e)");
        int indexed = server.indexOf("from.entities.contains(e)", method);
        int move = server.indexOf("indexMove(e, from, current, true)", indexed);
        int passengers = server.indexOf("reindexTeleportedTree(passenger)", move);
        assertTrue(method >= 0 && indexed > method && move > indexed && passengers > move,
                "only an entity indexed in this level moves, with the tick-mark carry, tree-wide");
    }

    private static final class Fixture {
        final RegionizedServer runtime;
        final ThreadedRegionizer regionizer;
        final IslandRegistry.PIsland home;
        final IslandRegistry.PIsland other;
        final ServerLevel level;

        Fixture() throws Exception {
            level = level(Level.OVERWORLD);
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

        /** 26.4: shouldTryTeleportToOwner compares the pet's and the owner's dimension. */
        static ServerLevel level(net.minecraft.resources.ResourceKey<Level> dimension) throws Exception {
            ServerLevel level = (ServerLevel) unsafe().allocateInstance(ServerLevel.class);
            set(Level.class, level, "dimension", dimension);
            return level;
        }

        private static IslandRegistry.PIsland island(long id, ServerLevel level) {
            IslandRegistry.PIsland island = new IslandRegistry.PIsland(id, 100L);
            island.level = level;
            return island;
        }

        /** A pet at block (8, 64, 8), chunk (0,0). */
        Pet pet(LivingEntity owner) throws Exception {
            Pet pet = at(Pet.class, new Vec3(8.5, 64, 8.5));
            pet.owner = owner;
            return pet;
        }

        <T extends Entity> T at(Class<T> type, Vec3 position) throws Exception {
            @SuppressWarnings("unchecked")
            T entity = (T) unsafe().allocateInstance(type);
            field(Entity.class, "passengers").set(entity, ImmutableList.of());
            field(Entity.class, "position").set(entity, position);
            field(Entity.class, "blockPosition").set(entity, BlockPos.containing(position));
            field(Entity.class, "level").set(entity, level);
            return entity;
        }
    }

    private static final class Pet extends Wolf {
        LivingEntity owner;
        private Pet() { super(null, null); }
        @Override public LivingEntity getOwner() { return owner; }
    }
}
