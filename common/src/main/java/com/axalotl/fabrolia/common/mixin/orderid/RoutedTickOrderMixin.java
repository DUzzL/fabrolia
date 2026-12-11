package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.IslandCommands;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = IslandCommands.class, remap = false)
abstract class RoutedTickOrderMixin {
    @ModifyExpressionValue(method = "rebaseScheduledTick",
            at = @At(value = "NEW", target = "net/minecraft/world/ticks/ScheduledTick", remap = true))
    private static ScheduledTick<?> fabrolia$copyRouted(ScheduledTick<?> copy,
            @Local(argsOnly = true) ScheduledTick<?> source) {
        OrderIds.copyScheduleTag(source, copy);
        return copy;
    }
}
