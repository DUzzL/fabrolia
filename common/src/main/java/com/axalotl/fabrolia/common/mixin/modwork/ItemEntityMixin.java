package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main works on an item on the ground, see {@link ForeignMainWork}. */
@Mixin(ItemEntity.class)
public abstract class ItemEntityMixin {

    @ModifyReturnValue(method = "getItem()Lnet/minecraft/world/item/ItemStack;", at = @At("RETURN"))
    private ItemStack fabrolia$modLooksAtItem(ItemStack stack) {
        return ForeignMainWork.open() ? ForeignMainWork.readsItem((ItemEntity) (Object) this, stack) : stack;
    }

    @ModifyVariable(method = "setItem(Lnet/minecraft/world/item/ItemStack;)V", at = @At("HEAD"), argsOnly = true)
    private ItemStack fabrolia$modChangesItem(ItemStack stack) {
        if (ForeignMainWork.open()) ForeignMainWork.changes((ItemEntity) (Object) this);
        return stack;
    }
}
