package com.axalotl.fabrolia.common.regions;

/**
 * Implemented by {@code ServerChunkCacheMixin}: vanilla
 * {@code ServerChunkCache.tickChunks} restricted to one island, executed by
 * that island's unit coordinator at the island's cadence on the island's
 * L-clock (see {@link IslandTickUnit}).
 */
public interface IslandChunkPassAccess {

    void fabrolia$tickIslandChunks(RegionizedServer rs, IslandRegistry.PIsland island,
                                   long islandTime);

    /**
     * Publishes the level's border for the islands' spawn gates. Main only, before the level's first
     * unit can run: with a player online from the first level tick (singleplayer, a server that started
     * frozen, a new dimension) an island reaches its chunk pass before Main's own chunk phase, which
     * refreshes the field every tick.
     */
    void fabrolia$publishWorldBorder();
}
