package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.OrderIds;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The order window belongs to the publication, not to either worker that runs it. */
@Mixin(targets = "com.axalotl.fabrolia.common.regions.IslandTickUnit$UnitPublication", remap = false)
abstract class IslandUnitOrderMixin {
    @Shadow @Final private IslandRegistry.PIsland island;
    @Shadow private long start;

    @Inject(method = "runHead", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEvents;beginUnitCapture"))
    private void fabrolia$beginUnit(CallbackInfoReturnable<Boolean> cir) {
        OrderIds.beginIslandUnit(island, start);
    }

    @Inject(method = "completePhases", at = @At("HEAD"))
    private void fabrolia$endUnit(CallbackInfoReturnable<Throwable> cir) {
        OrderIds.endIslandBody(island);
    }

    @Inject(method = "runHead", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RaidIslandDispatch;service"))
    private void fabrolia$chunks(CallbackInfoReturnable<Boolean> cir) {
        OrderIds.phase(OrderIds.CHUNKS, false);
    }

    @Inject(method = "runHead", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEvents;runIslandEvents"))
    private void fabrolia$events(CallbackInfoReturnable<Boolean> cir) {
        OrderIds.phase(OrderIds.BLOCK_EVENTS, false);
    }

    @Inject(method = "runHead", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RegionizedServer;dispatchEntityPhase"))
    private void fabrolia$dispatch(CallbackInfoReturnable<Boolean> cir) {
        OrderIds.phase(OrderIds.ENTITIES, true);
    }

    @Inject(method = "runAfterBarrier", at = @At("HEAD"))
    private void fabrolia$join(CallbackInfo ci) {
        OrderIds.phase(OrderIds.ENTITIES, false);
    }

    @Inject(method = "runAfterBarrier", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks;tickIslandCells"))
    private void fabrolia$blockEntities(CallbackInfo ci) {
        OrderIds.phase(OrderIds.BLOCK_ENTITIES, false);
    }

    @Inject(method = "runAfterBarrier", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks;runLate"))
    private void fabrolia$tail(CallbackInfo ci) {
        OrderIds.phase(OrderIds.TAIL, false);
    }
}
