package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandRegistry;
import com.axalotl.fabrolia.common.regions.IslandTickUnit;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.sugar.Local;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = IslandTickUnit.class, remap = false)
abstract class IslandUnitOrderMixin {
    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEvents;beginUnitCapture"))
    private static void fabrolia$beginUnit(CallbackInfo ci,
            @Local(argsOnly = true) IslandRegistry.PIsland island, @Local(name = "start") long startNanos) {
        OrderIds.beginIslandUnit(island, startNanos);
    }

    @Inject(method = "runCoordinated", at = {
            @At(value = "FIELD", opcode = Opcodes.PUTFIELD, ordinal = 1,
                    target = "Lcom/axalotl/fabrolia/common/regions/RegionWorkerThread;currentDomain:Lcom/axalotl/fabrolia/common/regions/EpochDomain;"),
            @At(value = "FIELD", opcode = Opcodes.PUTFIELD, ordinal = 2,
                    target = "Lcom/axalotl/fabrolia/common/regions/RegionWorkerThread;currentDomain:Lcom/axalotl/fabrolia/common/regions/EpochDomain;")
    }, require = 2, allow = 2)
    private static void fabrolia$endUnit(CallbackInfo ci, @Local(argsOnly = true) IslandRegistry.PIsland island) {
        OrderIds.endIslandBody(island);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RaidIslandDispatch;service"))
    private static void fabrolia$chunks(CallbackInfo ci) {
        OrderIds.phase(OrderIds.CHUNKS, false);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEvents;runIslandEvents"))
    private static void fabrolia$events(CallbackInfo ci) {
        OrderIds.phase(OrderIds.BLOCK_EVENTS, false);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/RegionizedServer;dispatchEntityPhase"))
    private static void fabrolia$dispatch(CallbackInfo ci) {
        OrderIds.phase(OrderIds.ENTITIES, true);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandTickUnit;awaitEntityBarrier", shift = At.Shift.AFTER))
    private static void fabrolia$join(CallbackInfo ci) {
        OrderIds.phase(OrderIds.ENTITIES, false);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandBlockEntityTicks;tickIslandCells"))
    private static void fabrolia$blockEntities(CallbackInfo ci) {
        OrderIds.phase(OrderIds.BLOCK_ENTITIES, false);
    }

    @Inject(method = "runCoordinated", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/AsyncIslandPlayerTicks;runLate"))
    private static void fabrolia$tail(CallbackInfo ci) {
        OrderIds.phase(OrderIds.TAIL, false);
    }
}
