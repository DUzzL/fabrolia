package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation;
import com.axalotl.fabrolia.common.regions.CrowdRandom;
import com.axalotl.fabrolia.common.regions.MobTurn;
import com.axalotl.fabrolia.common.regions.NavRecompute;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(PathNavigation.class)
public abstract class FabroliaPathNavigationMixin implements FabroliaSafeNavigation {

    @Shadow
    protected Path path;

    @Shadow
    protected boolean hasDelayedRecomputation;

    @Shadow
    @Final
    protected Mob mob;

    @Shadow
    @Final
    protected Level level;

    @Override
    public Mob fabrolia$navMob() {
        return this.mob;
    }

    /**
     * Exempt from the blanket nav monitor ({@code SynchronisePlugin}): defers cross-context
     * {@code stop()} calls to the owner's island lane rather than blocking on the owner's monitor
     * or racing its tick. Owner-context calls run vanilla.
     */
    @Inject(method = "stop", at = @At("HEAD"), cancellable = true)
    private void fabrolia$routedStop(CallbackInfo ci) {
        if (CrowdRandom.ENABLED && MobTurn.active() && !MobTurn.owns(mob)) {
            MobTurn.record(((PathNavigation) (Object) this)::stop);
            ci.cancel();
            return;
        }
        if (this.level instanceof ServerLevel serverLevel
                && NavRecompute.stopCrossContextDeferred(
                        serverLevel, this.mob, (PathNavigation) (Object) this)) {
            ci.cancel();
        }
    }

    /**
     * Monitor-free ({@code SynchronisePlugin} exclusion) recompute check for {@code sendBlockUpdated}
     * callers. Reads are stale-tolerant; a concurrent {@code Path.truncateNodes} racing
     * {@code getEndNode()} returns {@code false} since the owner is already repathing.
     */
    @Override
    public boolean fabrolia$shouldRecomputePathSafe(BlockPos pos) {
        if (this.hasDelayedRecomputation) {
            return false;
        }
        Path currentPath = this.path;
        if (currentPath == null || currentPath.isDone()) {
            return false;
        }
        int nodeCount = currentPath.getNodeCount();
        if (nodeCount == 0) {
            return false;
        }
        Node endNode;
        try {
            endNode = currentPath.getEndNode();
        } catch (IndexOutOfBoundsException raceWithTruncate) {
            return false;
        }
        if (endNode == null) {
            return false;
        }
        int remaining = nodeCount - currentPath.getNextNodeIndex();
        if (remaining <= 0) {
            return false;
        }
        double cx = (endNode.x + this.mob.getX()) * 0.5;
        double cy = (endNode.y + this.mob.getY()) * 0.5;
        double cz = (endNode.z + this.mob.getZ()) * 0.5;
        double dx = pos.getX() + 0.5 - cx;
        if (dx > remaining || dx < -remaining) return false;
        double dy = pos.getY() + 0.5 - cy;
        if (dy > remaining || dy < -remaining) return false;
        double dz = pos.getZ() + 0.5 - cz;
        if (dz > remaining || dz < -remaining) return false;
        return dx * dx + dy * dy + dz * dz < (double) remaining * remaining;
    }
}