package com.axalotl.fabrolia.common.mixin.crowd;

import com.axalotl.fabrolia.common.regions.crowd.CrowdPhase;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(Level.class)
abstract class CrowdLevelEffectsMixin {
    @WrapMethod(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z")
    private boolean fabrolia$setBlock(BlockPos pos, BlockState state, int flags, int limit, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(pos, state, flags, limit))
                : original.call(pos, state, flags, limit);
    }

    @WrapMethod(method = "destroyBlock(Lnet/minecraft/core/BlockPos;ZLnet/minecraft/world/entity/Entity;I)Z")
    private boolean fabrolia$destroyBlock(BlockPos pos, boolean drop, Entity breaker, int limit, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(pos, drop, breaker, limit))
                : original.call(pos, drop, breaker, limit);
    }

    @WrapMethod(method = "removeBlock")
    private boolean fabrolia$removeBlock(BlockPos pos, boolean moving, Operation<Boolean> original) {
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(pos, moving)) : original.call(pos, moving);
    }

    @WrapMethod(method = "getBlockEntity(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/entity/BlockEntity;")
    private BlockEntity fabrolia$lookupBlockEntity(BlockPos pos, Operation<BlockEntity> original) {
        // A lookup may unpack pending NBT or prune an already removed block entity.
        return CrowdPhase.active() && !CrowdPhase.inExclusive()
                ? CrowdPhase.callOnCoordinator(() -> original.call(pos)) : original.call(pos);
    }

    @WrapMethod(method = "setBlockEntity")
    private void fabrolia$setBlockEntity(BlockEntity entity, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(entity));
        else original.call(entity);
    }

    @WrapMethod(method = "removeBlockEntity")
    private void fabrolia$removeBlockEntity(BlockPos pos, Operation<Void> original) {
        if (CrowdPhase.active() && !CrowdPhase.inExclusive()) CrowdPhase.runOnCoordinator(() -> original.call(pos));
        else original.call(pos);
    }
}
