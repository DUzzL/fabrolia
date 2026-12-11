package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.ticks.ScheduledTick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelAccessor.class)
public interface LevelAccessorOrderMixin {
    @ModifyReturnValue(method = {
            "createTick(Lnet/minecraft/core/BlockPos;Ljava/lang/Object;ILnet/minecraft/world/ticks/TickPriority;)Lnet/minecraft/world/ticks/ScheduledTick;",
            "createTick(Lnet/minecraft/core/BlockPos;Ljava/lang/Object;I)Lnet/minecraft/world/ticks/ScheduledTick;"
    }, at = @At("RETURN"), require = 2, allow = 2)
    private <T> ScheduledTick<T> fabrolia$attachOrderTag(ScheduledTick<T> tick) {
        if ((Object) this instanceof ServerLevel level) {
            OrderIds.tagScheduled(level, tick);
        }
        return tick;
    }
}
