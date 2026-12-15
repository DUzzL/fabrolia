package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandBlockEvents;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockEventData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = IslandBlockEvents.class, remap = false)
abstract class IslandBlockEventOrderMixin {
    @Inject(method = "enqueue", at = @At("HEAD"))
    private static void fabrolia$stampQueuedEvent(ServerLevel level, BlockEventData event,
                                                 CallbackInfoReturnable<Boolean> result) {
        OrderIds.stampBlockEvent(level, event);
    }

    @WrapOperation(method = "runIslandEventsEntered", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;doBlockEvent(Lnet/minecraft/world/level/BlockEventData;)Z"))
    private static boolean fabrolia$withEvent(ServerLevel level, BlockEventData event, Operation<Boolean> original) {
        BlockEventData previous = OrderIds.enterBlockEvent(event);
        try {
            return original.call(level, event);
        } finally {
            OrderIds.leaveBlockEvent(previous);
        }
    }
}
