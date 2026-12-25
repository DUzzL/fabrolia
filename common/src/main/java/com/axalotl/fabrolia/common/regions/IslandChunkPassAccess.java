package com.axalotl.fabrolia.common.regions;

/** Implemented by {@code ServerChunkCacheMixin}: runs {@code tickChunks} for one island on its L-clock. */
public interface IslandChunkPassAccess {

    void fabrolia$tickIslandChunks(RegionizedServer rs, IslandRegistry.PIsland island, long islandTime);

    /** Main only, before the level's first unit: publishes the world border for island spawn gates. */
    void fabrolia$publishWorldBorder();
}
