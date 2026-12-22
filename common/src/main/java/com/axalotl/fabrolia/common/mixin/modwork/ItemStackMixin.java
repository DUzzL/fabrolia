package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main uses up items in place, see {@link ForeignMainWork}. */
@Mixin(ItemStack.class)
public abstract class ItemStackMixin {

    @ModifyVariable(method = "setCount(I)V", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modChangesCount(int count) {
        if (ForeignMainWork.open()) ForeignMainWork.changesStack((ItemStack) (Object) this);
        return count;
    }
}
