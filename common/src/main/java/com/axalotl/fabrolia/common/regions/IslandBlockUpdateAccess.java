package com.axalotl.fabrolia.common.regions;

/**
 * Bridge implemented by {@code ServerChunkCacheMixin}. An island unit publishes
 * its holders at its chunk slot, before its block events (vanilla's
 * {@code broadcastChangedChunks} position). The predicted-block correction
 * journal is the update-before-prediction-ACK authority for the acting player.
 */
public interface IslandBlockUpdateAccess {

    void fabrolia$flushIslandBlockUpdates(RegionizedServer runtime,
                                          IslandRegistry.PIsland island);
}
