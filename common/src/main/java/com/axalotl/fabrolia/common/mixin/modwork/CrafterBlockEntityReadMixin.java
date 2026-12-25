package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** The crafter's {@code getItem} does not go through the one of {@link ContainerBlockEntityMixin}. */
@Mixin(CrafterBlockEntity.class)
public abstract class CrafterBlockEntityReadMixin extends BlockEntity {

    protected CrafterBlockEntityReadMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = "getItem(I)Lnet/minecraft/world/item/ItemStack;", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$modLooksIntoCrafter(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.readsBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
