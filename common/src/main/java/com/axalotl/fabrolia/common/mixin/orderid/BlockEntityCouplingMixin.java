package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CouplingGroups;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Design 11: a removed command block (broken or unloaded) leaves its level's coupling group. */
@Mixin(BlockEntity.class)
abstract class BlockEntityCouplingMixin {
    @Shadow protected Level level;

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void fabrolia$untrackCommandBlock(CallbackInfo ci) {
        if (CouplingGroups.ENABLED && (Object) this instanceof CommandBlockEntity commandBlock
                && level instanceof ServerLevel serverLevel) {
            CouplingGroups.commandBlockRemoved(serverLevel, commandBlock.getBlockPos());
        }
    }
}
