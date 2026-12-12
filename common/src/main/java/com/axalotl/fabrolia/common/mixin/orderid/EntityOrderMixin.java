package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
abstract class EntityOrderMixin implements OrderIds.EntityAccess {
    @Unique private volatile long fabrolia$tickOrder = Long.MAX_VALUE;

    @Override
    public long fabrolia$entityTickOrder() {
        return fabrolia$tickOrder;
    }

    @Override
    public void fabrolia$entityTickOrder(long order) {
        fabrolia$tickOrder = order;
    }

    @Shadow private int id;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$recordOrder(EntityType<?> type, Level level, CallbackInfo ci) {
        if (level instanceof ServerLevel serverLevel) {
            OrderIds.record((Entity) (Object) this, serverLevel, id);
        }
    }
}
