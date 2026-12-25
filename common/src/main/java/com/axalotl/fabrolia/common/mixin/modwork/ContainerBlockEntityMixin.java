package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * A mod that keeps a chest between two ticks (the block caches of both loaders do that for it) never asks the level
 * again. The item transfers of both loaders also try a move first and take it back: they put stacks into the chest
 * and restore the old ones without telling the level. See {@link ForeignMainWork}.
 *
 * <p>The priority puts the hooks before those of Fabric's item transfer, which ends some of the methods early.
 * NeoForge's writes itself through a method of its own, see its {@code ContainerTransactionMixin}.
 */
@Mixin(value = BaseContainerBlockEntity.class, priority = 900)
public abstract class ContainerBlockEntityMixin extends BlockEntity {

    protected ContainerBlockEntityMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = "getItem(I)Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modLooksIntoContainer(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.readsBlockEntity(this.level, this.worldPosition);
        return slot;
    }

    @ModifyVariable(method = {
            "removeItem(II)Lnet/minecraft/world/item/ItemStack;",
            "removeItemNoUpdate(I)Lnet/minecraft/world/item/ItemStack;",
            "setItem(ILnet/minecraft/world/item/ItemStack;)V"},
            at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 3)
    private int fabrolia$modChangesContainer(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
