package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.level.ChunkPos;

import java.util.OptionalInt;

/** Holds the raid island's claim when Main loads a raider from disk and rejoins it to its raid. */
public final class RaiderLoadClaim {
    private RaiderLoadClaim() {}

    public static void runLoad(ServerLevel level, OptionalInt raidId, Runnable load) {
        RegionizedServer rs = raidId.isPresent() ? RegionScheduler.forLevel(level) : null;
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()
                || IslandCommands.fenceWindowHeld()
                || !RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer())) {
            load.run();
            return;
        }
        Raid raid = level.getRaids().get(raidId.getAsInt());
        IslandRegistry.PIsland owner = raid == null ? null
                : rs.islandOwnerOfChunk(ChunkPos.pack(raid.getCenter()));
        // Also check mainFenceOwns for loads pumped during an acquiring global fence.
        if (owner == null || IslandCommands.mainHolds(owner)
                || IslandCommands.mainFenceOwns(owner)) {
            load.run();
            return;
        }
        IslandCommands.mainClaim(owner);
        Throwable failure = null;
        try {
            load.run();
        } catch (Throwable bodyFailure) {
            failure = RegionScheduler.publishFatalAndSelectWinner(bodyFailure);
        }
        try {
            IslandCommands.mainRelease(owner);
        } catch (Throwable cleanupFailure) {
            if (failure == null) failure = cleanupFailure;
            else if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            failure = RegionScheduler.publishFatalAndSelectWinner(failure);
        }
        if (failure != null) IslandCommands.publishAndPropagate(failure);
    }
}
