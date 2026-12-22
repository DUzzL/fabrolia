package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.FlatWalk;
import com.axalotl.fabrolia.common.parallelised.utils.PathTargetDistances;
import com.axalotl.fabrolia.common.parallelised.utils.SealedPath;
import com.axalotl.fabrolia.common.regions.RegionWorkerThread;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.BinaryHeap;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.Target;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;
import java.util.Set;

@Mixin(PathFinder.class)
public class PathFinderMixin {
    @Shadow @Final private NodeEvaluator nodeEvaluator;
    @Shadow @Final private BinaryHeap openSet;
    @Shadow private int maxVisitedNodes;
    @Unique private static final String FABROLIA_SEARCH = "findPath(Lnet/minecraft/world/level/pathfinder/Node;Ljava/util/Map;FIF)Lnet/minecraft/world/level/pathfinder/Path;";
    @Unique private PathTargetDistances fabrolia$distances;

    @WrapMethod(method = "findPath(Lnet/minecraft/world/level/PathNavigationRegion;Lnet/minecraft/world/entity/Mob;Ljava/util/Set;FIF)Lnet/minecraft/world/level/pathfinder/Path;")
    private synchronized @Nullable Path syncFindPath(PathNavigationRegion level, Mob entity, Set<BlockPos> targets, float maxPathLength, int reachRange, float maxVisitedNodesMultiplier, Operation<Path> original) {
        // The monitor is reentrant. A nested path query must not replace the outer search's targets.
        PathTargetDistances previous = fabrolia$distances;
        fabrolia$distances = null;
        try {
            return original.call(level, entity, targets, maxPathLength, reachRange, maxVisitedNodesMultiplier);
        } finally {
            fabrolia$distances = previous;
        }
    }

    // The start has its vanilla score and is the sole OPEN entry. Do not call the debug
    // supplier twice, or bypass prepare/done, the profiler or vanilla's path constructor.
    @ModifyExpressionValue(method = FABROLIA_SEARCH, at = @At(value = "INVOKE",
            target = "Ljava/util/function/BooleanSupplier;getAsBoolean()Z"))
    private boolean fabrolia$planWalk(boolean debug, Node start, Map<Target, BlockPos> goals,
            float limit, int reach, float multiplier, @Share("walkGoal") LocalRef<Node> pending) {
        if (!debug && reach == 0 && goals.size() == 1 && ((Object) this).getClass() == PathFinder.class) {
            pending.set(FlatWalk.prepare(nodeEvaluator, start, goals.keySet().iterator().next(),
                    limit, (int) (maxVisitedNodes * multiplier), openSet));
        }
        return debug;
    }

    @ModifyExpressionValue(method = FABROLIA_SEARCH, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/pathfinder/BinaryHeap;isEmpty()Z"))
    private boolean fabrolia$finishedWalk(boolean empty, Node start, Map<Target, BlockPos> goals,
            float limit, int reach, float multiplier, @Share("walkGoal") LocalRef<Node> pending) {
        Node goal = pending.get();
        if (empty || goal == null || !goal.closed) return empty;
        Node best = goals.keySet().iterator().next().getBestNode();
        if (!best.closed || best.distanceTo(goal) != 1.0F) return false;
        // At most one chain scan, even if a low ceiling shields only part of the path.
        pending.set(null);
        return SealedPath.canStop(best, goal, ((NodeEvaluatorAccessor) nodeEvaluator).fabrolia$mob().getMaxFallDistance(),
                ((WalkNodeEvaluatorInvoker) nodeEvaluator).fabrolia$cachedTypes());
    }

    @WrapMethod(method = "getBestH")
    private float fabrolia$scoreTargets(Node from, Set<Target> targets, Operation<Float> original) {
        if (targets.size() >= PathTargetDistances.MIN_TARGETS
                && Thread.currentThread() instanceof RegionWorkerThread worker
                && worker.canSharePathCalculations()) {
            if (fabrolia$distances == null) fabrolia$distances = PathTargetDistances.capture(targets);
            if (fabrolia$distances != null) {
                float best = fabrolia$distances.score(worker, from, targets);
                if (best >= 0) return best;
            }
        }
        return original.call(from, targets);
    }
}