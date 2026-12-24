package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.InsideBlockEffectApplier;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Entity.class)
abstract class CrowdEntityEffectsMixin {
    @WrapMethod(method = "move")
    private void fabrolia$moveWithinPlan(MoverType type, Vec3 motion, Operation<Void> original) {
        Entity entity = (Entity) (Object) this;
        if (CrowdPhase.movementInvalidatesPlan(entity, type, motion)) {
            CrowdPhase.runInvalidatingContactPlan(() -> original.call(type, motion));
        } else if (CrowdPhase.movementNeedsStop(entity) && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(type, motion));
        } else {
            original.call(type, motion);
        }
    }

    @WrapOperation(method = "move", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;collide(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 fabrolia$collideWithinPlan(Entity entity, Vec3 adjustedMotion, Operation<Vec3> original,
                                            MoverType type) {
        // Vanilla can change the delta before its live entity-collision query.
        if (CrowdPhase.movementInvalidatesPlan(entity, type, adjustedMotion)) {
            return CrowdPhase.callInvalidatingContactPlan(() -> original.call(entity, adjustedMotion));
        }
        return original.call(entity, adjustedMotion);
    }

    @WrapMethod(method = {"setPosRaw", "setPos(DDD)V"})
    private void fabrolia$publishSectionMove(double x, double y, double z, Operation<Void> original) {
        Entity entity = (Entity) (Object) this;
        if (CrowdPhase.positionInvalidatesPlan(entity, x, z)) {
            // Also catch adjusted or accumulated motion, and escapes inside another exclusive.
            Vec3 before = CrowdPhase.isTicking(entity) ? entity.position() : null;
            CrowdPhase.runInvalidatingContactPlan(() -> fabrolia$commitPosition(entity, before, x, y, z, original));
        } else if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && (!CrowdPhase.isTicking(entity) || fabrolia$section(x) != fabrolia$section(entity.getX())
                    || fabrolia$section(y) != fabrolia$section(entity.getY())
                    || fabrolia$section(z) != fabrolia$section(entity.getZ()))) {
            // Position and section membership must move together, before any storage or tracking lock.
            Vec3 before = CrowdPhase.isTicking(entity) ? entity.position() : null;
            CrowdPhase.runOnCoordinator(() -> fabrolia$commitPosition(entity, before, x, y, z, original));
        } else {
            original.call(x, y, z);
        }
    }

    @Unique
    private static void fabrolia$commitPosition(Entity entity, Vec3 before, double x, double y, double z,
                                                Operation<Void> original) {
        // A different coordinator callback may have teleported this body while it parked.
        // Only snapshot the current body's position; foreign state belongs to the stop.
        if (before == null || entity.position() == before && !entity.isRemoved()) original.call(x, y, z);
    }

    @Unique
    private static int fabrolia$section(double coordinate) {
        return SectionPos.blockToSectionCoord(Mth.floor(coordinate));
    }

    @WrapMethod(method = "push(Lnet/minecraft/world/entity/Entity;)V")
    private void fabrolia$pushOrderedPair(Entity other, Operation<Void> original) {
        Entity entity = (Entity) (Object) this;
        // LivingEntity.doPush invokes the target's push(self), not the reverse.
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()
                && !CrowdPhase.pushIsOrdered(entity, other) && !CrowdPhase.pushIsOrdered(other, entity)) {
            CrowdPhase.runOnCoordinator(() -> fabrolia$applyPush(entity, other, original));
        } else {
            fabrolia$applyPush(entity, other, original);
        }
    }

    @Unique
    private static void fabrolia$applyPush(Entity entity, Entity other, Operation<Void> original) {
        if (CrowdPhase.VERIFY && CrowdPhase.active()) {
            CrowdPhase.writeVelocity(entity, () -> CrowdPhase.writeVelocity(other, () -> original.call(other)));
        } else {
            original.call(other);
        }
    }

    @WrapMethod(method = "setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V")
    private void fabrolia$verifyVelocityWriter(Vec3 motion, Operation<Void> original) {
        if (CrowdPhase.VERIFY && CrowdPhase.active()) {
            CrowdPhase.writeVelocity((Entity) (Object) this, () -> original.call(motion));
        } else {
            original.call(motion);
        }
    }

    @WrapOperation(method = "setPosRaw", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/waypoints/ServerWaypointManager;updateWaypoint(Lnet/minecraft/world/waypoints/WaypointTransmitter;)V"))
    private void fabrolia$publishWaypoint(ServerWaypointManager manager, WaypointTransmitter waypoint,
                                         Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(manager, waypoint));
        } else {
            original.call(manager, waypoint);
        }
    }

    @WrapMethod(method = "teleport(Lnet/minecraft/world/level/portal/TeleportTransition;)Lnet/minecraft/world/entity/Entity;")
    private Entity fabrolia$teleport(TeleportTransition transition, Operation<Entity> original) {
        // The transition can reindex, replace or move multiple entities before its final callback.
        return CrowdPhase.active()
                ? CrowdPhase.callInvalidatingContactPlan(() -> original.call(transition)) : original.call(transition);
    }

    @WrapMethod(method = "teleportTo(DDD)V")
    private void fabrolia$teleportWithPassengers(double x, double y, double z, Operation<Void> original) {
        if (CrowdPhase.active()) {
            CrowdPhase.runInvalidatingContactPlan(() -> original.call(x, y, z));
        } else {
            original.call(x, y, z);
        }
    }

    @WrapOperation(method = "applyEffectsFromBlocks(Ljava/util/List;Z)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/Block;stepOn(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/entity/Entity;)V"))
    private void fabrolia$stepOn(Block block, Level level, BlockPos pos, BlockState state,
                                Entity entity, Operation<Void> original) {
        if (CrowdPhase.needsStepStop(block)) {
            CrowdPhase.runOnCoordinator(() -> original.call(block, level, pos, state, entity));
        } else {
            original.call(block, level, pos, state, entity);
        }
    }

    @WrapOperation(method = "checkFallDamage", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/Block;fallOn(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;D)V"))
    private void fabrolia$fallOn(Block block, Level level, BlockState state, BlockPos pos, Entity entity,
                                double distance, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            CrowdPhase.runOnCoordinator(() -> original.call(block, level, state, pos, entity, distance));
        } else {
            original.call(block, level, state, pos, entity, distance);
        }
    }

    @WrapOperation(method = "lambda$checkInsideBlocks$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/block/state/BlockState;entityInside(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/InsideBlockEffectApplier;Z)V"))
    private void fabrolia$insideBlock(BlockState state, Level level, BlockPos pos, Entity entity,
                                     InsideBlockEffectApplier effects, boolean intersects, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive() && state.getBlock().getClass() != Block.class) {
            CrowdPhase.runOnCoordinator(() -> original.call(state, level, pos, entity, effects, intersects));
        } else {
            original.call(state, level, pos, entity, effects, intersects);
        }
    }

    @WrapOperation(method = "lambda$checkInsideBlocks$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/material/FluidState;entityInside(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/InsideBlockEffectApplier;)V"))
    private void fabrolia$insideFluid(FluidState state, Level level, BlockPos pos, Entity entity,
                                     InsideBlockEffectApplier effects, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) {
            Fluid fluid = state.getType();
            if (fluid != Fluids.EMPTY && fluid != Fluids.WATER && fluid != Fluids.LAVA) {
                CrowdPhase.runOnCoordinator(() -> original.call(state, level, pos, entity, effects));
                return;
            }
        }
        original.call(state, level, pos, entity, effects);
    }
}
