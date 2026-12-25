package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** The containers whose {@code setItem} does not go through the one of {@link ContainerBlockEntityMixin}. */
@Mixin(value = {AbstractFurnaceBlockEntity.class, HopperBlockEntity.class}, priority = 900)
public abstract class ContainerBlockEntityWriteMixin extends BlockEntity {

    protected ContainerBlockEntityWriteMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = "setItem(ILnet/minecraft/world/item/ItemStack;)V", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modChangesContainer(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
