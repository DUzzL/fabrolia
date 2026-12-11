package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandTickUnit;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Write landing (feature off: not applied, {@code IslandTickUnit} runs as compiled). A unit the
 * landing gate held or pulled keeps its deadline phase: its next deadline is one period after its
 * own deadline (whole periods later when it completed that far behind), not its start or end.
 * Changes the final deadline of {@code prepareCompletion}, before the plan. FIX11 c3: with the Main
 * clock ({@code MainClock}) the deadline is Main's due time of the next tick instead.
 */
@Mixin(value = IslandTickUnit.class, remap = false)
abstract class IslandUnitLandingMixin {
    @ModifyVariable(method = "prepareCompletion", name = "next", require = 1, allow = 1, at = @At(value = "NEW",
            target = "com/axalotl/fabrolia/common/regions/IslandTickUnit$CompletionPlan"))
    private static long fabrolia$keepLandingPhase(long next, @Local(argsOnly = true) IslandRegistry.PIsland island,
            @Local(name = "end") long end, @Local(name = "tickNanos") long tickNanos,
            @Local(name = "chain") boolean chain, @Local(name = "nextLogicalTick") long nextLogicalTick) {
        // FIX11 c3 (A): with the Main clock the deadline follows Main's tick grid.
        return OrderIds.completionDeadline(island, nextLogicalTick, next, end, tickNanos, chain);
    }
}
