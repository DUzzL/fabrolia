package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.testsupport.TestUnsafe;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathTypeCache;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A shared node type must be the one vanilla would compute from the blocks now. */
final class WalkTypeCacheTest {
    private static final int MIN_SECTION = -1;
    private static final int SECTIONS = 3;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** What the container mixin does to a real container. */
    private static final class TrackedStates extends PalettedContainer<BlockState> implements WalkTypeCache.Container {
        private long stamp;
        private WalkTypeCache.Types types;
        private int reach;

        TrackedStates() {
            super(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        }

        @Override public BlockState getAndSet(int x, int y, int z, BlockState value) {
            BlockState previous = super.getAndSet(x, y, z, value);
            WalkTypeCache.written(this, previous, value);
            return previous;
        }

        @Override public BlockState getAndSetUnchecked(int x, int y, int z, BlockState value) {
            BlockState previous = super.getAndSetUnchecked(x, y, z, value);
            WalkTypeCache.written(this, previous, value);
            return previous;
        }

        @Override public long fabrolia$stamp() { return stamp; }
        @Override public void fabrolia$stamp(long next) { stamp = next; }
        @Override public WalkTypeCache.Types fabrolia$types() { return types; }
        @Override public void fabrolia$types(WalkTypeCache.Types next) { types = next; }
        @Override public int fabrolia$reach() { return reach; }
        @Override public void fabrolia$reach(int next) { reach = next; }
    }

    /** Sections for chunks -2..1 in both directions. */
    private static final class World implements CollisionGetter, BlockSweep.Columns {
        private final Map<Long, LevelChunkSection[]> columns = new HashMap<>();

        World() {
            for (int x = -2; x < 2; x++) {
                for (int z = -2; z < 2; z++) {
                    LevelChunkSection[] column = new LevelChunkSection[SECTIONS];
                    for (int i = 0; i < SECTIONS; i++) column[i] = new LevelChunkSection(new TrackedStates(), null);
                    columns.put(key(x, z), column);
                }
            }
        }

        private static long key(int x, int z) {
            return (long) x << 32 | z & 0xFFFFFFFFL;
        }

        void unload(int chunkX, int chunkZ) {
            columns.remove(key(chunkX, chunkZ));
        }

        TrackedStates states(int x, int y, int z) {
            return (TrackedStates) columns.get(key(x >> 4, z >> 4))[(y >> 4) - MIN_SECTION].getStates();
        }

        void set(int x, int y, int z, BlockState state) {
            columns.get(key(x >> 4, z >> 4))[(y >> 4) - MIN_SECTION].setBlockState(x & 15, y & 15, z & 15, state);
        }

        @Override public LevelChunkSection[] column(int chunkX, int chunkZ) {
            return columns.get(key(chunkX, chunkZ));
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            LevelChunkSection[] column = columns.get(key(pos.getX() >> 4, pos.getZ() >> 4));
            int index = (pos.getY() >> 4) - MIN_SECTION;
            if (column == null || index < 0 || index >= SECTIONS) return Blocks.AIR.defaultBlockState();
            return column[index].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        }

        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public BlockGetter getChunkForCollisions(int chunkX, int chunkZ) { return this; }
        @Override public WorldBorder getWorldBorder() { return new WorldBorder(); }
        @Override public List<VoxelShape> getEntityCollisions(Entity source, AABB area) { return List.of(); }
        @Override public int getHeight() { return SECTIONS * 16; }
        @Override public int getMinY() { return MIN_SECTION * 16; }
    }

    /** {@code cache} is vanilla's per-position cache, or null to classify the blocks themselves. */
    private static PathfindingContext context(World world, PathTypeCache cache) throws Exception {
        PathfindingContext context = TestUnsafe.allocate(PathfindingContext.class);
        put(context, "level", world);
        put(context, "cache", cache);
        put(context, "mutablePos", new BlockPos.MutableBlockPos());
        return context;
    }

