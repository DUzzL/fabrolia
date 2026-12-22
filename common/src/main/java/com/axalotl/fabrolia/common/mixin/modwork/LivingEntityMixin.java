package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main works on equipment and health, see {@link ForeignMainWork}. */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {

    @ModifyVariable(method = "getItemBySlot(Lnet/minecraft/world/entity/EquipmentSlot;)"
            + "Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true)
    private EquipmentSlot fabrolia$modLooksAtEquipment(EquipmentSlot slot) {
        if (ForeignMainWork.open()) ForeignMainWork.readsItems((LivingEntity) (Object) this);
        return slot;
    }

    @ModifyVariable(method = "setItemSlot(Lnet/minecraft/world/entity/EquipmentSlot;"
            + "Lnet/minecraft/world/item/ItemStack;)V", at = @At("HEAD"), argsOnly = true)
    private ItemStack fabrolia$modChangesEquipment(ItemStack stack) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((LivingEntity) (Object) this);
        return stack;
    }

    @ModifyVariable(method = "setHealth(F)V", at = @At("HEAD"), argsOnly = true)
    private float fabrolia$modChangesHealth(float health) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((LivingEntity) (Object) this);
        return health;
    }
}
