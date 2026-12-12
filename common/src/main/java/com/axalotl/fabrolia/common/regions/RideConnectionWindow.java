package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** A player riding a player produces two Main listener turns for one recursive
 * entity tick. Give an overdue connection loop one ordinary claim retry to
 * finish the pair or catch up before starting another long unit. */
final class RideConnectionWindow {
    private RideConnectionWindow() {}

    static void afterListener(ServerPlayer player) {
        var other = player.getVehicle() instanceof ServerPlayer carrier ? carrier : player.getFirstPassenger();
        if (!(other instanceof ServerPlayer) || !(player.level() instanceof ServerLevel level)
                || other.level() != level) return;
        var runtime = RegionScheduler.forLevel(level);
        if (runtime == null || !runtime.asyncActive) return;
        var island = runtime.islandOwnerOfChunk(player.chunkPosition().pack());
        if (island == null || runtime.islandOwnerOfChunk(other.chunkPosition().pack()) != island) return;
        note(island, System.nanoTime());
    }

    static void note(IslandRegistry.PIsland island, long now) {
        island.rideListenerUntil = now + TemporalControl.Pacer.CLAIM_RETRY_NANOS;
    }

    static long remaining(IslandRegistry.PIsland island, long now) {
        long until = island.rideListenerUntil;
        return until == 0 ? 0 : Math.max(0, until - now);
    }
}
