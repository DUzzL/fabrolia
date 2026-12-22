package com.axalotl.fabrolia.common.parallelised.utils;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.PathType;

/** Recognize a failed walk whose partial path the remaining search can no longer change. */
public final class SealedPath {
    private SealedPath() {}

    /**
     * Call between expansions of a single-target search with reach range 0, never while its
     * neighbors are still being processed. The caller guarantees an unmodified WalkNodeEvaluator
     * and PathFinder without debug capture, no Node hash collisions, a constant zero WALKABLE
     * malus and a mob whose fall distance does not change.
     *
     * @param best the target's current best node
     * @param goal the evaluator's own node at the target position, not the Target copy
     * @param cachedTypes the evaluator's per-search path types; only read
     */
    public static boolean canStop(Node best, Node goal, int maxFallDistance, Long2ObjectMap<PathType> cachedTypes) {
        // Vanilla never reopens a closed node, so this goal can be neither scored nor popped.
        // On the block grid nothing else is strictly closer than distance 1.
        if (!goal.closed || goal.inOpenSet() || best.distanceTo(goal) != 1.0F) return false;
        // Popped nodes keep their links and scores, but the evaluator may still write type and malus.
        // For a WALKABLE position every such write repeats these values, except a fall that is too deep.
        for (Node node = best; node != null; node = node.cameFrom) {
            if (!node.closed || node.inOpenSet() || node.type != PathType.WALKABLE || node.costMalus != 0.0F
                    || !shieldedFromDeepFall(node, maxFallDistance, cachedTypes)) return false;
        }
        return true;
    }

    /**
     * A fall blocks the position max(1, maxFallDistance + 1) below its start without reading its type.
     * It has to start in OPEN and cross only OPEN, so one other known type in that column rules it out.
     */
    private static boolean shieldedFromDeepFall(Node node, int maxFallDistance, Long2ObjectMap<PathType> cachedTypes) {
        int height = Math.max(1, maxFallDistance + 1);
        for (int dy = 1; dy <= height; dy++) {
            PathType type = cachedTypes.get(BlockPos.asLong(node.x, node.y + dy, node.z));
            // Not visited yet: proving more would need a world read.
            if (type == null) return false;
            if (type != PathType.OPEN) return true;
        }
        return false;
    }
}
