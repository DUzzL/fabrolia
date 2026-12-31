package com.axalotl.fabrolia.common.regions;

import net.minecraft.world.entity.Entity;
import net.minecraft.server.level.ServerPlayer;

/** Duck installed on {@code ChunkMap.TrackedEntity}. */
public interface IslandTrackedEntityAccess {

    int TRACKING_ACTIVE = 0;
    int TRACKING_RETIRED = 1;

    Entity fabrolia$trackedEntity();

    /** Guarded by the TrackedEntity intrinsic monitor. */
    int fabrolia$islandTrackingState();

    /** Current pairing set, read under the tracker monitor. */
    boolean fabrolia$hasIslandTrackingViewers();

    /** Viewers accepted by tracking but not visible until their spawn bundle. */
    boolean fabrolia$hasPendingIslandPairings();

    /** Deduplicates VMP tickStaging's updatePlayers(all players) burst. */
    boolean fabrolia$queueIslandBulkPairingRefresh();

    /** Identity-deduplicated; caller owns the tracker monitor. */
    boolean fabrolia$queueIslandPairing(ServerPlayer player);

    /** Stages desired-ABSENT membership after cancelling an unseen add. */
    boolean fabrolia$queueIslandRemoval(ServerPlayer player);

    /** Cancels an uncommitted viewer even though it was never in seenBy. */
    void fabrolia$cancelIslandPairing(ServerPlayer player);

    /**
     * Applies all staged records for {@code viewer}'s listener now (Main under all-island fence, config-phase
     * departure).
     */
    void fabrolia$commitStagedPairingNow(ServerPlayer viewer);

    /** Refreshes cache first, then exposes viewer and sends its spawn bundle. */
    void fabrolia$commitIslandPairings();

    IslandRegistry.PIsland fabrolia$islandTrackingOwner();

    void fabrolia$setIslandTrackingOwner(IslandRegistry.PIsland island);

    /** Marks this tracker generation dead before vanilla pairing teardown. */
    void fabrolia$deactivateIslandTracking();

    /** Deduplicates the worker -> Main fallback task; returns its generation token or 0 if already scheduled. */
    long fabrolia$tryScheduleMainTracking();

    void fabrolia$finishMainTrackingSchedule(long token);

    /** Deduplicates Main publications by entity turn, or by server tick for players and entities that take no turns. */
    boolean fabrolia$tryBeginMainTrackingPublication(int serverTick);

    /** Monotonic proof that the wrapped ServerEntity original ran. */
    long fabrolia$islandTrackingPublicationGeneration();

    void fabrolia$markIslandTrackingPublished();

    /** Returns {@code false} when retired before publication. */
    boolean fabrolia$sendIslandChanges();
}
