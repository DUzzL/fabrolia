package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Code of other mods on Main changes a player's inventory, see {@link ForeignMainWork}. */
@Mixin(Inventory.class)
public abstract class InventoryMixin {

    @Shadow @Final public Player player;

    @Inject(method = {
            "setItem(ILnet/minecraft/world/item/ItemStack;)V", "removeItem(Lnet/minecraft/world/item/ItemStack;)V",
            "addAndPickItem(Lnet/minecraft/world/item/ItemStack;)V", "pickSlot(I)V", "clearContent()V", "dropAll()V"},
            at = @At("HEAD"), require = 6)
    private void fabrolia$modChangesItems(CallbackInfo ci) {
        if (ForeignMainWork.open()) ForeignMainWork.changes(this.player);
    }

    @Inject(method = {
            "add(ILnet/minecraft/world/item/ItemStack;)Z", "removeItem(II)Lnet/minecraft/world/item/ItemStack;",
            "removeItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;",
            "setSelectedItem(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;",
            "clearOrCountMatchingItems(Ljava/util/function/Predicate;ZILnet/minecraft/world/Container;)I"},
            at = @At("HEAD"), require = 5)
    private void fabrolia$modMovesItems(CallbackInfoReturnable<?> cir) {
        if (ForeignMainWork.open()) ForeignMainWork.changes(this.player);
    }
}
