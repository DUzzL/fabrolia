package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerPlayer.class)
abstract class PlayerSectionMixin {
    @Unique
    private void perplayerspawns$refresh() {
        ServerPlayer player = (ServerPlayer) (Object) this;
        SectionPos p = player.getLastSectionPos();
        PerPlayerCounts.of(player.level()).caps.move(player, ChunkPos.pack(p.x(), p.z()), player.isSpectator());
    }

    @Inject(method = "doTick", at = @At("RETURN"))
    private void perplayerspawns$display(CallbackInfo ci) {
        PerPlayerCounts.display((ServerPlayer) (Object) this);
    }

    @Inject(method = "setLastSectionPos", at = @At("RETURN"))
    private void perplayerspawns$section(SectionPos section, CallbackInfo ci) {
        perplayerspawns$refresh();
    }

    @Inject(method = "setGameMode", at = @At("RETURN"))
    private void perplayerspawns$mode(GameType type, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) perplayerspawns$refresh();
    }
}
