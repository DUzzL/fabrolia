package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Target;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SealedPathTest {
    private static final int FALL = 3;
    private final Long2ObjectOpenHashMap<PathType> types = new Long2ObjectOpenHashMap<>();
    private final Node start = popped(-3, -60, -7, null);
    private final Node middle = popped(-2, -60, -7, start);
    private final Node best = popped(-1, -60, -7, middle);
    private final Node goal = closedFence(0, -60, -7);

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** An expanded floor position directly under a ceiling. */
    private Node popped(int x, int y, int z, Node cameFrom) {
        Node node = new Node(x, y, z);
        node.type = PathType.WALKABLE;
        node.closed = true;
        node.cameFrom = cameFrom;
        above(node, 1, PathType.BLOCKED);
        return node;
    }

    private static Node closedFence(int x, int y, int z) {
        Node node = new Node(x, y, z);
        node.type = PathType.FENCE;
        node.costMalus = PathType.FENCE.getMalus();
        node.closed = true;
        return node;
    }

    private void above(Node node, int dy, PathType type) {
        types.put(BlockPos.asLong(node.x, node.y + dy, node.z), type);
    }

    private boolean canStop(int maxFallDistance) {
        return SealedPath.canStop(best, goal, maxFallDistance, types);
    }

    @Test void closedGoalNextToAFinishedShieldedPathStops() {
        assertTrue(canStop(FALL));
        assertTrue(SealedPath.canStop(best, closedFence(-1, -61, -7), FALL, types));
        assertTrue(SealedPath.canStop(start, closedFence(-4, -60, -7), FALL, types));
    }

    @Test void goalThatCanStillBeAcceptedContinues() {
        assertFalse(SealedPath.canStop(best, new Target(goal), FALL, types));
        new BinaryHeap().insert(goal);
        assertFalse(canStop(FALL));
        goal.heapIdx = -1;
        goal.closed = false;
        assertFalse(canStop(FALL));
    }

    @Test void onlyDistanceOneExcludesEveryCloserPosition() {
        assertFalse(SealedPath.canStop(best, best, FALL, types));
        assertFalse(SealedPath.canStop(best, closedFence(0, -61, -7), FALL, types));
        assertFalse(SealedPath.canStop(best, closedFence(1, -60, -7), FALL, types));
    }

    @Test void queuedBestCanStillGetAnotherParent() {
        best.closed = false;
        new BinaryHeap().insert(best);
        assertFalse(canStop(FALL));
        // A closed flag alone does not mean that the node has left the queue.
        best.closed = true;
        assertFalse(canStop(FALL));
    }

    @Test void everyAncestorMustHoldItsFinalTypeAndCost() {
        for (Node node : new Node[]{start, middle, best}) {
            node.type = PathType.WATER_BORDER;
            assertFalse(canStop(FALL));
            // An earlier deep fall; a later visit restores WALKABLE and zero.
            node.type = PathType.BLOCKED;
            node.costMalus = -1.0F;
            assertFalse(canStop(FALL));
            node.type = PathType.WALKABLE;
            assertFalse(canStop(FALL));
            node.costMalus = 0.0F;
            assertTrue(canStop(FALL));
        }
    }

    @Test void deepFallOntoAnyAncestorMustBeRuledOut() {
        for (Node node : new Node[]{start, middle, best}) {
            types.remove(BlockPos.asLong(node.x, node.y + 1, node.z));
            assertFalse(canStop(FALL), "an unvisited position proves nothing");
            for (int dy = 1; dy <= FALL + 1; dy++) above(node, dy, PathType.OPEN);
            // The fall starts at FALL + 1, so a lid above it does not help.
            above(node, FALL + 2, PathType.BLOCKED);
            assertFalse(canStop(FALL));
            above(node, FALL + 1, PathType.WALKABLE);
            assertTrue(canStop(FALL));
            assertFalse(canStop(FALL - 1), "a shorter limit starts the deep fall below the lid");
            above(node, 1, PathType.BLOCKED);
        }
    }

    @Test void zeroOrNegativeFallLimitStillBlocksThePositionBelowAnOpenOne() {
        for (int limit : new int[]{0, -1, -4}) {
            above(middle, 1, PathType.OPEN);
            above(middle, 2, PathType.BLOCKED);
            assertFalse(canStop(limit));
            above(middle, 1, PathType.BLOCKED);
            assertTrue(canStop(limit));
        }
    }
}
