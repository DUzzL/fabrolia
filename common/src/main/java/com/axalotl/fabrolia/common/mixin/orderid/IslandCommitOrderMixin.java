package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.OrderIds;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "com.axalotl.fabrolia.common.regions.IslandTickUnit$CompletionPlan", remap = false)
abstract class IslandCommitOrderMixin {
    @Shadow @Final private IslandRegistry.PIsland island;

    @Inject(method = "commit", at = @At("RETURN"))
    private void fabrolia$publishOrderCompletion(CallbackInfo ci) {
        OrderIds.completeIslandUnit(island);
    }
}
