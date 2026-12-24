package com.axalotl.fabrolia.common.mixin.entity.movement;

import com.axalotl.fabrolia.common.parallelised.utils.FabroliaSafeNavigation;
import com.axalotl.fabrolia.common.regions.NavRecompute;
import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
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

    @Shadow
    protected double speedModifier;

    @Shadow
    protected abstract double getGroundY(Vec3 target);

    @Unique
    private Vec3 fabrolia$pendingWaypoint;

    /**
     * Keep the navigation state transition under its original monitor. The final
     * floor probe can enter a crowd stop to promote a block entity, so finish
     * the move-control command after releasing the monitor.
     */
    @WrapMethod(method = "tick()V")
    private void fabrolia$tickNavigation(Operation<Void> original) {
        Vec3 waypoint;
        double speed;
        synchronized (this) {
            try {
                original.call();
                waypoint = this.fabrolia$pendingWaypoint;
                if (waypoint == null) return;
                speed = this.speedModifier;
            } finally {
                this.fabrolia$pendingWaypoint = null;
            }
        }
        this.mob.getMoveControl().setWantedPosition(waypoint.x, this.getGroundY(waypoint), waypoint.z, speed);
    }

    // Both loaders store the final getNextEntityPos result in the first Vec3 local.
    // NeoForge also retains the earlier airborne-path comparison in a second slot.
    @Inject(method = "tick()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Mob;getMoveControl()Lnet/minecraft/world/entity/ai/control/MoveControl;"),
            cancellable = true, require = 1, allow = 1)
    private void fabrolia$captureWaypoint(CallbackInfo ci, @Local(ordinal = 0) Vec3 waypoint) {
        if (CrowdPhase.active()) {
            this.fabrolia$pendingWaypoint = waypoint;
            ci.cancel();
        }
    }

    @Override
    public net.minecraft.world.entity.Mob fabrolia$navMob() {
        return this.mob;
    }

    /**
     * Task #40: owner-routed {@code stop()}. The method is EXEMPTED from the
     * blanket monitor (SynchronisePlugin — both "stop" and this handler's
     * mangled name), so this guard runs WITHOUT entering the nav monitor; a
     * cross-context caller (TeleportCommand / PiglinAi.stopWalking /
     * randomTeleport — all reach here from MAIN) is deferred to the owner's
     * island lane instead of blocking on a monitor the owner worker may hold
     * across an unbounded ChunkBridgeWait (the task-#32 cycle) or racing the
     * owner's synchronized tick with an unguarded {@code path = null}. Owner
     * context falls through to the vanilla body.
     */
    @WrapMethod(method = "stop")
    private void fabrolia$routedStop(Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.isTicking(this.mob) && !CrowdPhase.inExclusive()) {
            CrowdPhase.exclusive(() -> fabrolia$stopEntered(this.level, this.mob, (PathNavigation) (Object) this, original));
        } else {
            fabrolia$stopEntered(this.level, this.mob, (PathNavigation) (Object) this, original);
        }
    }

    @Unique
    private static void fabrolia$stopEntered(Level level, Mob mob, PathNavigation nav, Operation<Void> original) {
        if (!(level instanceof ServerLevel serverLevel)
                || !NavRecompute.stopCrossContextDeferred(serverLevel, mob, nav)) {
            original.call();
        }
    }

    /**
     * MONITOR-FREE by contract (SynchronisePlugin exclusion, task #32): callers
     * are the sendBlockUpdated nav scan on main and on region workers — they
     * must never block on the nav monitor the owner can hold while reading a
     * chunk. All reads are snapshot-local and stale-tolerant;
     * the one racy structural mutation the owner can make in place is
     * {@code Path.truncateNodes} (trimPath), which can shrink {@code nodes}
     * between our size read and {@code getEndNode()}'s get — caught below and
     * answered {@code false} (the owner is mid-repath already; a request
     * would be redundant, matching vanilla's delayed-recompute tolerance).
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