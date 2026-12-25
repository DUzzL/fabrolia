package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** The methods that the chiseled bookshelf does not take from the interface of {@link ListBackedContainerMixin}. */
@Mixin(value = ChiseledBookShelfBlockEntity.class, priority = 900)
public abstract class BookShelfContainerMixin extends BlockEntity {

    protected BookShelfContainerMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = {
            "removeItem(II)Lnet/minecraft/world/item/ItemStack;",
            "setItem(ILnet/minecraft/world/item/ItemStack;)V"},
            at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 2)
    private int fabrolia$modChangesBookShelf(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