    private static WalkTypeCache.Session session(World world) throws Exception {
        WalkTypeCache.Session session = new WalkTypeCache.Session();
        session.start(world, MIN_SECTION);
        session.fresh = context(world, null);
        return session;
    }

    private static PathType vanilla(PathfindingContext context, int x, int y, int z) {
        return WalkNodeEvaluator.getPathTypeStatic(context, new BlockPos.MutableBlockPos(x, y, z));
    }

    private static void put(PathfindingContext context, String name, Object value) throws Exception {
        Field field = TestUnsafe.field(PathfindingContext.class, name);
        TestUnsafe.UNSAFE.putObject(context, TestUnsafe.UNSAFE.objectFieldOffset(field), value);
    }

    private static List<BlockState> states() {
        List<BlockState> states = new ArrayList<>();
        for (Block block : new Block[]{Blocks.AIR, Blocks.AIR, Blocks.AIR, Blocks.STONE, Blocks.DIRT, Blocks.WATER,
                Blocks.LAVA, Blocks.CACTUS, Blocks.FIRE, Blocks.MAGMA_BLOCK, Blocks.HONEY_BLOCK, Blocks.POWDER_SNOW,
                Blocks.SWEET_BERRY_BUSH, Blocks.WITHER_ROSE, Blocks.RAIL, Blocks.LILY_PAD, Blocks.OAK_SLAB,
                Blocks.SHORT_GRASS, Blocks.COCOA}) {
            states.add(block.defaultBlockState());
        }
        for (Block block : new Block[]{Blocks.OAK_DOOR, Blocks.IRON_DOOR, Blocks.OAK_FENCE_GATE, Blocks.WHEAT,
                Blocks.OAK_LEAVES, Blocks.FARMLAND}) {
            states.addAll(block.getStateDefinition().getPossibleStates());
        }
        return states;
    }

    @Test
    void sharedTypesFollowEveryWrite() throws Exception {
        Random random = new Random(264);
        List<BlockState> states = states();
        World world = new World();
        // A floor, so that many positions are walkable and look at their neighbours.
        for (int x = -24; x < 24; x++) {
            for (int z = -24; z < 24; z++) world.set(x, -1, z, Blocks.STONE.defaultBlockState());
        }
        PathTypeCache cache = new PathTypeCache();
        PathfindingContext context = context(world, cache);
        PathfindingContext truth = context(world, null);
        WalkTypeCache.Session session = session(world);
        int shared = 0, stale = 0;
        PathType[] seen = new PathType[PathType.values().length];
        for (int step = 0; step < 300_000; step++) {
            // Crowd the queries and writes around section borders at x, y and z = 0.
            int x = random.nextInt(12) - 6, y = random.nextInt(6) - 3, z = random.nextInt(12) - 6;
            if (random.nextInt(40) == 0) {
                world.set(x, y, z, states.get(random.nextInt(states.size())));
                // Some writes send no client update, so vanilla's cache is not told.
                if (random.nextBoolean()) cache.invalidate(new BlockPos(x, y, z));
            }
            if (random.nextInt(500) == 0) session.start(world, MIN_SECTION);
            int qx = random.nextInt(12) - 6, qy = random.nextInt(6) - 3, qz = random.nextInt(12) - 6;
            PathType actual = session.get(context, qx, qy, qz);
            if (actual == null) continue;
            shared++;
            seen[actual.ordinal()] = actual;
            PathType real = vanilla(truth, qx, qy, qz);
            if (actual != real) {
                // Only vanilla's stale cache may say this, and only while it is stale.
                put(context, "cache", new PathTypeCache());
                assertSame(real, session.get(context, qx, qy, qz), "step " + step + " at " + qx + " " + qy + " " + qz);
                put(context, "cache", cache);
                stale++;
            }
        }
        assertTrue(stale > 0, "vanilla's cache must have been stale somewhere");
        assertTrue(shared > 250_000, "queries must be answered: " + shared);
        // Block tags are unbound here; FIRE_IN_NEIGHBOR still depends on all the blocks around.
        for (PathType type : new PathType[]{PathType.OPEN, PathType.WALKABLE, PathType.BLOCKED,
                PathType.FIRE_IN_NEIGHBOR, PathType.DOOR_OPEN}) {
            assertSame(type, seen[type.ordinal()], "the worlds must reach " + type);
        }
    }

