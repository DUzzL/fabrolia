package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.CrossRegionGuard;
import com.axalotl.fabrolia.common.regions.RegionizedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.redstone.NeighborUpdater;
import net.minecraft.world.level.redstone.Orientation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Defers cross-region neighbor-update dispatches to main (replayed after the phase barrier)
 * so worker cascades never read or write across into a concurrent region. Replay re-reads
 * the live block state instead of using the captured {@code state}. See {@link CrossRegionGuard}.
 */
@Mixin(NeighborUpdater.class)
public interface NeighborUpdaterMixin {

    @Inject(method = "executeUpdate", at = @At("HEAD"), cancellable = true)
    private static void fabrolia$deferCrossRegion(Level level, BlockState state, BlockPos pos,
                                                  Block neighborBlock, Orientation orientation,
                                                  boolean movedByPiston, CallbackInfo ci) {
        RegionizedServer rs = CrossRegionGuard.crossRegionTargetOrNull(level, pos);
        if (rs == null) {
            return;
        }
        BlockPos target = pos.immutable();
        rs.deferCrossRegion(() -> NeighborUpdater.executeUpdate(
                level, level.getBlockState(target), target, neighborBlock, orientation, movedByPiston), target);
        ci.cancel();
    }
}
