package com.axalotl.fabrolia.fabric.gametest;

import com.axalotl.fabrolia.common.parallelised.utils.PathSearchCompatibility;
import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntSupplier;
import java.util.stream.IntStream;

/**
 * Runs the same real search twice in the same world: once with a plain {@link PathFinder}, which
 * may take Fabrolia's shortcuts, and once with a subclass, which never does. Every field a caller
 * can read from the returned path has to match, also when the search fails or runs out of budget.
 */
public final class PathFinderGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger(PathFinderGameTest.class);
    private static final String MEASURE = "fabrolia.test.pathfinding.measure";

    /** A villager's follow range of 48 and the visit budget its navigation derives from it. */
    private static final Query VILLAGER = new Query(768, 48.0f, 0, 1.0f);
    /** Every cut-off early in a search, then samples up to exhausting the 256-cell floor. */
    private static final int[] BUDGETS = IntStream.concat(
            IntStream.rangeClosed(1, 64), IntStream.iterate(71, n -> n <= 270, n -> n + 7)).toArray();

    @GameTest
    public void directGoals(GameTestHelper test) {
        test.assertTrue(FabricLoader.getInstance().isModLoaded("lithium") == Boolean.getBoolean("fabrolia.test.lithium"),
                "fixture: Lithium loading does not match the requested runtime");
        try (var arena = new Arena(test)) {
            for (boolean ceiling : new boolean[]{false, true}) {
                arena.scene("direct", ceiling);
                arena.stand(7, 1, 7);
                arena.requireShortcut(arena.at(13, 1, 7));
                for (int dx = -6; dx <= 6; dx++) {
                    for (int dz = -6; dz <= 6; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) < 3) continue;
                        arena.expectReached(VILLAGER, arena.at(7 + dx, 1, 7 + dz));
                    }
                }
                for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                    arena.stand(7, 1, 7);
                    for (int z : new int[]{7, 12, 9, 5}) {
                        arena.sweepLimits(arena.at(13, 1, z));
                    }
                }
                arena.turn = 0;
            }
        }
        test.succeed();
    }

    @GameTest
    public void foliageUsesTheActiveWalkingRules(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            arena.scene("leaves", false);
            arena.stand(7, 1, 7);
            arena.set(10, 1, 7, Blocks.OAK_LEAVES);
            arena.set(10, 2, 7, Blocks.OAK_LEAVES);
            BlockPos goal = arena.at(13, 1, 7);
            PathState path = arena.expectReached(VILLAGER, goal);
            // Both legal outcomes exist: an ordinary evaluator detours; a mod may allow passage.
            if (path.nodes.stream().anyMatch(node -> node.at(arena.at(10, 1, 7)))) {
                arena.requireShortcut(goal);
            }
            arena.expectReached(VILLAGER, arena.at(13, 1, 12));
        }
        test.succeed();
    }

    @GameTest
    public void scaledVillagerUsesItsWholeFootprint(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            arena.scene("scaled villager", false);
            arena.mob.getAttribute(Attributes.SCALE).setBaseValue(2);
            arena.mob.refreshDimensions();
            test.assertTrue(arena.mob.getBbWidth() >= 1.0F, "fixture: villager must be more than one cell wide");
            arena.stand(7, 1, 7);
            arena.set(11, 1, 8, Blocks.OAK_FENCE);
            // The straight line is clear at z=7, but the second column of this mob hits the fence.
            PathState path = arena.expectReached(VILLAGER, arena.at(13, 1, 7));
            test.assertTrue(path.nodes.stream().noneMatch(node -> node.at(arena.at(11, 1, 7))),
                    "scaled mob walked through a fence");
        }
        test.succeed();
    }

    @GameTest
    public void missingChunkDoesNotPoisonOtherSearches(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            arena.scene("partial chunk view", false);
            var wall = arena.at(6, 0, 6);
            var other = wall.offset(16, 0, 0);
            var narrow = new PathNavigationRegion(arena.level, other, other);
            var full = arena.region();
            var types = arena.level.getPathTypeCache();
            types.invalidate(wall);
            test.assertTrue(types.getOrCompute(narrow, wall) == PathType.OPEN, "outside view must be air");
            test.assertTrue(types.getOrCompute(full, wall) == PathType.BLOCKED, "placeholder masked the wall");
            test.assertTrue(types.getOrCompute(narrow, wall) == PathType.BLOCKED, "narrow view bypassed a level cache hit");
            types.invalidate(wall);
            test.assertTrue(types.getOrCompute(narrow, wall) == PathType.OPEN, "invalidated wall survived the cache miss");
            test.assertTrue(types.getOrCompute(full, wall) == PathType.BLOCKED, "second miss published placeholder air");
        }
        test.succeed();
    }

    @GameTest
    public void fencesAndCorners(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                for (boolean ceiling : new boolean[]{false, true}) {
                    for (Block block : new Block[]{Blocks.OAK_FENCE, Blocks.STONE}) {
                        for (int width = 0; width <= 3; width++) {
                            arena.scene("obstacle " + block + " width " + width, ceiling);
                            arena.stand(7, 1, 7);
                            for (int z = 7 - width; z <= 7 + width; z++) arena.set(9, 1, z, block);
                            arena.expectReached(VILLAGER, arena.at(12, 1, 7));
                            arena.expectReached(VILLAGER, arena.at(12, 1, 9));
                        }
                        // One or both blocks beside a diagonal step, next to the start and midway.
                        for (int step = 0; step <= 2; step += 2) {
                            for (int sides = 1; sides <= 3; sides++) {
                                arena.scene("corner " + block + " sides " + sides + " step " + step, ceiling);
                                arena.stand(7, 1, 7);
                                if ((sides & 1) != 0) arena.set(8 + step, 1, 7 + step, block);
                                if ((sides & 2) != 0) arena.set(7 + step, 1, 8 + step, block);
                                var path = arena.expectReached(VILLAGER, arena.at(12, 1, 12));
                                if (step == 0 && block == Blocks.OAK_FENCE) {
                                    test.assertFalse(path.nodes.get(1).at(arena.at(8, 1, 8)),
                                            "fixture: a villager must not cut a fenced corner");
                                }
                            }
                        }
                    }
                }
            }
        }
        test.succeed();
    }

    @GameTest
    public void stepsAndDrops(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                for (int height = 1; height <= 4; height++) {
                    arena.scene("plateau " + height, false);
                    for (int x = 9; x < Arena.SIZE; x++) {
                        for (int z = 0; z < Arena.SIZE; z++) {
                            for (int y = 1; y <= height; y++) arena.set(x, y, z, Blocks.STONE);
                        }
                    }
                    arena.stand(5, 1, 7);
                    var up = arena.compare(VILLAGER, arena.at(12, 1 + height, 7));
                    test.assertValueEqual(up.reached, height == 1, "fixture: climbing " + height + " blocks");
                    arena.stand(12, 1 + height, 7);
                    var down = arena.compare(VILLAGER, arena.at(5, 1, 7));
                    test.assertValueEqual(down.reached, height <= 3, "fixture: dropping " + height + " blocks");

                    arena.set(5, 1, 7, Blocks.OAK_FENCE);
                    arena.expectPartial(VILLAGER, arena.at(5, 1, 7));
                    arena.set(5, 1, 7, Blocks.AIR);
                    arena.stand(5, 1, 7);
                    arena.set(12, 1 + height, 7, Blocks.OAK_FENCE);
                    arena.expectPartial(VILLAGER, arena.at(12, 1 + height, 7));
                }
            }
        }
        test.succeed();
    }

    @GameTest
    public void detourAndBudget(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                for (boolean ceiling : new boolean[]{false, true}) {
                    BlockPos goal = arena.detour(ceiling);
                    var path = arena.expectReached(VILLAGER, goal);
                    test.assertTrue(path.nodes.size() > 12, "fixture: the wall must force a detour");
                    arena.sweepLimits(goal);

                    // Close the gap. The goal is an ordinary free cell which cannot be reached.
                    arena.scene = "closed wall";
                    arena.set(9, 1, 14, Blocks.OAK_FENCE);
                    arena.set(9, 1, 15, Blocks.OAK_FENCE);
                    arena.expectPartial(VILLAGER, goal);
                }
            }
        }
        test.succeed();
    }

    @GameTest
    public void sealedFence(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            arena.requireShortcut(arena.sealed(true));
            arena.scene("sealed fence", true);
            arena.stand(7, 1, 7);
            for (int dx = -6; dx <= 6; dx++) {
                for (int dz = -6; dz <= 6; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) < 3) continue;
                    arena.set(7 + dx, 1, 7 + dz, Blocks.OAK_FENCE);
                    BlockPos goal = arena.at(7 + dx, 1, 7 + dz);
                    arena.expectBeside(arena.expectPartial(VILLAGER, goal), goal);
                    arena.set(7 + dx, 1, 7 + dz, Blocks.AIR);
                }
            }
            for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                for (boolean ceiling : new boolean[]{false, true}) {
                    BlockPos goal = arena.sealed(ceiling);
                    arena.expectBeside(arena.expectPartial(VILLAGER, goal), goal);
                    arena.sweepPartial(goal);

                    // The best cell on the near side is two blocks away. The search has to go on
                    // to the far side, although the result remains a failure either way.
                    goal = arena.sealedBehindWall(ceiling);
                    arena.expectBeside(arena.expectPartial(VILLAGER, goal), goal);
                    arena.sweepPartial(goal);
                }

                // Later in the search, stairs lead to a ledge four blocks above the finished path.
                // Rejecting that fall marks the landing cell as blocked, also inside the result.
                BlockPos goal = arena.sealedBelowLedge();
                var path = arena.expectPartial(VILLAGER, goal);
                arena.expectBeside(path, goal);
                test.assertTrue(path.nodes.stream().anyMatch(node -> node.type == PathType.BLOCKED),
                        "fixture: a rejected fall must rewrite a node of the result");
                arena.sweepPartial(goal);
            }
        }
        test.succeed();
    }

    /** Arguments outside the plain single-goal search. */
    @GameTest
    public void otherArguments(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            for (arena.turn = 0; arena.turn < 4; arena.turn++) {
                BlockPos fence = arena.sealed(true);
                BlockPos open = arena.at(4, 1, 13);
                arena.set(12, 1, 2, Blocks.OAK_FENCE);
                BlockPos otherFence = arena.at(12, 1, 2);
                arena.expectReached(new Query(768, 48.0f, 1, 1.0f), fence);
                arena.expectReached(new Query(768, 48.0f, 2, 1.0f), fence);
                arena.expectReached(VILLAGER, fence, open);
                arena.expectReached(VILLAGER, open, arena.at(13, 1, 13));
                arena.expectPartial(VILLAGER, fence, otherFence);
                arena.expectReached(VILLAGER, arena.mob.blockPosition());
                for (float multiplier : new float[]{0.0f, 0.01f, 0.1f, 0.5f, 2.0f}) {
                    arena.compare(new Query(768, 48.0f, 0, multiplier), open);
                    arena.compare(new Query(768, 48.0f, 0, multiplier), fence);
                }
                // Inside the ceiling, inside the floor and beyond the edge of the platform.
                arena.expectPartial(VILLAGER, arena.at(12, 3, 9));
                arena.expectPartial(VILLAGER, arena.at(12, 0, 9));
                arena.expectPartial(VILLAGER, arena.at(20, 1, 9));

                arena.captureDebug(true);
                for (BlockPos goal : new BlockPos[]{open, fence}) {
                    var path = arena.compare(VILLAGER, goal);
                    test.assertTrue(path.debugClosed != null && !path.debugClosed.isEmpty(),
                            "fixture: debug capture must be active");
                }
                arena.captureDebug(false);
                arena.expectReached(VILLAGER, open);
            }
        }
        test.succeed();
    }

    /** Fixed pseudo-random floors with fences, steps, slabs, fire costs and holes. */
    @GameTest
    public void mixedFloors(GameTestHelper test) {
        try (var arena = new Arena(test)) {
            int reached = 0;
            int partial = 0;
            for (int seed = 0; seed < 40; seed++) {
                var random = new Random(seed);
                arena.scene("mixed floor, seed " + seed, random.nextBoolean());
                arena.stand(7, 1, 7);
                for (int x = 0; x < Arena.SIZE; x++) {
                    for (int z = 0; z < Arena.SIZE; z++) {
                        if (Math.abs(x - 7) <= 1 && Math.abs(z - 7) <= 1) continue;
                        switch (random.nextInt(24)) {
                            case 0, 1, 2 -> arena.set(x, 1, z, Blocks.OAK_FENCE);
                            case 3, 4 -> arena.set(x, 1, z, Blocks.STONE);
                            case 5 -> arena.set(x, 1, z, Blocks.STONE_SLAB);
                            case 6 -> arena.set(x, 0, z, Blocks.MAGMA_BLOCK);
                            case 7 -> arena.set(x, 0, z, Blocks.AIR);
                            default -> {}
                        }
                    }
                }
                for (int i = 0; i < 6; i++) {
                    int x = random.nextInt(Arena.SIZE);
                    int z = random.nextInt(Arena.SIZE);
                    BlockPos goal = arena.at(x, 1, z);
                    if (arena.compare(VILLAGER, goal).reached) reached++;
                    else partial++;
                    arena.compare(new Query(1 + random.nextInt(200), 4.0f + random.nextInt(24), 0, 1.0f), goal);
                }
            }
            test.assertTrue(reached > 0 && partial > 0, "fixture: both outcomes must occur");
        }
        test.succeed();
    }

    /** Off by default. Prints work and time per search and never fails because of either. */
    @GameTest
    public void measurement(GameTestHelper test) {
        if (Boolean.getBoolean(MEASURE)) {
            try (var arena = new Arena(test)) {
                arena.scene("direct", false);
                arena.stand(7, 1, 7);
                measure(arena, arena.at(13, 1, 7));
                measure(arena, arena.detour(true));
                measure(arena, arena.sealed(true));
                measure(arena, arena.sealedBehindWall(true));
            }
        }
        test.succeed();
    }

    private static volatile int consumed;

    private static void measure(Arena arena, BlockPos goal) {
        final int warmup = 4;
        final int rounds = 11;
        final int searches = 40;
        var pair = arena.villagerLike;
        arena.compare(VILLAGER, goal);
        int defaultNodes = nodeCount(pair.fabrolia.evaluator);
        int originalNodes = nodeCount(pair.original.evaluator);

        // The last three include the first. A budget of one leaves only setup and result building.
        var once = new Query(1, VILLAGER.range, VILLAGER.reach, VILLAGER.multiplier);
        IntSupplier[] lanes = {
                () -> arena.region().getHeight(),
                () -> arena.search(pair.original, once, goal).getNodeCount(),
                () -> arena.search(pair.original, VILLAGER, goal).getNodeCount(),
                () -> arena.search(pair.fabrolia, VILLAGER, goal).getNodeCount()
        };
        double[][] micros = new double[lanes.length][rounds - warmup];
        for (int round = 0; round < rounds; round++) {
            for (int i = 0; i < lanes.length; i++) {
                int lane = (round + i) % lanes.length;
                int sum = 0;
                long start = System.nanoTime();
                for (int n = 0; n < searches; n++) sum += lanes[lane].getAsInt();
                long elapsed = System.nanoTime() - start;
                consumed = sum;
                if (round >= warmup) micros[lane][round - warmup] = elapsed / 1000.0 / searches;
            }
        }
        for (double[] lane : micros) Arrays.sort(lane);
        int median = (rounds - warmup) / 2;
        LOGGER.info("pathfinding [{}] nodes created: default {}, original {}; median us: region {}, original setup {}, original {}, default {}",
                arena.scene, defaultNodes, originalNodes,
                round(micros[0][median]), round(micros[1][median]), round(micros[2][median]), round(micros[3][median]));
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /** The evaluator clears its nodes at the start of the next search, not at the end of this one. */
    private static int nodeCount(WalkNodeEvaluator evaluator) {
        try {
            var field = NodeEvaluator.class.getDeclaredField("nodes");
            field.setAccessible(true);
            return ((Map<?, ?>) field.get(evaluator)).size();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Query(int budget, float range, int reach, float multiplier) {}

    /** The shortcuts require exactly PathFinder. All other code is the same for both. */
    private static final class OriginalPathFinder extends PathFinder {
        OriginalPathFinder(NodeEvaluator evaluator, int maxVisitedNodes) {
            super(evaluator, maxVisitedNodes);
        }
    }

    private record Search(PathFinder finder, WalkNodeEvaluator evaluator) {
        static Search create(boolean original, boolean villagerLike) {
            var evaluator = new WalkNodeEvaluator();
            if (villagerLike) {
                evaluator.setCanOpenDoors(true);
                evaluator.setCanFloat(true);
            }
            return new Search(original ? new OriginalPathFinder(evaluator, VILLAGER.budget)
                    : new PathFinder(evaluator, VILLAGER.budget), evaluator);
        }
    }

    /** Kept across searches, as in a navigation: state left behind by one search breaks the next. */
    private record Pair(Search fabrolia, Search original) {
        static Pair create(boolean villagerLike) {
            return new Pair(Search.create(false, villagerLike), Search.create(true, villagerLike));
        }
    }

    private record NodeState(int x, int y, int z, float g, float h, float f, float walkedDistance, float costMalus,
                             int heapIdx, boolean closed, PathType type, BlockPos cameFrom) {
        static NodeState of(Node node) {
            return new NodeState(node.x, node.y, node.z, node.g, node.h, node.f, node.walkedDistance, node.costMalus,
                    node.heapIdx, node.closed, node.type, node.cameFrom == null ? null : node.cameFrom.asBlockPos());
        }

        boolean at(BlockPos pos) {
            return x == pos.getX() && y == pos.getY() && z == pos.getZ();
        }
    }

    /** Values, not references: nodes are mutable. */
    private record PathState(boolean reached, BlockPos target, float distToTarget, int nextNodeIndex, boolean linked,
                             List<NodeState> nodes, List<NodeState> debugOpen, List<NodeState> debugClosed) {
        static PathState of(Path path) {
            var nodes = new ArrayList<NodeState>(path.getNodeCount());
            boolean linked = true;
            Node previous = null;
            for (int i = 0; i < path.getNodeCount(); i++) {
                Node node = path.getNode(i);
                linked &= node.cameFrom == previous;
                nodes.add(NodeState.of(node));
                previous = node;
            }
            var debug = path.debugData();
            return new PathState(path.canReach(), path.getTarget(), path.getDistToTarget(), path.getNextNodeIndex(),
                    linked, nodes, debug == null ? null : debug.openSet().stream().map(NodeState::of).toList(),
                    debug == null ? null : debug.closedSet().stream().map(NodeState::of).toList());
        }

        NodeState end() {
            return nodes.getLast();
        }

        String difference(PathState other) {
            for (int i = 0; i < Math.min(nodes.size(), other.nodes.size()); i++) {
                if (!nodes.get(i).equals(other.nodes.get(i))) {
                    return "node " + i + ": original " + nodes.get(i) + ", default " + other.nodes.get(i);
                }
            }
            return "original " + this + ", default " + other;
        }
    }

    /** One chunk of stone floor in mid-air. Built, used and removed within one server tick. */
    private static final class Arena implements AutoCloseable {
        static final int SIZE = 16;
        private static final int LAYERS = 6;
        private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

        final GameTestHelper test;
        final ServerLevel level;
        final BlockPos origin;
        final Villager mob;
        final IslandRegistry.PIsland claimed;
        final Pair plain = Pair.create(false);
        final Pair villagerLike = Pair.create(true);
        /** Quarter turns applied to all coordinates, so that each scene covers both signs of both axes. */
        int turn;
        String scene;
        private boolean defaultFirst;

        Arena(GameTestHelper test) {
            this.test = test;
            level = test.getLevel();
            BlockPos anchor = test.absolutePos(new BlockPos(3, 3, 3));
            var key = ChunkPos.containing(anchor);
            origin = new BlockPos(key.getMinBlockX(), anchor.getY() + 48, key.getMinBlockZ());
            // Below this status a block change does not invalidate the level's path type cache.
            test.assertTrue(level.getChunk(key.x(), key.z()).getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING),
                    "fixture: the test chunk must be ticking");
            mob = EntityTypes.VILLAGER.create(level, EntitySpawnReason.COMMAND);
            mob.setAge(0);
            mob.snapTo(origin.getX() + 0.5, origin.getY() + 1.0, origin.getZ() + 0.5, 0.0f, 0.0f);
            test.assertTrue(level.addFreshEntity(mob), "fixture: could not insert the villager");
            var runtime = RegionScheduler.forLevel(level);
            var owner = runtime == null ? null : runtime.islandOwnerOfChunk(key.pack());
            claimed = owner != null && IslandCommands.mainClaimScoped(owner) ? owner : null;
        }

        BlockPos at(int x, int y, int z) {
            return switch (turn) {
                case 0 -> origin.offset(x, y, z);
                case 1 -> origin.offset(SIZE - 1 - z, y, x);
                case 2 -> origin.offset(SIZE - 1 - x, y, SIZE - 1 - z);
                case 3 -> origin.offset(z, y, SIZE - 1 - x);
                default -> throw new IllegalStateException("turn " + turn);
            };
        }

        void set(int x, int y, int z, Block block) {
            level.setBlock(at(x, y, z), block.defaultBlockState(), FLAGS);
        }

        /** The ceiling leaves two free blocks, so nothing can jump or fall onto a floor cell. */
        void scene(String name, boolean ceiling) {
            scene = name + (ceiling ? ", ceiling" : ", open");
            for (int y = 0; y < LAYERS; y++) {
                Block block = y == 0 || ceiling && y == 3 ? Blocks.STONE : Blocks.AIR;
                for (int x = 0; x < SIZE; x++) {
                    for (int z = 0; z < SIZE; z++) set(x, y, z, block);
                }
            }
        }

        void stand(int x, int y, int z) {
            BlockPos pos = at(x, y, z);
            mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, 0.0f, 0.0f);
            mob.setOnGround(true);
        }

        BlockPos detour(boolean ceiling) {
            scene("detour", ceiling);
            stand(4, 1, 7);
            for (int z = 0; z <= 13; z++) set(9, 1, z, Blocks.OAK_FENCE);
            return at(12, 1, 7);
        }

        BlockPos sealed(boolean ceiling) {
            scene("sealed fence", ceiling);
            stand(4, 1, 7);
            set(12, 1, 7, Blocks.OAK_FENCE);
            return at(12, 1, 7);
        }

        BlockPos sealedBehindWall(boolean ceiling) {
            scene("sealed fence behind wall", ceiling);
            stand(4, 1, 7);
            for (int z = 2; z <= 13; z++) set(9, 1, z, Blocks.OAK_FENCE);
            set(10, 1, 7, Blocks.OAK_FENCE);
            return at(10, 1, 7);
        }

        BlockPos sealedBelowLedge() {
            BlockPos goal = sealed(false);
            scene = "sealed fence below ledge";
            for (int x = 3; x <= 10; x++) {
                for (int y = 1; y <= Math.min(x - 2, 4); y++) set(x, y, 8, Blocks.STONE);
            }
            return goal;
        }

        void captureDebug(boolean capture) {
            for (Pair pair : new Pair[]{plain, villagerLike}) {
                pair.fabrolia.finder.setCaptureDebug(() -> capture);
                pair.original.finder.setCaptureDebug(() -> capture);
            }
        }

        PathNavigationRegion region() {
            return new PathNavigationRegion(level, origin.offset(-8, -8, -8), origin.offset(SIZE + 7, 15, SIZE + 7));
        }

        Path search(Search search, Query query, BlockPos... goals) {
            search.finder.setMaxVisitedNodes(query.budget);
            return search.finder.findPath(region(), mob, new LinkedHashSet<>(Arrays.asList(goals)),
                    query.range, query.reach, query.multiplier);
        }

        private PathState observe(Search search, Query query, BlockPos... goals) {
            Path path = search(search, query, goals);
            if (path == null) test.fail(describe(query, goals) + ": no path object");
            return PathState.of(path);
        }

        PathState compare(Query query, BlockPos... goals) {
            defaultFirst = !defaultFirst;
            compare(plain, query, goals);
            return compare(villagerLike, query, goals);
        }

        private PathState compare(Pair pair, Query query, BlockPos... goals) {
            // Alternate per query, since the first search fills the level's cache for the second.
            PathState actual = defaultFirst ? observe(pair.fabrolia, query, goals) : null;
            PathState expected = observe(pair.original, query, goals);
            if (actual == null) actual = observe(pair.fabrolia, query, goals);

            NodeState start = expected.nodes.getFirst();
            if (!start.at(mob.blockPosition()) || start.type != PathType.WALKABLE) {
                test.fail(describe(query, goals) + ": fixture start is " + start);
            }
            if (!expected.linked || !expected.equals(actual)) {
                test.fail(describe(query, goals) + (pair == plain ? " (plain evaluator)" : " (villager evaluator)")
                        + ": " + expected.difference(actual));
            }
            return expected;
        }

        // Parity alone is vacuous if a compatibility or ownership gate always declines the search.
        void requireShortcut(BlockPos goal) {
            test.assertTrue(PathSearchCompatibility.nativeWalk(), "fixture: unsupported path transformer");
            test.assertTrue(!RegionScheduler.isActive() || RegionScheduler.ownsCurrentContext(level, goal),
                    "fixture: no spatial claim for " + goal);
            compare(VILLAGER, goal);
            int original = nodeCount(villagerLike.original.evaluator);
            int actual = nodeCount(villagerLike.fabrolia.evaluator);
            test.assertTrue(actual < original, scene + ": expected less search work, got " + actual + " vs " + original);
        }

        PathState expectReached(Query query, BlockPos... goals) {
            PathState path = compare(query, goals);
            if (!path.reached) test.fail(describe(query, goals) + ": fixture goal should be reachable");
            return path;
        }

        PathState expectPartial(Query query, BlockPos... goals) {
            PathState path = compare(query, goals);
            if (path.reached) test.fail(describe(query, goals) + ": fixture goal should not be reachable");
            return path;
        }

        void expectBeside(PathState path, BlockPos goal) {
            NodeState end = path.end();
            int distance = Math.abs(end.x - goal.getX()) + Math.abs(end.y - goal.getY()) + Math.abs(end.z - goal.getZ());
            if (distance != 1 || path.nodes.size() < 2) test.fail(scene + ": fixture path should end beside " + goal);
        }

        /** A reachable goal must also show up as unreached under the smallest limits. */
        void sweepLimits(BlockPos goal) {
            expectPartial(new Query(1, VILLAGER.range, 0, 1.0f), goal);
            sweepBudgets(goal);
            expectPartial(new Query(VILLAGER.budget, 1.0f, 0, 1.0f), goal);
            sweepRanges(goal);
            expectReached(VILLAGER, goal);
        }

        void sweepPartial(BlockPos goal) {
            sweepBudgets(goal);
            sweepRanges(goal);
            expectPartial(VILLAGER, goal);
        }

        private void sweepBudgets(BlockPos goal) {
            for (int budget : BUDGETS) compare(new Query(budget, VILLAGER.range, 0, 1.0f), goal);
        }

        private void sweepRanges(BlockPos goal) {
            for (float range = 0.5f; range <= 24.0f; range += 0.5f) {
                compare(new Query(VILLAGER.budget, range, 0, 1.0f), goal);
            }
        }

        private String describe(Query query, BlockPos... goals) {
            return scene + ", turn " + turn + ", from " + mob.blockPosition() + " to " + Arrays.toString(goals) + ", " + query;
        }

        @Override public void close() {
            try {
                mob.discard();
                for (int y = 0; y < LAYERS; y++) {
                    for (int x = 0; x < SIZE; x++) {
                        for (int z = 0; z < SIZE; z++) {
                            level.setBlock(origin.offset(x, y, z), Blocks.AIR.defaultBlockState(), FLAGS);
                        }
                    }
                }
            } finally {
                if (claimed != null) IslandCommands.mainRelease(claimed);
            }
        }
    }
}
