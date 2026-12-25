package com.axalotl.fabrolia.common.parallelised.utils;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;

public interface FabroliaSafeNavigation {
    boolean fabrolia$shouldRecomputePathSafe(BlockPos pos);

    default Mob fabrolia$navMob() {
        return null;
    }
}