package com.axalotl.fabrolia.common.mixin.world;

import com.axalotl.fabrolia.common.regions.DetectorEpochHolder;
import com.axalotl.fabrolia.common.regions.DetectorOrderClock;
import com.axalotl.fabrolia.common.regions.IslandClock;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DaylightDetectorBlock;
import net.minecraft.world.level.block.entity.DaylightDetectorBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Re-gates daylight detector refreshes on wall-clock 20-tick epoch crossings rather than
 * {@code getGameTime() % 20 == 0} (island L-clock), so detectors across async/rated islands
 * stay phase-coherent for wireless redstone without synchronizing islands. Edge-triggered so
 * slow islands cannot skip a boundary; equivalent to vanilla's modulo in sync mode.
 */
@Mixin(DaylightDetectorBlock.class)
public abstract class DaylightDetectorBlockMixin {

    @WrapOperation(method = "tickEntity",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getGameTime()J"))
    private static long fabrolia$wallEpochGate(Level level, Operation<Long> original,
            Level lvl, BlockPos pos, BlockState state, DaylightDetectorBlockEntity be) {
        if (!(level instanceof ServerLevel sl)) {
            return original.call(level);
        }
        long wall = IslandClock.wallTime(sl);
        long epoch = Math.floorDiv(wall, 20L);
        var holder = (DetectorEpochHolder) be;
        boolean due = DetectorOrderClock.due(
                holder.fabrolia$lastDetectorEpoch(), epoch, Math.floorMod(wall, 20L) == 0);
        holder.fabrolia$setDetectorEpoch(epoch);
        // 0 % 20 == 0 fires updateSignalStrength; 1 % 20 != 0 skips it.
        return due ? 0L : 1L;
    }
}
