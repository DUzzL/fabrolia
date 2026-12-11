package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandScheduledTicks;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import java.util.function.BiConsumer;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = IslandScheduledTicks.class, remap = false)
abstract class IslandScheduledOrderMixin {
    @Inject(method = "runIslandScheduled", at = @At("HEAD"))
    private static void fabrolia$blocks(CallbackInfoReturnable<Boolean> ci) {
        OrderIds.phase(OrderIds.BLOCK_TICKS, false);
    }

    @Inject(method = "runIslandScheduled", at = @At(value = "INVOKE",
            target = "Lcom/axalotl/fabrolia/common/regions/IslandScheduledTicks;runVanillaIslandLane"))
    private static void fabrolia$fluids(CallbackInfoReturnable<Boolean> ci) {
        OrderIds.phase(OrderIds.FLUID_TICKS, false);
    }

    @WrapOperation(method = "lambda$runOneCollectedTick$0",
            at = @At(value = "INVOKE", target = "Ljava/util/function/BiConsumer;accept(Ljava/lang/Object;Ljava/lang/Object;)V"))
    private static void fabrolia$runTaggedTick(BiConsumer<?, ?> receiver, Object pos, Object type,
            Operation<Void> original, @Local ScheduledTick<?> tick) {
        ScheduledTick<?> previous = OrderIds.enterScheduled(tick);
        try {
            original.call(receiver, pos, type);
        } finally {
            OrderIds.leaveScheduled(previous);
        }
    }

    @ModifyExpressionValue(method = "copyToCallerClock",
            at = @At(value = "NEW", target = "net/minecraft/world/ticks/ScheduledTick", remap = true))
    private static ScheduledTick<?> fabrolia$copyClock(ScheduledTick<?> copy,
            @Local(argsOnly = true) ScheduledTick<?> source) {
        OrderIds.copyScheduleTag(source, copy);
        return copy;
    }

    @ModifyExpressionValue(method = "copyCollectedAreaFrom",
            at = @At(value = "NEW", target = "net/minecraft/world/ticks/ScheduledTick", remap = true))
    private static ScheduledTick<?> fabrolia$copyArea(ScheduledTick<?> copy, @Local ScheduledTick<?> source) {
        OrderIds.copyScheduleTag(source, copy);
        return copy;
    }
}
