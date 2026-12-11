package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import com.axalotl.fabrolia.common.regions.TickDomains;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = TickDomains.class, remap = false)
abstract class DomainTickOrderMixin {
    @ModifyExpressionValue(method = "shiftAll",
            at = @At(value = "NEW", target = "net/minecraft/world/ticks/ScheduledTick", remap = true))
    private static ScheduledTick<?> fabrolia$copyRebased(ScheduledTick<?> copy, @Local ScheduledTick<?> source) {
        OrderIds.copyScheduleTag(source, copy);
        return copy;
    }
}
