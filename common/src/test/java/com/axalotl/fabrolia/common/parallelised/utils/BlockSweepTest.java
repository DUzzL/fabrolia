package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockCollisions;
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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The block sweep must answer what vanilla's own iterator answers, to the last bit. */
final class BlockSweepTest {
    private static final int MIN_SECTION = -1;
    private static final int SECTIONS = 3;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Sections for chunks -2..1 in both directions, air outside the built height. */
    private static final class World implements CollisionGetter, BlockSweep.Columns {
        private final Map<Long, LevelChunkSection[]> columns = new HashMap<>();
        private final WorldBorder border = new WorldBorder();

        World() {
            for (int x = -2; x < 2; x++) {
                for (int z = -2; z < 2; z++) {
                    LevelChunkSection[] column = new LevelChunkSection[SECTIONS];
                    for (int i = 0; i < SECTIONS; i++) {
                        column[i] = new LevelChunkSection(new PalettedContainer<>(Blocks.AIR.defaultBlockState(),
                                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)), null);
                    }
                    columns.put(key(x, z), column);
                }
            }
        }

        private static long key(int x, int z) {
            return (long) x << 32 | z & 0xFFFFFFFFL;
        }

        void set(int x, int y, int z, BlockState state) {
            columns.get(key(x >> 4, z >> 4))[(y >> 4) - MIN_SECTION].setBlockState(x & 15, y & 15, z & 15, state);
        }

        @Override public LevelChunkSection[] column(int chunkX, int chunkZ) {
            return columns.get(key(chunkX, chunkZ));
        }

        @Override public BlockGetter getChunkForCollisions(int chunkX, int chunkZ) {
            return columns.containsKey(key(chunkX, chunkZ)) ? this : null;
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            LevelChunkSection[] column = columns.get(key(pos.getX() >> 4, pos.getZ() >> 4));
            int index = (pos.getY() >> 4) - MIN_SECTION;
            if (column == null || index < 0 || index >= SECTIONS) return Blocks.AIR.defaultBlockState();
            return column[index].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        }

        @Override public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override public WorldBorder getWorldBorder() {
            return border;
        }

        @Override public List<VoxelShape> getEntityCollisions(Entity source, AABB area) {
            return List.of();
        }

        @Override public int getHeight() {
            return SECTIONS * 16;
        }

