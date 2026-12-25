package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** What {@link ContainerBlockEntityMixin} does, for the containers of one stack, which have another base class. */
@Mixin(value = {DecoratedPotBlockEntity.class, JukeboxBlockEntity.class}, priority = 900)
public abstract class SingleItemContainerMixin extends BlockEntity {

    protected SingleItemContainerMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Inject(method = "getTheItem()Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"))
    private void fabrolia$modLooksAtTheItem(CallbackInfoReturnable<ItemStack> cir) {
        if (ForeignMainWork.open()) ForeignMainWork.readsBlockEntity(this.level, this.worldPosition);
    }

    @ModifyVariable(method = "splitTheItem(I)Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modTakesTheItem(int count) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return count;
    }

    @ModifyVariable(method = "setTheItem(Lnet/minecraft/world/item/ItemStack;)V", at = @At("HEAD"), argsOnly = true)
    private ItemStack fabrolia$modSetsTheItem(ItemStack stack) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return stack;
    }
}
