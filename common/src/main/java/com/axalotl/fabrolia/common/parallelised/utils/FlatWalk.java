package com.axalotl.fabrolia.common.parallelised.utils;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import com.axalotl.fabrolia.common.mixin.entity.movement.NodeEvaluatorAccessor;
import com.axalotl.fabrolia.common.mixin.entity.movement.WalkNodeEvaluatorInvoker;
import com.axalotl.fabrolia.common.platform.PlatformUtils;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.Target;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jetbrains.annotations.Nullable;

/** A single exact goal, with an unmodified ground evaluator and zero WALKABLE cost. */
public final class FlatWalk {
    private static final float DIAGONAL = (float) Math.sqrt(2.0);

    private FlatWalk() {}

    // NeoForge supplies additional position-dependent path hooks outside MixinSquared.
    private static final class Loader {
        static final boolean FABRIC = PlatformUtils.isModLoaded("fabricloader");
    }

    /** Return a goal to monitor for a sealed failure, or null if no more work is needed. */
    public static @Nullable Node prepare(NodeEvaluator evaluator, Node start, Target target,
                                         float limit, int budget, BinaryHeap open) {
        if (evaluator.getClass() != WalkNodeEvaluator.class || target.getClass() != Target.class
                || start.type != PathType.WALKABLE || start.costMalus != 0 || start.y != target.y
                || !(limit > 1 && limit <= 56) || budget <= 2
                || FabroliaConfig.disabled || !PathSearchCompatibility.nativeWalk() || !Loader.FABRIC) return null;
        var access = (NodeEvaluatorAccessor) evaluator;
        Mob mob = access.fabrolia$mob();
        BlockPos origin = mob.blockPosition();
        if (mob.getClass() != Villager.class || mob.isPassenger() || !(mob.level() instanceof ServerLevel level)
                || access.fabrolia$width() != 1 || access.fabrolia$depth() != 1 || access.fabrolia$height() != 2
                || origin.getX() != start.x || origin.getY() != start.y || origin.getZ() != start.z
                || mob.getPathfindingMalus(PathType.WALKABLE) != 0 || mob.maxUpStep() > 1
                || access.fabrolia$context().level().getClass() != PathNavigationRegion.class) return null;
        // Node.createHash has only 7 unconditional bits per horizontal axis and 8 for Y.
        // Include rejected neighbors, the extra fall probe, and unbounded non-floating water scans.
        int dx = Math.abs(target.x - start.x), dz = Math.abs(target.z - start.z);
        if (dx >= limit || dz >= limit || mob.getMaxFallDistance() > 32
                || (!evaluator.canFloat() && start.y - level.getMinY() + limit + 1 >= 256)) return null;
        long bits = directions(Math.max(dx, dz), Math.min(dx, dz), limit, budget);
        if (bits < 0) return null;
        var region = (PathNavigationRegion) access.fabrolia$context().level();
        if (!stableTerrain(level, region, start, target)) return null;
        Node goal = access.fabrolia$node(target.x, target.y, target.z);
        if (!tryWalk(start, target, goal, (WalkNodeEvaluatorInvoker) evaluator, dx, dz, bits)) return goal;
        open.pop();
        open.insert(goal);
        return null;
    }

    private static boolean stableTerrain(ServerLevel level, PathNavigationRegion region, Node from, Target to) {
        boolean regional = RegionScheduler.isActive();
        if (!regional && Thread.currentThread() != level.getServer().getRunningThread()) return false;
        if (from.y < level.getMinY() + 1 || from.y + 2 > level.getMaxY()) return false;
        var pos = new BlockPos.MutableBlockPos();
        int low = level.getSectionIndex(from.y - 1), high = level.getSectionIndex(from.y + 2);
        // Foot and head queries include a one-block halo. Never load a chunk on a speculative read.
        for (int x = (Math.min(from.x, to.x) - 1) >> 4; x <= (Math.max(from.x, to.x) + 1) >> 4; x++) {
            for (int z = (Math.min(from.z, to.z) - 1) >> 4; z <= (Math.max(from.z, to.z) + 1) >> 4; z++) {
                if (regional && !RegionScheduler.ownsCurrentContext(level, pos.set(x << 4, from.y, z << 4))) return false;
                if (!(region.getChunkForCollisions(x, z) instanceof LevelChunk chunk)
                        || chunk.getClass() != LevelChunk.class) return false;
                for (int i = low; i <= high; i++) {
                    if (chunk.getSection(i).maybeHas(FlatWalk::dynamicBlock)) return false;
                }
            }
        }
        return true;
    }

