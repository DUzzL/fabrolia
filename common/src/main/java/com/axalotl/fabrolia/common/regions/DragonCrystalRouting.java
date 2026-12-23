package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.end.EnderDragonFight;

/**
 * End crystals far from the fight. {@code EnderDragonFight} counts the spike crystals, re-phases the
 * dragon and rebuilds the exit portal, all on the End's central island (the island of chunk 0,0, whose
 * claim the fight tick takes). A crystal that is destroyed or placed on an outer End island calls it
 * from there, beside the central island's own tick (audit D-13). Such a call runs later on Main under
 * the global fence; on the central island's own worker, or with the claim held, it stays inline.
 */
public final class DragonCrystalRouting {
    private DragonCrystalRouting() {}

    public static void onCrystalDestroyed(ServerLevel level, Runnable body) {
        if (ownsCentral(level)) body.run();
        else runLater("end crystal destroyed outside the central island", body);
    }

    /**
     * True if the respawn starts over later on Main: this thread may not rebuild the exit portal. The
     * fight then checks its crystals again. False: the caller goes on itself.
     */
    public static boolean deferRespawn(ServerLevel level, EnderDragonFight fight) {
        if (ownsCentral(level)) return false;
        runLater("dragon respawn from outside the central island", fight::tryRespawn);
        return true;
    }

    private static boolean ownsCentral(ServerLevel level) {
        RegionizedServer rs = RegionScheduler.forLevel(level);
        if (rs == null || !rs.asyncActive || rs.currentThreadHoldsAllClaims()
                || IslandCommands.fenceWindowHeld()) {
            return true;
        }
        IslandRegistry.PIsland central = rs.islandOwnerOfChunk(ChunkPos.pack(0, 0));
        if (Thread.currentThread() instanceof RegionWorkerThread) {
            return central != null && IslandMainCall.runningIsland() == central;
        }
        return central == null || IslandCommands.mainHolds(central);
    }

    private static void runLater(String operation, Runnable body) {
        RegionScheduler.enqueueMainOnlyLater(
                () -> AsyncIslandPlayerTicks.runFencedMainMutation(operation, body));
    }
}
