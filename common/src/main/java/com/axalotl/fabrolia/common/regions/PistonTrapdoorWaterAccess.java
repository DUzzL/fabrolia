package com.axalotl.fabrolia.common.regions;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Per-level bookkeeping for the optional piston-water timing correction. */
public interface PistonTrapdoorWaterAccess {
    void fabrolia$markRestoredTrapdoor(BlockPos pos, BlockState state, long tick, int normalDelay);
}
