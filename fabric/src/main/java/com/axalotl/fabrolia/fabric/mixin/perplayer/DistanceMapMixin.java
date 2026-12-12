package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.common.parallelised.utils.AreaCaps;
import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import dev.lambdacraft.perplayerspawns.util.PlayerDistanceMap;
import dev.lambdacraft.perplayerspawns.util.PooledHashSets.PooledObjectLinkedOpenHashSet;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Only the level's own map is bound. Unrelated instances keep the addon's implementation. */
@Mixin(value = PlayerDistanceMap.class, remap = false)
abstract class DistanceMapMixin implements PerPlayerCounts.Ranges {
    @Unique private AreaCaps<ServerPlayer, Entity> fabrolia$caps;

    @Override public void fabrolia$bind(AreaCaps<ServerPlayer, Entity> caps) { fabrolia$caps = caps; }

    @Inject(method = "getPlayersInRange", at = @At("HEAD"), cancellable = true)
    private void fabrolia$players(long key, CallbackInfoReturnable<PooledObjectLinkedOpenHashSet<ServerPlayer>> cir) {
        if (fabrolia$caps == null) return;
        var snapshot = new PooledObjectLinkedOpenHashSet<ServerPlayer>();
        for (var player : fabrolia$caps.covering(key)) ((PlayerSetAccess) (Object) snapshot).fabrolia$add(player);
        cir.setReturnValue(snapshot);
    }

    @Inject(method = "posMapSize", at = @At("HEAD"), cancellable = true)
    private void fabrolia$size(CallbackInfoReturnable<Long> cir) {
        if (fabrolia$caps != null) cir.setReturnValue((long) fabrolia$caps.coveredChunks());
    }
}
