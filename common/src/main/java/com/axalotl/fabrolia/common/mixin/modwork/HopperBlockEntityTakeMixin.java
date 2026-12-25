package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** The hopper's {@code removeItem} does not go through the one of {@link ContainerBlockEntityMixin}. */
@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityTakeMixin extends BlockEntity {

    protected HopperBlockEntityTakeMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = "removeItem(II)Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private int fabrolia$modTakesFromHopper(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
