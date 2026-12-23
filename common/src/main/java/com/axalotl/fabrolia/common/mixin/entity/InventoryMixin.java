package com.axalotl.fabrolia.common.mixin.entity;

import com.axalotl.fabrolia.common.regions.ForeignEntityEffects;
import com.axalotl.fabrolia.common.regions.IslandMainCall;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.util.Prediction;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A mod in one island's tick changes the items of a player whom another island ticks: a reward for everybody
 * online, a shop, a shared chest. Both threads would read the count of a stack and write it back, and one of the
 * two changes would be lost. Main makes the change ({@link ForeignEntityEffects}).
 */
@Mixin(Inventory.class)
public abstract class InventoryMixin {

    @Shadow @Final public Player player;

    @Unique
    private <T> T fabrolia$change(Supplier<T> change) {
        return ForeignEntityEffects.isForeign(this.player)
                ? IslandMainCall.callNow("a change of a distant player's items", change) : change.get();
    }

    @WrapMethod(method = "add(ILnet/minecraft/world/item/ItemStack;)Z")
    private boolean fabrolia$addFromAnotherIsland(int slot, ItemStack stack, Operation<Boolean> original) {
        return fabrolia$change(() -> original.call(slot, stack));
    }

    @WrapMethod(method = "placeItemBackInInventory(Lnet/minecraft/world/item/ItemStack;Z"
            + "Lnet/minecraft/util/Prediction;)V")
    private void fabrolia$placeFromAnotherIsland(ItemStack stack, boolean sendSlot, Prediction prediction,
                                                 Operation<Void> original) {
        fabrolia$change(() -> original.call(stack, sendSlot, prediction));
    }

    @WrapMethod(method = "setItem(ILnet/minecraft/world/item/ItemStack;)V")
    private void fabrolia$setFromAnotherIsland(int slot, ItemStack stack, Operation<Void> original) {
        fabrolia$change(() -> original.call(slot, stack));
    }

    @WrapMethod(method = "setSelectedItem(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$setSelectedFromAnotherIsland(ItemStack stack, Operation<ItemStack> original) {
        return fabrolia$change(() -> original.call(stack));
    }

    @WrapMethod(method = {"removeItem(Lnet/minecraft/world/item/ItemStack;)V",
            "addAndPickItem(Lnet/minecraft/world/item/ItemStack;)V"}, require = 2)
    private void fabrolia$changeStackFromAnotherIsland(ItemStack stack, Operation<Void> original) {
        fabrolia$change(() -> original.call(stack));
    }

    @WrapMethod(method = "removeItem(II)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$takeFromAnotherIsland(int slot, int count, Operation<ItemStack> original) {
        return fabrolia$change(() -> original.call(slot, count));
    }

    @WrapMethod(method = "removeItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;")
    private ItemStack fabrolia$takeAllFromAnotherIsland(int slot, Operation<ItemStack> original) {
        return fabrolia$change(() -> original.call(slot));
    }

    @WrapMethod(method = "pickSlot(I)V")
    private void fabrolia$pickFromAnotherIsland(int slot, Operation<Void> original) {
        fabrolia$change(() -> original.call(slot));
    }

    @WrapMethod(method = {"clearContent()V", "dropAll()V"}, require = 2)
    private void fabrolia$emptyFromAnotherIsland(Operation<Void> original) {
        fabrolia$change(() -> original.call());
    }

    @WrapMethod(method = "clearOrCountMatchingItems(Ljava/util/function/Predicate;ZI"
            + "Lnet/minecraft/world/Container;)I")
    private int fabrolia$clearFromAnotherIsland(Predicate<ItemStack> predicate, boolean countingOnly,
                                                int amountToRemove, Container craftSlots,
                                                Operation<Integer> original) {
        return fabrolia$change(() -> original.call(predicate, countingOnly, amountToRemove, craftSlots));
    }
}
