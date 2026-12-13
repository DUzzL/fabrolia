package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import dev.lambdacraft.perplayerspawns.util.PlayerDistanceMap;
import dev.lambdacraft.perplayerspawns.util.PooledHashSets.PooledObjectLinkedOpenHashSet;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

/** Only the level's own map is bound. Unrelated instances keep the addon's implementation. */
@Mixin(value = PlayerDistanceMap.class, remap = false)
abstract class DistanceMapMixin implements PerPlayerCounts.Ranges {
    @Shadow @Final private static PooledObjectLinkedOpenHashSet<ServerPlayer> EMPTY_SET;
    @Unique private AreaCaps<ServerPlayer, Entity> fabrolia$caps;

    @Override public void fabrolia$bind(AreaCaps<ServerPlayer, Entity> caps) { fabrolia$caps = caps; }

    @Inject(method = "getPlayersInRange", at = @At("HEAD"), cancellable = true)
    private void fabrolia$players(long key, CallbackInfoReturnable<PooledObjectLinkedOpenHashSet<ServerPlayer>> cir) {
        if (fabrolia$caps == null) return;
        var players = fabrolia$caps.covering(key);
        if (players.isEmpty()) {
            cir.setReturnValue(EMPTY_SET);
            return;
        }
        var snapshot = new PooledObjectLinkedOpenHashSet<>(players.getFirst());
        for (int i = 1; i < players.size(); i++) {
            ((PlayerSetAccess) (Object) snapshot).fabrolia$add(players.get(i));
        }
        cir.setReturnValue(snapshot);
    }

    @Inject(method = "posMapSize", at = @At("HEAD"), cancellable = true)
    private void fabrolia$size(CallbackInfoReturnable<Long> cir) {
        if (fabrolia$caps != null) cir.setReturnValue((long) fabrolia$caps.coveredChunks());
    }

    @Inject(method = "update", at = @At("HEAD"), cancellable = true)
    private void fabrolia$update(List<ServerPlayer> current, int radius, CallbackInfo ci) {
        if (fabrolia$caps == null) return;
        var roster = new ArrayList<AreaCaps.Coverage<ServerPlayer>>(current.size());
        for (ServerPlayer player : current) {
            var section = player.getLastSectionPos();
            roster.add(new AreaCaps.Coverage<>(player, ChunkPos.pack(section.x(), section.z()), player.isSpectator()));
        }
        fabrolia$caps.updateCoverage(roster, radius);
        ci.cancel();
    }
}
