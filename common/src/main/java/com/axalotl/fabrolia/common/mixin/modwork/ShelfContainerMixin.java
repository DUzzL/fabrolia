package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * What {@link ContainerBlockEntityMixin} does when a mod looks into a chest, for both kinds of shelf: all their
 * methods start with the list. For what changes it see {@link ListBackedContainerMixin}.
 */
@Mixin({ChiseledBookShelfBlockEntity.class, ShelfBlockEntity.class})
public abstract class ShelfContainerMixin extends BlockEntity {

    protected ShelfContainerMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Inject(method = "getItems()Lnet/minecraft/core/NonNullList;", at = @At("HEAD"))
    private void fabrolia$modLooksIntoShelf(CallbackInfoReturnable<NonNullList<ItemStack>> cir) {
        if (ForeignMainWork.open()) ForeignMainWork.readsBlockEntity(this.level, this.worldPosition);
    }
}