    @Test
    void anAnswerFromVanillasStaleCacheIsNotKept() throws Exception {
        World world = new World();
        for (int x = -3; x < 4; x++) {
            for (int z = -3; z < 4; z++) world.set(x, -1, z, Blocks.STONE.defaultBlockState());
        }
        PathTypeCache cache = new PathTypeCache();
        PathfindingContext context = context(world, cache);
        WalkTypeCache.Session session = session(world);
        assertSame(PathType.WALKABLE, session.get(context, 1, 0, 1));
        // A piston moves a block in without a client update: vanilla's cache keeps saying open.
        world.set(1, 0, 1, Blocks.MOVING_PISTON.defaultBlockState());
        assertSame(PathType.WALKABLE, session.get(context, 1, 0, 1));
        // The move ends. Both states block, so only vanilla's cache learns anything new.
        world.set(1, 0, 1, Blocks.STONE.defaultBlockState());
        cache.invalidate(new BlockPos(1, 0, 1));
        assertSame(PathType.BLOCKED, session.get(context, 1, 0, 1));
    }

    @Test
    void anUnloadedNeighbourIsNotRetained() throws Exception {
        World world = new World();
        PathfindingContext context = context(world, null);
        WalkTypeCache.Session session = session(world);
        assertSame(PathType.OPEN, session.get(context, 8, 8, 8));
        TrackedStates center = world.states(8, 8, 8);
        assertNotNull(center.fabrolia$types());
        WeakReference<TrackedStates> neighbour = new WeakReference<>(world.states(-8, 8, 8));
        world.unload(-1, 0);
        for (int attempt = 0; attempt < 100 && neighbour.get() != null; attempt++) System.gc();
        assertNull(neighbour.get(), "the answers of a loaded section must not hold its neighbours");
        session.start(world, MIN_SECTION);
        assertNull(session.get(context, 8, 8, 8));
        assertNull(center.fabrolia$types());
    }

    @Test
    void outsideTheWorldNothingIsShared() throws Exception {
        World world = new World();
        PathfindingContext context = context(world, null);
        WalkTypeCache.Session session = session(world);
        assertNull(session.get(context, 0, SECTIONS * 16, 0));
        // Chunk 2 is not loaded, so positions of chunk 1 may not remember what lies next to it.
        assertNull(session.get(context, 31, 0, 0));
    }

    @Test
    void sweepSeesAFencePlacedAfterItsPaletteVerdict() {
        World world = new World();
        world.set(3, 15, 3, Blocks.STONE.defaultBlockState());
        AABB body = new AABB(0.2, 16.6, 0.2, 0.8, 17.6, 0.8);
        Vec3 down = new Vec3(0, -0.5, 0);
        assertEquals(-0.5, sweep(world, body, down).y);
        // The fence reaches into the query from the outer layer, which the section did not need before.
        world.set(0, 15, 0, Blocks.OAK_FENCE.defaultBlockState());
        assertEquals(16.5 - 16.6, sweep(world, body, down).y, 1.0E-12);
    }

    private static Vec3 sweep(World world, AABB body, Vec3 movement) {
        BlockSweep.Sweep sweep = new BlockSweep.Sweep();
        assertTrue(BlockSweep.gather(sweep, world, MIN_SECTION, world, null, CollisionContext.empty(),
                body.expandTowards(movement)));
        return BlockSweep.resolve(sweep, movement, body);
    }
}
