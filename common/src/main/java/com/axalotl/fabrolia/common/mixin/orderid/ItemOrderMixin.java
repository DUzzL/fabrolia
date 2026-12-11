package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.ItemOrderPhase;
import com.axalotl.fabrolia.common.regions.OrderIds;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemEntity.class)
abstract class ItemOrderMixin implements OrderIds.ItemAccess {
    @Unique private ItemOrderPhase fabrolia$itemOrder;

    @Override
    public void fabrolia$setItemOrder(ItemOrderPhase receipt) {
        fabrolia$itemOrder = receipt;
    }

    // At least, not exactly: a whole item tick can be skipped (SyncItemPickup), and the
    // receipt runs the expiry once.
    @Inject(method = "tick", at = @At("HEAD"))
    private void fabrolia$expireItemOrder(CallbackInfo ci) {
        if (fabrolia$itemOrder != null && ((ItemEntity) (Object) this).tickCount >= ItemOrderPhase.EXPIRY_TICK) {
            OrderIds.expireItemOrder((ItemEntity) (Object) this, fabrolia$itemOrder);
        }
    }

    @ModifyExpressionValue(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/item/ItemEntity;getId()I"),
            require = 1, allow = 1)
    private int fabrolia$movementOrderId(int realId) {
        if (fabrolia$itemOrder == null) return realId;
        return OrderIds.movementOrderId((ItemEntity) (Object) this, fabrolia$itemOrder, realId);
    }
}