    private static boolean dynamicBlock(BlockState state) {
        return state.getBlock().hasDynamicShape()
                || !state.getBlock().getClass().getName().startsWith("net.minecraft.world.level.block.");
    }

    /**
     * One bit per major-axis step, set for a diagonal. A negative result declines the whole walk.
     * On a level plane the cheapest possible cardinal advances the major coordinate, and the
     * cheapest diagonal advances both. Moving vertically can only increase distance and h.
     * Both bounds assume zero penalty. If the winner is legal at that price and its f strictly
     * decreases, neither siblings nor an older OPEN entry can win. The start's h is unweighted,
     * so the first step competes only with its siblings. Never break a heap tie here.
     */
    static long directions(int major, int minor, float limit, int budget) {
        if (major < 2 || major >= 64 || major + 1 >= budget) return -1;
        float g = 0;
        float previous = Float.POSITIVE_INFINITY;
        long bits = 0;
        for (int step = 0; step < major; step++) {
            int remaining = major - step - 1;
            float straight = g + 1.0F + 1.5F * distance(remaining, minor);
            float diagonal = g + DIAGONAL + 1.5F * distance(remaining, minor - 1);
            if (straight == diagonal) return -1;
            if (straight < diagonal) {
                if (remaining + 1 == minor || !(straight < previous)) return -1;
                previous = straight;
                g += 1.0F;
            } else {
                if (minor == 0 || !(diagonal < previous)) return -1;
                previous = diagonal;
                g += DIAGONAL;
                bits |= 1L << step;
                minor--;
            }
        }
        return minor == 0 && g < limit ? bits : -1;
    }

    private static float distance(int a, int b) {
        // Both coordinates are under 64: the sum of squares is exactly representable as a float.
        return (float) Math.sqrt(a * a + b * b);
    }

    /** Only warm the evaluator's ordinary path-type cache until the entire walk is certified. */
    private static boolean tryWalk(Node start, Target target, Node goal, WalkNodeEvaluatorInvoker walk,
                                   int dx, int dz, long bits) {
        double jumpHeight = 1.125;
        int steps = Math.max(dx, dz);
        int sx = Integer.signum(goal.x - start.x), sz = Integer.signum(goal.z - start.z);
        int x = start.x, y = start.y, z = start.z;
        var pos = new BlockPos.MutableBlockPos(x, y, z);
        double floor = walk.fabrolia$floor(pos);
        for (int i = 0; i < steps; i++) {
            boolean diagonal = (bits & (1L << i)) != 0;
            // Two ordinary same-height cardinal neighbors satisfy vanilla's diagonal corner rule.
            if (diagonal && (!admissible(walk, pos.set(x + sx, y, z), floor, jumpHeight)
                    || !admissible(walk, pos.set(x, y, z + sz), floor, jumpHeight))) return false;
            if (dx >= dz || diagonal) x += sx;
            if (dz > dx || diagonal) z += sz;
            double next = walk.fabrolia$floor(pos.set(x, y, z));
            if (next - floor > jumpHeight || walk.fabrolia$cachedType(x, y, z) != PathType.WALKABLE) return false;
            floor = next;
        }

        // No earlier expansion could have generated a later major coordinate. The chosen chain
        // therefore has no reparenting or overwritten walkedDistance. Leave the last pop to vanilla.
        Node previous = start;
        for (int i = 0; i < steps; i++) {
            boolean diagonal = (bits & (1L << i)) != 0;
            x = previous.x + (dx >= dz || diagonal ? sx : 0);
            z = previous.z + (dz > dx || diagonal ? sz : 0);
            Node next = i + 1 == steps ? goal : ((NodeEvaluatorAccessor) walk).fabrolia$node(x, y, z);
            previous.closed = true;
            next.type = PathType.WALKABLE;
            next.cameFrom = previous;
            next.walkedDistance = next.g = previous.g + (diagonal ? DIAGONAL : 1.0F);
            next.h = next.distanceTo(target) * 1.5F;
            next.f = next.g + next.h;
            previous = next;
        }
        target.updateBest(0, goal);
        return true;
    }

    private static boolean admissible(WalkNodeEvaluatorInvoker walk, BlockPos pos, double floor, double jumpHeight) {
        return walk.fabrolia$floor(pos) - floor <= jumpHeight
                && walk.fabrolia$cachedType(pos.getX(), pos.getY(), pos.getZ()) == PathType.WALKABLE;
    }
}
