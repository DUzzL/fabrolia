package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.DistantItems;
import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.NonNullList;
import net.minecraft.util.Prediction;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;

/**
 * A mod in one island's tick changes the items of a player whom another island ticks: a reward for everybody
 * online, a shop, a machine that fills the inventory of its owner. Both threads would read the count of a stack and
 * write it back, and one of the two changes would be lost. See {@link DistantItems}.
 */
@Mixin(Inventory.class)
public abstract class InventoryMixin {

    @Shadow @Final public Player player;

    /** Every method that shows the content; the others read it through one of them. */
    @ModifyExpressionValue(method = {"getItem", "getSelectedItem", "getNonEquipmentItems", "getFreeSlot", "isEmpty",
            "getSuitableHotbarSlot", "findSlotMatchingItem", "findSlotMatchingCraftingIngredient"},
            at = @At(value = "FIELD", opcode = Opcodes.GETFIELD, ordinal = 0,
                    target = "Lnet/minecraft/world/entity/player/Inventory;items:Lnet/minecraft/core/NonNullList;"),
            require = 8, allow = 8)
    private NonNullList<ItemStack> fabrolia$lookFromAnotherIsland(NonNullList<ItemStack> items) {
        // A task may retain the inventory and never call Player.getInventory again.
        if (ForeignMainWork.open()) ForeignMainWork.readsItems(this.player);
        DistantItems.look(this.player);
        return items;
    }

    @WrapMethod(method = "setItem(ILnet/minecraft/world/item/ItemStack;)V")
    private void fabrolia$setFromAnotherIsland(int slot, ItemStack stack, Operation<Void> original) {
        DistantItems.changeSlot(this.player, () -> original.call(slot, stack));
    }

    @WrapMethod(method = "setSelectedItem(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$setSelectedFromAnotherIsland(ItemStack stack, Operation<ItemStack> original) {
        return DistantItems.changeSlot(this.player, () -> original.call(stack));
    }

    @WrapMethod(method = "removeItem(II)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$takeFromAnotherIsland(int slot, int count, Operation<ItemStack> original) {
        return DistantItems.changeSlot(this.player, () -> original.call(slot, count));
    }

    @WrapMethod(method = "removeItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$takeAllFromAnotherIsland(int slot, Operation<ItemStack> original) {
        return DistantItems.changeSlot(this.player, () -> original.call(slot));
    }

    @WrapMethod(method = "add(ILnet/minecraft/world/item/ItemStack;)Z")
    private boolean fabrolia$addFromAnotherIsland(int slot, ItemStack stack, Operation<Boolean> original) {
        return DistantItems.change(this.player, () -> original.call(slot, stack));
    }

    @WrapMethod(method = "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;Z"
            + "Lnet/minecraft/util/Prediction;)V")
    private void fabrolia$placeFromAnotherIsland(ItemStack stack, boolean sendSlot, Prediction prediction,
                                                 Operation<Void> original) {
        DistantItems.change(this.player, () -> original.call(stack, sendSlot, prediction));
    }

    @WrapMethod(method = {"removeItem(Lnet/minecraft/world/item/ItemStack;)V",
            "addAndPickItem(Lnet/minecraft/world/item/ItemStack;)V"}, require = 2)
    private void fabrolia$changeStackFromAnotherIsland(ItemStack stack, Operation<Void> original) {
        DistantItems.change(this.player, () -> original.call(stack));
    }

    @WrapMethod(method = "pickSlot(I)V")
    private void fabrolia$pickFromAnotherIsland(int slot, Operation<Void> original) {
        DistantItems.change(this.player, () -> original.call(slot));
    }

    @WrapMethod(method = {"clearContent()V", "dropAll()V"}, require = 2)
    private void fabrolia$emptyFromAnotherIsland(Operation<Void> original) {
        DistantItems.change(this.player, () -> original.call());
    }

    @WrapMethod(method = "clearOrCountMatchingItems(Ljava/util/function/Predicate;ZI"
            + "Lnet/minecraft/world/Container;)I")
    private int fabrolia$clearFromAnotherIsland(Predicate<ItemStack> predicate, boolean countingOnly,
                                                int amountToRemove, Container craftSlots,
                                                Operation<Integer> original) {
        return DistantItems.change(this.player,
                () -> original.call(predicate, countingOnly, amountToRemove, craftSlots));
    }
}
