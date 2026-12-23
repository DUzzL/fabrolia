package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.DistantItems;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerEquipment;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** What a distant player wears or holds, see {@link InventoryMixin}. */
@Mixin(PlayerEquipment.class)
public abstract class PlayerEquipmentMixin {

    @Shadow @Final private Player player;

    @ModifyVariable(method = "get", at = @At("HEAD"), argsOnly = true)
    private EquipmentSlot fabrolia$lookFromAnotherIsland(EquipmentSlot slot) {
        DistantItems.look(this.player);
        return slot;
    }

    @WrapMethod(method = "set")
    private ItemStack fabrolia$setFromAnotherIsland(EquipmentSlot slot, ItemStack stack,
                                                    Operation<ItemStack> original) {
        return DistantItems.changeSlot(this.player, () -> original.call(slot, stack));
    }
}
