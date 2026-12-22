package com.axalotl.fabrolia.common.mixin.modwork;

import com.axalotl.fabrolia.common.regions.ForeignMainWork;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Code of other mods on Main breaks a block for a player, such as a whole tree or vein. */
@Mixin(ServerPlayerGameMode.class)
public abstract class ServerPlayerGameModeMixin {

    @Shadow protected ServerLevel level;
    @Shadow @Final protected ServerPlayer player;

    /** Before vanilla reads the block and the tool. See {@link ForeignMainWork}. */
    @ModifyVariable(method = "destroyBlock(Lnet/minecraft/core/BlockPos;)Z", at = @At("HEAD"), argsOnly = true)
    private BlockPos fabrolia$modBreaksBlock(BlockPos pos) {
        if (ForeignMainWork.open()) {
            ForeignMainWork.changesBlock(this.level, pos);
            ForeignMainWork.changes(this.player);
        }
        return pos;
    }
}
