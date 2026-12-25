package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandTickUnit;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Preserves deadline phase when write landing holds or pulls a unit, or follows {@code MainClock}'s
 * tick grid when the Main clock is active.
 */
@Mixin(value = IslandTickUnit.class, remap = false)
abstract class IslandUnitLandingMixin {
    @ModifyVariable(method = "prepareCompletion", name = "next", require = 1, allow = 1, at = @At(value = "NEW",
            target = "com/axalotl/fabrolia/common/regions/IslandTickUnit$CompletionPlan"))
    private static long fabrolia$keepLandingPhase(long next, @Local(argsOnly = true) IslandRegistry.PIsland island,
            @Local(name = "end") long end, @Local(name = "tickNanos") long tickNanos,
            @Local(name = "chain") boolean chain, @Local(name = "nextLogicalTick") long nextLogicalTick) {
        return OrderIds.completionDeadline(island, nextLogicalTick, next, end, tickNanos, chain);
    }
}