        @Override public int getMinY() {
            return MIN_SECTION * 16;
        }
    }

    private static List<BlockState> mixedStates() {
        List<BlockState> states = new ArrayList<>();
        for (Block block : new Block[]{Blocks.STONE, Blocks.GRASS_BLOCK, Blocks.GLASS, Blocks.SOUL_SAND,
                Blocks.WATER, Blocks.SHORT_GRASS, Blocks.DIRT_PATH, Blocks.CACTUS, Blocks.LADDER, Blocks.BAMBOO,
                Blocks.SCAFFOLDING, Blocks.MOVING_PISTON, Blocks.COBWEB, Blocks.HONEY_BLOCK}) {
            states.add(block.defaultBlockState());
        }
        for (Block block : new Block[]{Blocks.OAK_SLAB, Blocks.OAK_STAIRS, Blocks.OAK_FENCE, Blocks.COBBLESTONE_WALL,
                Blocks.OAK_FENCE_GATE, Blocks.SNOW, Blocks.OAK_DOOR, Blocks.OAK_TRAPDOOR}) {
            states.addAll(block.getStateDefinition().getPossibleStates());
        }
        return states;
    }

    /**
     * A floor around a random height plus clutter. Every other world is only full cubes and air,
     * so its sections take the walk that does not read the outer layer.
     */
    private static World randomWorld(Random random, boolean cubesOnly) {
        World world = new World();
        List<BlockState> states = cubesOnly
                ? List.of(Blocks.STONE.defaultBlockState(), Blocks.OAK_PLANKS.defaultBlockState())
                : mixedStates();
        for (int i = 0; i < 2500; i++) {
            world.set(random.nextInt(24) - 12, 8 + random.nextInt(16), random.nextInt(24) - 12,
                    states.get(random.nextInt(states.size())));
        }
        for (int x = -12; x < 12; x++) {
            for (int z = -12; z < 12; z++) {
                if (random.nextInt(8) != 0) world.set(x, 15, z, Blocks.STONE.defaultBlockState());
            }
        }
        return world;
    }

    private static double coordinate(Random random, double center) {
        double value = center + random.nextInt(9) - 4;
        return switch (random.nextInt(4)) {
            case 0 -> value;
            case 1 -> value + (random.nextBoolean() ? 1.0E-7 : -1.0E-7) * random.nextInt(3);
            default -> value + random.nextDouble();
        };
    }

    private static AABB randomBox(Random random) {
        double x = coordinate(random, random.nextBoolean() ? 0 : 7);
        double y = coordinate(random, 16);
        double z = coordinate(random, random.nextBoolean() ? 0 : -7);
        double width = random.nextInt(3) == 0 ? 1.0 : random.nextDouble() * 1.8 + 0.05;
        double height = random.nextInt(3) == 0 ? 2.0 : random.nextDouble() * 2.5 + 0.05;
        return new AABB(x, y, z, x + width, y + height, z + width);
    }

    private static double motion(Random random) {
        return switch (random.nextInt(6)) {
            case 0 -> 0.0;
            case 1 -> (random.nextDouble() - 0.5) * 3.0E-7;
            case 2 -> (random.nextDouble() - 0.5) * 6.0;
            case 3 -> -0.0784000015258789;
            default -> (random.nextDouble() - 0.5) * 0.6;
        };
    }

    private static List<VoxelShape> vanillaColliders(World world, AABB area) {
        List<VoxelShape> shapes = new ArrayList<>();
        new BlockCollisions<VoxelShape>(world, CollisionContext.empty(), area, false, (pos, shape) -> shape)
                .forEachRemaining(shapes::add);
        return shapes;
    }

    private static Vec3 vanillaCollide(Vec3 movement, AABB box, List<VoxelShape> shapes) {
        if (shapes.isEmpty()) return movement;
        Vec3 resolved = Vec3.ZERO;
        for (Direction.Axis axis : Direction.axisStepOrder(movement)) {
            double distance = movement.get(axis);
            if (distance != 0.0) {
                resolved = resolved.with(axis, Shapes.collide(axis, box.move(resolved), shapes, distance));
            }
        }
        return resolved;
    }

    private static void assertBits(Vec3 expected, Vec3 actual, String query) {
        assertEquals(Double.doubleToRawLongBits(expected.x), Double.doubleToRawLongBits(actual.x), query);
        assertEquals(Double.doubleToRawLongBits(expected.y), Double.doubleToRawLongBits(actual.y), query);
        assertEquals(Double.doubleToRawLongBits(expected.z), Double.doubleToRawLongBits(actual.z), query);
    }

    @Test
    void collisionsMatchVanillaBitForBit() {
        Random random = new Random(264);
        BlockSweep.Sweep sweep = new BlockSweep.Sweep();
        int collided = 0;
        for (int round = 0; round < 40; round++) {
            World world = randomWorld(random, round % 2 == 0);
            for (int query = 0; query < 1500; query++) {
                AABB box = randomBox(random);
                Vec3 movement = new Vec3(motion(random), motion(random), motion(random));
                AABB area = box.expandTowards(movement);
                List<VoxelShape> shapes = vanillaColliders(world, area);
                Vec3 expected = vanillaCollide(movement, box, shapes);
                BlockSweep.Sweep used = sweep(world, area);
                if (used == null) continue;
                String what = "round " + round + " box " + box + " movement " + movement;
                assertEquals(shapes.size(), used.count(), what);
                Vec3 actual = BlockSweep.resolve(used, movement, box);
                if (shapes.isEmpty()) assertSame(movement, actual, what);
                else assertBits(expected, actual, what);
                if (!expected.equals(movement)) collided++;
            }
        }
        assertTrue(collided > 5000, "queries must actually meet blocks: " + collided);
    }

    private static BlockSweep.Sweep sweep(World world, AABB area) {
        BlockSweep.Sweep sweep = new BlockSweep.Sweep();
        return BlockSweep.gather(sweep, world, MIN_SECTION, world, null, CollisionContext.empty(), area)
                ? sweep : null;
    }

    @Test
    void supportingBlockBreaksTiesAsVanilla() {
        Random random = new Random(41);
        int supported = 0;
        for (int round = 0; round < 40; round++) {
            World world = randomWorld(random, round % 2 == 0);
            for (int query = 0; query < 1000; query++) {
                AABB body = randomBox(random);
                AABB box = new AABB(body.minX, body.minY - 1.0E-6, body.minZ, body.maxX, body.minY, body.maxZ);
                // Integer coordinates are equally far from several cell centres.
                Vec3 position = random.nextBoolean()
                        ? new Vec3(Math.rint(body.minX), Math.rint(body.minY), Math.rint(body.minZ))
                        : new Vec3((body.minX + body.maxX) / 2, body.minY, (body.minZ + body.maxZ) / 2);
                BlockSweep.Sweep used = sweep(world, box);
                if (used == null) continue;
                BlockPos expected = vanillaSupport(world, box, position);
                Optional<BlockPos> actual = BlockSweep.supporting(used, position);
                assertEquals(Optional.ofNullable(expected), actual, "round " + round + " box " + box);
                if (expected != null) supported++;
            }
        }
        assertTrue(supported > 5000, "queries must actually find blocks: " + supported);
    }

    /** The loop of {@code CollisionGetter.findSupportingBlock}. */
    private static BlockPos vanillaSupport(World world, AABB box, Vec3 position) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        BlockCollisions<BlockPos> blocks = new BlockCollisions<>(world, CollisionContext.empty(), box, false,
                (pos, shape) -> pos);
        while (blocks.hasNext()) {
            BlockPos pos = blocks.next();
            double distance = pos.distToCenterSqr(position);
            if (distance < bestDistance || distance == bestDistance && (best == null || best.compareTo((Vec3i) pos) < 0)) {
                best = pos.immutable();
                bestDistance = distance;
            }
        }
        return best;
    }

    private static boolean noOp(World world, AABB target, Vec3 from, Vec3 to) {
        return BlockSweep.insideIsNoOp(world, target, from, to);
    }

    @Test
    void insidePassIsOnlySkippedWhenNoVisitedBlockCanAct() {
        World world = new World();
        for (int x = -3; x < 4; x++) {
            for (int z = -3; z < 4; z++) world.set(x, 15, z, Blocks.STONE.defaultBlockState());
        }
        // A 0.6 x 1.95 body whose feet rest on the floor, walking across the section border at x = 0.
        Vec3 from = new Vec3(-0.5, 16, 0.5);
        Vec3 to = new Vec3(0.4, 16, 0.5);
        AABB target = new AABB(to.x - 0.3, to.y, to.z - 0.3, to.x + 0.3, to.y + 1.95, to.z + 0.3);
        assertTrue(noOp(world, target, from, to));
        for (Block acting : new Block[]{Blocks.COBWEB, Blocks.WATER, Blocks.SWEET_BERRY_BUSH, Blocks.NETHER_PORTAL}) {
            // Only the start of the movement reaches this cell.
            world.set(-1, 17, 0, acting.defaultBlockState());
            assertFalse(noOp(world, target, from, to), acting.toString());
            assertTrue(noOp(world, target, to, to), acting.toString());
            world.set(-1, 17, 0, Blocks.AIR.defaultBlockState());
        }
        // The floor cell is within reach of vanilla's corner clamping, so it counts too.
        world.set(0, 15, 0, Blocks.END_PORTAL.defaultBlockState());
        assertFalse(noOp(world, target, from, to));
    }

    @Test
    void insidePassIsKeptNextToUnloadedChunksAndForLongMoves() {
        World world = new World();
        AABB edge = new AABB(31.7, 16, 0.2, 32.3, 17, 0.8);
        assertFalse(noOp(world, edge, new Vec3(32, 16, 0.5), new Vec3(32, 16, 0.5)));
        AABB body = new AABB(0.2, 16, 0.2, 0.8, 17, 0.8);
        assertFalse(noOp(world, body, new Vec3(-20, 0, 0), new Vec3(0, 16, 0)));
    }
}
