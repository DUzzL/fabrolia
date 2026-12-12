package com.axalotl.fabrolia.fabric.mixin.perplayer;

import com.axalotl.fabrolia.fabric.spawn.PerPlayerCounts;
import dev.lambdacraft.perplayerspawns.access.DistanceManagerAccess;
import dev.lambdacraft.perplayerspawns.util.PlayerDistanceMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerChunkCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
abstract class ChunkSourceMixin implements PerPlayerCounts.Source {
    @Shadow @Final private DistanceManager distanceManager;
    @Unique private PerPlayerCounts fabrolia$counts;

    @Unique private int fabrolia$radius() {
        return ((DistanceManagerAccess) distanceManager).fabric_per_player_spawns$simulationDistance();
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void fabrolia$initCounts(CallbackInfo ci) {
        fabrolia$counts = new PerPlayerCounts(fabrolia$radius());
    }

    @Inject(method = "setSimulationDistance", at = @At("RETURN"))
    private void fabrolia$resize(int distance, CallbackInfo ci) {
        if (fabrolia$counts != null) fabrolia$counts.caps.radius(fabrolia$radius());
    }

    @Override public PerPlayerCounts fabrolia$playerCounts() { return fabrolia$counts; }
    @Override public PlayerDistanceMap fabric_per_player_spawns$getPlayerDistanceMap() { return fabrolia$counts.ranges; }
}
