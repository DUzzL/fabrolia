package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.OrderIds;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = EntityTickList.class, priority = 900)
abstract class EntityTickListOrderMixin {
    @Accessor(value = "fabrolia$membershipVersion", remap = false)
    protected abstract long fabrolia$getMembershipVersionForOrder();

    @Inject(method = "fabrolia$putActive", at = @At("RETURN"), remap = false, require = 1, allow = 1)
    private void fabrolia$assignTickOrder(Entity entity, CallbackInfoReturnable<Entity> cir) {
        var order = (OrderIds.EntityAccess) entity;
        Entity previous = cir.getReturnValue();
        // Replacement retains the linked-map entry's position.
        order.fabrolia$entityTickOrder(previous == null ? fabrolia$getMembershipVersionForOrder()
                : ((OrderIds.EntityAccess) previous).fabrolia$entityTickOrder());
    }
}
