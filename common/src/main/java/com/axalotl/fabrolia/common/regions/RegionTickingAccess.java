package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

import java.util.function.ObjLongConsumer;

/** Implemented by {@code ChunkMapMixin}: visible holders, deferred owner-safe unloads, and spawn-counted players. */
public interface RegionTickingAccess {

    Iterable<ChunkHolder> fabrolia$visibleHolders();

    /** Runs all accepted ChunkMap unload continuations on physical Main before level save. */
    void fabrolia$flushDeferredOwnerUnloads();

    /** Holder of an out-of-sight chunk whose unload has not run yet (any thread). */
    ChunkHolder fabrolia$unloading(long chunkKey);

    /** Visits every spawn-counted player with its packed last-section chunk key (safe off-main). */
    void fabrolia$forEachSpawnCountedPlayer(ObjLongConsumer<ServerPlayer> action);

    boolean fabrolia$playerCloseEnoughForSpawning(ServerPlayer player, ChunkPos pos);

    /** Reconciles an island-owned player's tracking view in vanilla's post-broadcast slot. */
    default void fabrolia$updateIslandChunkTracking(ServerPlayer player) {}
}
