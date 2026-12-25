package com.axalotl.fabrolia.neoforge.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** What {@link ContainerTransactionMixin} does, for the equipment of mobs. */
@Mixin(LivingEntity.class)
public abstract class EquipmentTransactionMixin {

    @ModifyVariable(method = "setItemSlot(Lnet/minecraft/world/entity/EquipmentSlot;"
            + "Lnet/minecraft/world/item/ItemStack;Z)V", at = @At("HEAD"), argsOnly = true)
    private ItemStack fabrolia$transferChangesEquipment(ItemStack stack) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((LivingEntity) (Object) this);
        return stack;
    }
}
