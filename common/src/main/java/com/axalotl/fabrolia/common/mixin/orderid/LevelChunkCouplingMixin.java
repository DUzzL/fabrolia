package com.axalotl.fabrolia.common.mixin.orderid;

import com.axalotl.fabrolia.common.regions.CouplingGroups;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Design 11: a command block attached to a chunk joins its level's coupling group. */
@Mixin(LevelChunk.class)
abstract class LevelChunkCouplingMixin {
    @Shadow @Final private Level level;

    @Inject(method = "setBlockEntity", at = @At("TAIL"))
    private void fabrolia$trackCommandBlock(BlockEntity blockEntity, CallbackInfo ci) {
        if (CouplingGroups.ENABLED && blockEntity instanceof CommandBlockEntity
                && level instanceof ServerLevel serverLevel && !blockEntity.isRemoved()) {
            CouplingGroups.commandBlockAdded(serverLevel, blockEntity.getBlockPos());
        }
    }
}
