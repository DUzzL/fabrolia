package com.axalotl.fabrolia.common.mixin.utils;

import com.axalotl.fabrolia.common.regions.CrossRegionGuard;
import com.axalotl.fabrolia.common.regions.RegionScheduler;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Verifies deferred cross-region landing placements of falling blocks after owner replay;
 * if the write was lost, pops the block item since vanilla skipped its drop fallback.
 */
@Mixin(FallingBlockEntity.class)
public abstract class FallingBlockTransferMixin {

    @WrapOperation(method = "tick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean fabrolia$sourcePlacement(Level level, BlockPos pos, BlockState state,
                                             Operation<Boolean> original) {
        boolean ok = original.call(level, pos, state);
        if (ok && CrossRegionGuard.LAST_SETBLOCK_DEFERRED.get() && level instanceof ServerLevel sl) {
            var rs = RegionScheduler.forLevel(sl);
            if (rs != null) {
                final BlockPos vpos = pos.immutable();
                final BlockState vstate = state;
                rs.deferCrossRegion(() -> {
                    if (sl.getBlockState(vpos) != vstate) {
                        Block.popResource(sl, vpos, new ItemStack(vstate.getBlock()));
                    }
                }, vpos);
            }
        }
        return ok;
    }
}
