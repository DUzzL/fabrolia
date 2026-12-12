package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkMap.class)
abstract class PlayerCoverageMixin {
    @Shadow @Final private ServerLevel level;

    @Inject(method = "updatePlayerStatus", at = @At("RETURN"))
    private void perplayerspawns$membership(ServerPlayer player, boolean track, CallbackInfo ci) {
        var caps = PerPlayerCounts.of(level).caps;
        if (track) {
            SectionPos p = player.getLastSectionPos();
            caps.join(player, ChunkPos.pack(p.x(), p.z()), player.isSpectator());
        } else {
            caps.leave(player);
        }
    }
}
