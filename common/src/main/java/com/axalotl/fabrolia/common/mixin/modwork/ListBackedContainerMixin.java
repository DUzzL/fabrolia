package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ListBackedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** What {@link ContainerBlockEntityMixin} does before a change, for the shelves, which take their methods from here. */
@Mixin(value = ListBackedContainer.class, priority = 900)
public interface ListBackedContainerMixin {

    @ModifyVariable(method = {
            "removeItem(II)Lnet/minecraft/world/item/ItemStack;",
            "removeItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;",
            "setItemNoUpdate(ILnet/minecraft/world/item/ItemStack;)V"},
            at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 3)
    private int fabrolia$modChangesShelf(int slot) {
        if (ForeignMainWork.open()) this.fabrolia$changesShelf();
        return slot;
    }

    @Inject(method = "clearContent()V", at = @At("HEAD"))
    private void fabrolia$modClearsShelf(CallbackInfo ci) {
        if (ForeignMainWork.open()) this.fabrolia$changesShelf();
    }

    @Unique
    private void fabrolia$changesShelf() {
        if (this instanceof BlockEntity shelf) ForeignMainWork.changesBlockEntity(shelf.getLevel(), shelf.getBlockPos());
    }
}
