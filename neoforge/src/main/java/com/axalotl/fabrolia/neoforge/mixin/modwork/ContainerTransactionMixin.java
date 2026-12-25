package com.axalotl.fabrolia.neoforge.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * NeoForge's item transfer writes through a {@code setItem} of its own, which does not tell the level: it can take the
 * change back. The containers with an implementation of it are named here, the others end in vanilla's. What the hooks
 * are for says {@link com.axalotl.fabrolia.common.mixin.modwork.ContainerBlockEntityMixin}.
 */
@Mixin({AbstractFurnaceBlockEntity.class, BaseContainerBlockEntity.class, ChiseledBookShelfBlockEntity.class,
        JukeboxBlockEntity.class, ShelfBlockEntity.class})
public abstract class ContainerTransactionMixin extends BlockEntity {

    protected ContainerTransactionMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @ModifyVariable(method = "setItem(ILnet/minecraft/world/item/ItemStack;Z)V", at = @At("HEAD"), argsOnly = true)
    private int fabrolia$transferChangesContainer(int slot) {
        if (ForeignMainWork.open()) ForeignMainWork.changesBlockEntity(this.level, this.worldPosition);
        return slot;
    }
}
