package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import com.axalotl.fabrolia.common.parallelised.utils.ConcurrentIdentitySet.IdentityKey;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;

import java.util.IdentityHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Splits entity tracking into a Main-owned pairing pass and an island-owned state-publication
 * clock. Every ServerEntity state machine and its pairing mutations share the exact
 * ChunkMap.TrackedEntity intrinsic monitor.
 */
public final class IslandEntityTracking {

    public enum Route { MAIN, ISLAND, DROP }

    /**
     * Outcome of the single post-physics publication under a real-player {@code LATE_RUNNING}
     * permit. {@link #HANDOFF} is a contained lifecycle/topology exit (never retried on Main);
     * {@link #INVALID} is a structural invariant violation (fail-stop).
     */
    enum PostPhysicsResult { PUBLISHED, TRANSFERRED, HANDOFF, INVALID }
    enum PostPhysicsAuthority { LIVE, PUBLISH_HANDOFF, HANDOFF_WITHOUT_PUBLICATION, INVALID }

    /** Scopes of non-worker threads (region workers store theirs in {@link RegionWorkerThread#trackingScope}). */
    private static final ThreadLocal<TrackingScope> SCOPES = ThreadLocal.withInitial(TrackingScope::new);
    /** Exact live ChunkMap tracker for a player's self-recipient publication. */
    private static final ConcurrentHashMap<IdentityKey<ServerPlayer>, IslandTrackedEntityAccess>
            PLAYER_TRACKERS = new ConcurrentHashMap<>();
    /** Per-tracker arrival viewers whose pairing waits for Nether metadata settlement. */
    private static final IdentityHashMap<IslandTrackedEntityAccess,
            IdentityHashMap<ServerPlayer, ArrivalPairingWait>> ARRIVAL_PAIRINGS = new IdentityHashMap<>();

    /** Per-thread publication and pairing-commit markers; cleared in the same frame, even on failure. */
    static final class TrackingScope {
        IslandTrackedEntityAccess publishing;
        /** Narrow override for one authenticated LATE_RUNNING spatial crossing. */
        IslandTrackedEntityAccess crossing;
        IslandTrackedEntityAccess bulkCommit;
        /** Non-nestable staged pairing commit; neither field may outlive the callback. */
        IslandTrackedEntityAccess commitTracker;
        IslandPendingPairing commitPending;
    }

    private static TrackingScope scope() {
        return Thread.currentThread() instanceof RegionWorkerThread worker
                ? worker.trackingScope : SCOPES.get();
    }

    private IslandEntityTracking() {}

    /**
     * Called only by the ServerEntity sendChanges wrapper while holding {@code synchronizer}'s
     * monitor (verified by IslandEntityTrackingWiringTest instead of a per-call Thread.holdsLock).
     */
    public static Route route(Object synchronizer, Entity entity) {
        if (!(synchronizer instanceof IslandTrackedEntityAccess tracker)) return Route.MAIN;
        if (tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
            detach(tracker);
            return Route.DROP;
        }
        // Staged updatePlayer/bulk commits run right after the cache refresh; drop redundant sends.
        TrackingScope scope = scope();
        if (scope.commitTracker == tracker
                && scope.commitPending.intent() != IslandPendingPairing.Intent.REMOVE) return Route.DROP;
        if (scope.bulkCommit == tracker) return Route.DROP;
        if (entity == null || entity.isRemoved()) return Route.DROP;
        if (deferPendingArrival(tracker, entity)) return Route.DROP;
        if (scope.publishing == tracker) return Route.MAIN;
        RegionizedServer runtime = runtime(entity);
        if (runtime != null) runtime.enterTrackingTopologyRouting();
        try {
            // Precedes runtime-OFF routing: an active A5 EARLY/LATE/HANDOFF turn stays attached
            // even across a spatial crossing until its terminal tail releases it.
            if (handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return Route.DROP;

            if (runtime == null) {
                detach(tracker);
                return Route.MAIN;
            }
            if (runtime.trackingTopologyTransitionReceipt() != null) {
                // Past the topology write-side cut: transfer one deduped publication to physical Main.
                detach(tracker);
                scheduleMainPublication(tracker);
                return Route.DROP;
            }
            if (!runtime.asyncActive) {
                detach(tracker);
                return Route.MAIN;
            }
            if (requiresPersistentMainPublisher(entity)) {
                IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
                if (owner != null && !owner.retired
                        && (tracker.fabrolia$hasPendingIslandPairings()
                        || tracker.fabrolia$hasIslandTrackingViewers()
                        && persistentMainClockEligible(entity, runtime))) {
                    // Owner tail drives cadence only; publication stays physical-Main under owner claim.
                    attach(tracker, owner);
                } else {
                    detach(tracker);
                }
                return mainRouteOrSchedule(tracker, entity, runtime);
            }
            IslandRegistry.PIsland island = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
            if (entity instanceof ServerPlayer player) {
                if (!AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, island)) {
                    detach(tracker);
                    return mainRouteOrSchedule(tracker, entity, runtime);
                }
                attach(tracker, island);
                return Route.ISLAND;
            }
            if ((portalDeparturePending(entity.getRootVehicle()) || portalDeparturePending(entity))
                    && islandCompatibleNonPlayer(entity, island)) {
                // Keep portal-departing entities on the source owner until transfer retires/reroutes.
                attach(tracker, island);
                return Route.DROP;
            }
            if (!eligibleNonPlayer(entity, island)) {
                detach(tracker);
                return mainRouteOrSchedule(tracker, entity, runtime);
            }
            attach(tracker, island);
            return Route.ISLAND;
        } finally {
            if (runtime != null) runtime.exitTrackingTopologyRouting();
        }
    }

    /**
     * Stages an unseen viewer before updatePlayer reads entity state; the island tail refreshes
     * ServerEntity's cache before re-entering updatePlayer to send the spawn bundle.
     */
    public static boolean stagePairingIfOwned(IslandTrackedEntityAccess tracker, ServerPlayer viewer) {
        if (tracker == null || viewer == null
                || tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
            return false;
        }
        Entity entity = tracker.fabrolia$trackedEntity();
        if (entity == null || entity == viewer || entity.isRemoved() || viewer.isRemoved()
                || viewer.hasDisconnected() || viewer.connection == null
                || viewer.connection.player != viewer || viewer.level() != entity.level()) {
            return false;
        }
        RegionizedServer runtime = runtime(entity);
        if ((runtime == null || !runtime.asyncActive) && !arrivalPending(entity)
                && !retainedDisconnectShielded(tracker, entity)
                || !tracker.fabrolia$queueIslandPairing(viewer)) return false;
        routeMembershipObligation(tracker, entity, runtime);
        return true;
    }

    /**
     * Retains only this viewer's membership until its arrival metadata settles.
     * Caller has validated the viewer and owns the exact tracker monitor.
     */
    public static boolean deferArrivalPairing(IslandTrackedEntityAccess tracker, ServerPlayer viewer) {
        if (!arrivalPending(viewer)) return false;
        if (tracker == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException("arrival pairing without exact tracker authority");
        }
        ArrivalPairingWait waiting = null;
        try {
            RegionScheduler.throwWorkerFailureIfAny();
            if (!tracker.fabrolia$queueIslandPairing(viewer)) {
                throw new IllegalStateException("validated arrival viewer lost its pairing obligation");
            }
            Entity entity = tracker.fabrolia$trackedEntity();
            synchronized (ARRIVAL_PAIRINGS) {
                IdentityHashMap<ServerPlayer, ArrivalPairingWait> viewers = ARRIVAL_PAIRINGS.get(tracker);
                ArrivalPairingWait prior = viewers == null ? null : viewers.get(viewer);
                if (prior != null && prior.listener == viewer.connection) return true;
                waiting = new ArrivalPairingWait(tracker, entity, viewer);
                if (viewers == null) {
                    viewers = new IdentityHashMap<>();
                    ARRIVAL_PAIRINGS.put(tracker, viewers);
                }
                viewers.put(viewer, waiting);
            }
            if (!NetherPortalPlayerAccess.deferArrivalPublication(viewer, waiting)) {
                // Settlement won the registration race; queued intent still owns the attempt.
                waiting.publish();
            }
            return true;
        } catch (Throwable thrown) {
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            if (waiting != null) {
                try {
                    waiting.cancel();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
            }
            FailStops.<RuntimeException>rethrow(failure);
            return true;
        }
    }

    /** One exact-session arrival wait, independent of the tracker's publication token. */
    private static final class ArrivalPairingWait implements NetherPortalPlayerAccess.ArrivalPublication {
        private final IslandTrackedEntityAccess tracker;
        private final Entity entity;
        private final ServerPlayer viewer;
        private final ServerGamePacketListenerImpl listener;

        private ArrivalPairingWait(IslandTrackedEntityAccess tracker, Entity entity, ServerPlayer viewer) {
            this.tracker = tracker;
            this.entity = entity;
            this.viewer = viewer;
            this.listener = viewer.connection;
        }

        @Override
        public void publish() {
            try {
                synchronized (tracker) {
                    if (!currentLocked()) return;
                    RegionScheduler.throwWorkerFailureIfAny();
                    boolean liveTracker = tracker.fabrolia$trackedEntity() == entity
                            && entity != null && !entity.isRemoved()
                            && tracker.fabrolia$islandTrackingState()
                            != IslandTrackedEntityAccess.TRACKING_RETIRED;
                    if (liveTracker && viewer.connection == listener
                            && listener != null && listener.player == viewer
                            && !viewer.isRemoved() && !viewer.hasDisconnected()
                            && viewer.level() == entity.level()
                            && arrivalPending(viewer)
                            && NetherPortalPlayerAccess.deferArrivalPublication(viewer, this)) {
                        return;
                    }
                    // Keep this wait until scheduling succeeds so an offer failure selects W first.
                    if (liveTracker && tracker.fabrolia$hasPendingIslandPairings()) {
                        scheduleMainPublication(tracker);
                    }
                    removeLocked();
                }
            } catch (Throwable thrown) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                try {
                    cancel();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        @Override
        public void cancel() {
            synchronized (tracker) {
                removeLocked();
            }
        }

        private boolean currentLocked() {
            synchronized (ARRIVAL_PAIRINGS) {
                IdentityHashMap<ServerPlayer, ArrivalPairingWait> viewers = ARRIVAL_PAIRINGS.get(tracker);
                return viewers != null && viewers.get(viewer) == this;
            }
        }

        private void removeLocked() {
            synchronized (ARRIVAL_PAIRINGS) {
                IdentityHashMap<ServerPlayer, ArrivalPairingWait> viewers = ARRIVAL_PAIRINGS.get(tracker);
                if (viewers == null || viewers.get(viewer) != this) return;
                viewers.remove(viewer);
                if (viewers.isEmpty()) ARRIVAL_PAIRINGS.remove(tracker);
            }
        }
    }

    /** Collapses VMP tickStaging's updatePlayers fan-out into one tracker-local obligation. */
    public static boolean stageBulkPairingRefreshIfOwned(IslandTrackedEntityAccess tracker) {
        if (tracker == null) return false;
        // Take tracker monitor so queueing the bulk bit and routing its successor are atomic
        // (routeMembershipObligation re-enters this monitor before taking the topology read gate).
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) {
                return false;
            }
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity == null || entity.isRemoved()) return false;
            RegionizedServer runtime = runtime(entity);
            if ((runtime == null || !runtime.asyncActive) && !arrivalPending(entity)
                    && !retainedDisconnectShielded(tracker, entity)
                    || !tracker.fabrolia$queueIslandBulkPairingRefresh()) return false;
            routeMembershipObligation(tracker, entity, runtime);
            return true;
        }
    }

    /**
     * Commits staged pairings immediately when this thread owns the entity's island (e.g. end of
     * {@code ChunkMap.addEntity} or {@code ServerPlayer.setCamera} where a packet follows at once);
     * otherwise leaves them staged for the owner's tail.
     */
    public static void pairAtOnce(Entity entity) {
        if (entity.level() instanceof ServerLevel level
                && level.getChunkSource().chunkMap instanceof TrackedEntityMapAccess trackers
                && trackers.fabrolia$trackerOf(entity) instanceof IslandTrackedEntityAccess tracker) {
            pairAtOnce(tracker);
        }
    }

    static void pairAtOnce(IslandTrackedEntityAccess tracker) {
        TrackingScope scope = scope();
        if (scope.commitTracker != null || scope.bulkCommit != null) return;
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE
                    || !tracker.fabrolia$hasPendingIslandPairings()
                    || !ownsForPairing(tracker.fabrolia$trackedEntity())) return;
            RegionScheduler.runSuccessBodyIfHealthy(tracker::fabrolia$commitIslandPairings);
        }
    }

    private static boolean ownsForPairing(Entity entity) {
        RegionizedServer runtime = runtime(entity);
        if (runtime == null || entity.isRemoved()
                || arrivalPending(entity) || portalDeparturePending(entity)
                || portalDeparturePending(entity.getRootVehicle())) return false;
        // A player's turn may own the tracker beside the island; only a fence stops both.
        if (entity instanceof ServerPlayer) return runtime.currentThreadHoldsAllClaims();
        IslandRegistry.PIsland owner = currentOwner(runtime, entity);
        if (physicalMain(entity)) {
            return owner == null || NavRecompute.currentThreadOwns(runtime, owner);
        }
        return islandCompatibleNonPlayer(entity, owner) && NavRecompute.currentThreadOwns(runtime, owner);
    }

    public static boolean isBulkPairingCommit(IslandTrackedEntityAccess tracker) {
        return tracker != null && scope().bulkCommit == tracker;
    }

    /** True inside a staged ADD or bulk commit whose cache was just refreshed (skips VMP pre-add). */
    public static boolean skipsVmpPairingRefresh(Object synchronizer) {
        if (!(synchronizer instanceof IslandTrackedEntityAccess tracker)) return false;
        TrackingScope scope = scope();
        return scope.commitTracker == tracker
                && scope.commitPending.intent() != IslandPendingPairing.Intent.REMOVE
                || scope.bulkCommit == tracker;
    }

    /** Caller owns the exact tracker monitor and has refreshed its cache. */
    public static void commitBulkPairingRefresh(IslandTrackedEntityAccess tracker, Runnable body) {
        if (tracker == null || body == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException("bulk pairing commit without exact tracker authority");
        }
        TrackingScope scope = scope();
        if (scope.bulkCommit != null || scope.commitTracker != null) {
            throw new IllegalStateException("nested bulk island pairing commit");
        }
        scope.bulkCommit = tracker;
        Throwable failure = null;
        try {
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        scope.bulkCommit = null;
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Stages the exact transformed removePlayer for the same owner protocol. */
    public static boolean stageRemovalIfOwned(IslandTrackedEntityAccess tracker, ServerPlayer viewer) {
        if (tracker == null || viewer == null
                || tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
            return false;
        }
        if (ReconfigurationDeparture.commitsRemovalNow(viewer)) {
            // Viewer is entering configuration phase; remove_entities must precede StartConfiguration.
            tracker.fabrolia$cancelIslandPairing(viewer);
            return false;
        }
        Entity entity = tracker.fabrolia$trackedEntity();
        if (entity == null || viewer.connection == null) return false;
        RegionizedServer runtime = runtime(entity);
        if ((runtime == null || !runtime.asyncActive) && !arrivalPending(entity)
                && !retainedDisconnectShielded(tracker, entity)
                || !tracker.fabrolia$queueIslandRemoval(viewer)) return false;
        routeMembershipObligation(tracker, entity, runtime);
        return true;
    }

    private static void routeMembershipObligation(
            IslandTrackedEntityAccess tracker, Entity entity, RegionizedServer runtime) {
        // Always lock tracker before the topology read gate (reentrant for update/remove callers).
        synchronized (tracker) {
            if (deferPendingArrival(tracker, entity)) return;
            if (stopForRetainedDisconnectLocked(tracker, entity)) return;
            if (runtime == null || !runtime.asyncActive) {
                scheduleMainPublication(tracker);
                return;
            }
            boolean needsGate = !runtime.unitPinsTrackingTopology();
            if (needsGate) runtime.enterTrackingTopologyRouting();
            try {
                if (handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return;
                if (runtime.trackingTopologyTransitionReceipt() != null) {
                    detach(tracker);
                    scheduleMainPublication(tracker);
                    return;
                }
                IslandRegistry.PIsland island = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
                if (entity instanceof ServerPlayer player) {
                    if (AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, island)
                            && island != null && !island.retired) {
                        attach(tracker, island);
                    } else {
                        scheduleMainPublication(tracker);
                    }
                    return;
                }
                // Normal ticking routes all compatible non-players to the owner tail; frozen worlds
                // require portal-pending or entity-ticking range.
                if (islandCompatibleNonPlayer(entity, island)
                        && (runtime.level.getServer().tickRateManager().runsNormally()
                        || portalDeparturePending(entity.getRootVehicle()) || portalDeparturePending(entity)
                        || runtime.level.getChunkSource().chunkMap.getDistanceManager()
                                .inEntityTickingRange(entity.chunkPosition().pack()))) {
                    if (tracker.fabrolia$islandTrackingOwner() != island
                            || !island.pendingEntityUpdates.contains(tracker)) {
                        attach(tracker, island);
                    }
                } else {
                    scheduleMainPublication(tracker);
                }
            } finally {
                if (needsGate) runtime.exitTrackingTopologyRouting();
            }
        }
    }

    /** Exact re-entry marker for the staged transformed updatePlayer call. */
    public static boolean isPairingCommit(IslandTrackedEntityAccess tracker, ServerPlayer player) {
        TrackingScope scope = scope();
        return tracker != null && scope.commitTracker == tracker
                && scope.commitPending.intent() != IslandPendingPairing.Intent.REMOVE
                && scope.commitPending.player() == player;
    }

    /** Rechecks the captured listener immediately before vanilla/VMP re-entry. */
    public static boolean pairingCommitStillCurrent(IslandTrackedEntityAccess tracker, ServerPlayer player) {
        TrackingScope scope = scope();
        return tracker != null && scope.commitTracker == tracker
                && scope.commitPending.intent() != IslandPendingPairing.Intent.REMOVE
                && scope.commitPending.matchesExactly(player);
    }

    public static boolean isRemovalCommit(IslandTrackedEntityAccess tracker, ServerPlayer player) {
        TrackingScope scope = scope();
        return tracker != null && scope.commitTracker == tracker
                && scope.commitPending.intent() == IslandPendingPairing.Intent.REMOVE
                && scope.commitPending.matchesRemovalPlayer(player);
    }

    /** Runs a pairing body already detached under scheduler admission (no second admission). */
    public static void commitPairingInAdmittedBody(
            IslandTrackedEntityAccess tracker, IslandPendingPairing pending, Runnable body) {
        if (tracker == null || pending == null || body == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException("pairing commit without exact tracker authority");
        }
        TrackingScope scope = scope();
        if (scope.commitTracker != null) {
            throw new IllegalStateException("nested island pairing commit");
        }
        scope.commitPending = pending;
        scope.commitTracker = tracker;
        try {
            body.run();
        } catch (Throwable thrown) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(thrown));
        } finally {
            scope.commitTracker = null;
            scope.commitPending = null;
        }
    }

    /** Pure-vanilla first pairing does not call ServerEntity.sendChanges. */
    public static void registerFromPairing(IslandTrackedEntityAccess tracker) {
        if (tracker == null
                || tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) {
            return;
        }
        Entity entity = tracker.fabrolia$trackedEntity();
        RegionizedServer runtime = runtime(entity);
        if (runtime == null || !runtime.asyncActive || requiresPersistentMainPublisher(entity)) return;
        synchronized (tracker) {
            boolean needsGate = !runtime.unitPinsTrackingTopology();
            if (needsGate) runtime.enterTrackingTopologyRouting();
            try {
                if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE
                        || tracker.fabrolia$trackedEntity() != entity) return;
                if (handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return;
                if (runtime.trackingTopologyTransitionReceipt() != null) {
                    detach(tracker);
                    scheduleMainPublication(tracker);
                    return;
                }
                IslandRegistry.PIsland island = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
                if (entity instanceof ServerPlayer player) {
                    if (AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, island)) {
                        attach(tracker, island);
                    }
                    return;
                }
                if (island != null && !island.retired && tracker.fabrolia$islandTrackingOwner() == island
                        && island.pendingEntityUpdates.contains(tracker)) return;
                if (!tracker.fabrolia$hasIslandTrackingViewers()
                        && !tracker.fabrolia$hasPendingIslandPairings()) return;
                if (eligibleNonPlayer(entity, island)) attach(tracker, island);
            } finally {
                if (needsGate) runtime.exitTrackingTopologyRouting();
            }
        }
    }

    /**
     * Stops a player's persistent L-clock when its last viewer leaves; non-players stay until their tail detaches them.
     */
    public static void unregisterIfIdle(IslandTrackedEntityAccess tracker) {
        if (tracker == null || !(tracker.fabrolia$trackedEntity() instanceof ServerPlayer)) return;
        synchronized (tracker) {
            if (tracker.fabrolia$hasIslandTrackingViewers()
                    || tracker.fabrolia$hasPendingIslandPairings()) return;
            Entity entity = tracker.fabrolia$trackedEntity();
            RegionizedServer runtime = runtime(entity);
            if (runtime != null) runtime.enterTrackingTopologyRouting();
            try {
                if (handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return;
                if (runtime != null && runtime.trackingTopologyTransitionReceipt() != null) {
                    detach(tracker);
                    return;
                }
                if (entity instanceof ServerPlayer player) {
                    IslandRegistry.PIsland island = runtime == null ? null
                            : runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
                    boolean deferred = AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, island);
                    if (AsyncIslandPlayerTicks.supportsIslandPlayerType(player)
                            && (AsyncIslandPlayerTicks.hasAttachedOwner(player) || deferred)) {
                        if (deferred) attach(tracker, island);
                        return;
                    }
                }
                detach(tracker);
            } finally {
                if (runtime != null) runtime.exitTrackingTopologyRouting();
            }
        }
    }

    /** Registers the exact self tracker created for one ServerPlayer lifecycle. */
    public static void registerPlayerTracker(IslandTrackedEntityAccess tracker) {
        if (tracker == null) return;
        synchronized (tracker) {
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity instanceof ServerPlayer player) {
                IslandTrackedEntityAccess existing = PLAYER_TRACKERS.putIfAbsent(
                        IdentityKey.lookup(player), tracker);
                if (existing != null && existing != tracker) {
                    FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                            new IllegalStateException("player self-tracker generation replaced before retirement")));
                }
            }
        }
    }

    /** Exact compare-and-remove; retiring an old generation cannot erase its successor. */
    public static void unregisterPlayerTracker(IslandTrackedEntityAccess tracker) {
        if (tracker == null) return;
        synchronized (tracker) {
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity instanceof ServerPlayer player
                    && PLAYER_TRACKERS.remove(IdentityKey.lookup(player), tracker)) {
                AsyncIslandPlayerTicks.clearTrackingPublicationTracker(player, tracker);
            }
        }
    }

    /** Lock-free candidate lookup; admission must revalidate after taking its monitor. */
    static IslandTrackedEntityAccess currentPlayerTracker(ServerPlayer player) {
        return player == null ? null : PLAYER_TRACKERS.get(IdentityKey.lookup(player));
    }

    /** Exact self-tracker proof used on the canonical tracker -> PlayerState edge. */
    static boolean currentLivePlayerTrackerLocked(IslandTrackedEntityAccess tracker, ServerPlayer player) {
        if (tracker == null || player == null || !Thread.holdsLock(tracker)) {
            throw new IllegalStateException("A5 self-tracker admission proof without tracker lock");
        }
        return tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_ACTIVE
                && tracker.fabrolia$trackedEntity() == player
                && PLAYER_TRACKERS.get(IdentityKey.lookup(player)) == tracker;
    }

    /** Completes owner admission under tracker -> playerState locks; failure after installation is fatal. */
    static void attachPlayerTrackerAtAdmissionLocked(
            IslandTrackedEntityAccess tracker, ServerPlayer player,
            AsyncIslandPlayerTicks.PlayerState playerState,
            RegionizedServer runtime, IslandRegistry.PIsland island,
            IslandPlayerTurnSession.OwnerStamp owner,
            IslandPlayerTurnSession.OwnerStamp priorOwner) {
        if (tracker == null || playerState == null || !Thread.holdsLock(tracker)
                || !Thread.holdsLock(playerState)) {
            throw new IllegalStateException("A5 self-tracker attachment without tracker/state lock");
        }
        boolean exactOwner = player != null && island != null && owner != null
                && owner.playerIdentity() == player
                && owner.listenerIdentity() == player.connection
                && owner.islandIdentity() == island
                && owner.islandId() == island.id
                && owner.islandGeneration() == island.gen
                && owner.domainIdentity() == island.domain
                && owner.kind() == AsyncIslandPlayerTicks.classifyPlayer(player);
        if (!currentLivePlayerTrackerLocked(tracker, player)
                || runtime == null || runtime != runtime(player)
                || !runtime.asyncActive || runtime.level != player.level()
                || island == null || island.retired || !exactOwner) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException("A5 owner admission has no exact live self tracker")));
            return;
        }
        IslandPlayerTurnSession.View ownerView = playerState.session.view();
        boolean exactBinding = playerState.trackingPublication.matches(tracker, owner);
        boolean retiredGenerationHandoff = playerState.trackingPublication.retiredGeneration(priorOwner);
        if (ownerView.owner() != owner
                || priorOwner == null && playerState.trackingPublication.sessionEpoch() != -1L
                || priorOwner != null
                && !playerState.trackingPublication.matches(tracker, priorOwner)
                && !retiredGenerationHandoff) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException("A5 owner admission conflicts with its self tracker generation")));
            return;
        }
        if (owner != priorOwner || retiredGenerationHandoff) {
            attachCadence(tracker, island);
        } else if (!exactBinding) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException("A5 reused owner has no exact self tracker binding")));
            return;
        }
        if (!currentLivePlayerTrackerLocked(tracker, player)
                || tracker.fabrolia$islandTrackingOwner() != island
                || !island.pendingEntityUpdates.contains(tracker)) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException("A5 owner admission could not publish its self tracker cadence")));
            return;
        }
        playerState.trackingPublication.admit(tracker, priorOwner, owner, island);
    }

    /** Called under the island unit claim before the real-player listener tail. */
    public static void flush(RegionizedServer runtime, IslandRegistry.PIsland island) {
        if (runtime == null || island == null) return;
        // Real PendingLate self trackers publish post-physics inside runLate, not here.
        var deferredPlayers = snapshotPendingRealPlayerTrackers(island);
        OwnedCells owned = new OwnedCells(runtime, island);
        for (IslandTrackedEntityAccess tracker : island.pendingEntityUpdates) {
            if (deferredPlayers == null
                    || !(tracker.fabrolia$trackedEntity() instanceof ServerPlayer)
                    || !deferredPlayers.containsKey(tracker)) {
                publishCurrent(runtime, island, tracker, owned);
            }
        }
    }

    /** Main's stand-in for flush under /tick freeze (players are on Main or in A5 handoff). */
    static void flushFrozen(RegionizedServer runtime, IslandRegistry.PIsland island) {
        OwnedCells owned = new OwnedCells(runtime, island);
        for (IslandTrackedEntityAccess tracker : island.pendingEntityUpdates) {
            if (!(tracker.fabrolia$trackedEntity() instanceof ServerPlayer)) {
                publishCurrent(runtime, island, tracker, owned);
            }
        }
    }

    /**
     * Per-flush memo of grid cell -> ACTIVE Region for the flushing island's domain; every hit
     * re-reads {@code r.domain}. Cells without a Region are never memoized.
     */
    private static final class OwnedCells {
        private static final int SLOTS = 128;
        private final RegionizedServer runtime;
        private final EpochDomain domain;
        private final long[] cells = new long[SLOTS];
        private final Region[] regions = new Region[SLOTS];

        OwnedCells(RegionizedServer runtime, IslandRegistry.PIsland island) {
            this.runtime = runtime;
            this.domain = island.domain;
        }

        /** Equivalent to {@link RegionizedServer#islandOwnerOfChunk}. */
        IslandRegistry.PIsland ownerOfChunk(long packedChunkPos) {
            ThreadedRegionizer regionizer = runtime.regionizer();
            long cell = regionizer.grid.keyFor(packedChunkPos);
            int slot = (int) HashCommon.mix(cell) & (SLOTS - 1);
            Region r = regions[slot];
            if (r == null || cells[slot] != cell) {
                r = regionizer.peekByGridKey(cell);
                if (r == null) return runtime.islandOwnerOfCell(cell);
            }
            EpochDomain d = r.domain;
            if (d == domain) {
                cells[slot] = cell;
                regions[slot] = r;
            } else if (regions[slot] == r) {
                regions[slot] = null;
            }
            return d != null ? d.owner : null;
        }
    }

    /** Carry persistent tracker clocks across merge/split/topology retirement. */
    static void reroute(RegionizedServer runtime, IslandTrackedEntityAccess tracker) {
        if (tracker == null) return;
        synchronized (tracker) {
            if (runtime == null
                    || tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) {
                detach(tracker);
                return;
            }
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity == null || entity.isRemoved()) {
                detach(tracker);
                return;
            }
            boolean hasPending = tracker.fabrolia$hasPendingIslandPairings();
            boolean hasViewers = tracker.fabrolia$hasIslandTrackingViewers();
            if (entity instanceof ServerPlayer player
                    && AsyncIslandPlayerTicks.supportsIslandPlayerType(player)
                    && AsyncIslandPlayerTicks.ownsTrackingTopologyGap(player, tracker)) {
                // Keep detached until the prior topology-gap Main prefix and publication finish.
                return;
            }
            if (stopForRetainedDisconnectLocked(tracker, entity)) return;
            handoffMainPublicationToActiveOwnerLocked(tracker, entity);
            if (arrivalPending(entity)) {
                detach(tracker);
                scheduleMainPublication(tracker);
                return;
            }
            IslandRegistry.PIsland current = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
            if (current == null && entity instanceof ServerPlayer player
                    && AsyncIslandPlayerTicks.supportsIslandPlayerType(player)) {
                detach(tracker);
                if (AsyncIslandPlayerTicks.handoffTrackingTopologyGapLocked(player, tracker)) return;
            }
            if (!runtime.asyncActive) {
                detach(tracker);
                fallbackPendingPairingsOnMain(tracker);
                return;
            }
            if (requiresPersistentMainPublisher(entity)) {
                if (hasPending || hasViewers && persistentMainClockEligible(entity, runtime)) {
                    IslandRegistry.PIsland owner = currentOwner(runtime, entity);
                    if (owner != null && !owner.retired) attach(tracker, owner);
                    else detach(tracker);
                    scheduleMainPublication(tracker);
                } else {
                    detach(tracker);
                }
                return;
            }
            if (current == null) {
                detach(tracker);
                fallbackPendingPairingsOnMain(tracker);
                return;
            }
            if (entity instanceof ServerPlayer player) {
                boolean islandPlayer = AsyncIslandPlayerTicks.hasAttachedOwner(player)
                        || AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, current)
                        || AsyncIslandPlayerTicks.ownsTrackingPublication(player, current);
                if (islandPlayer && (hasViewers || hasPending
                        || AsyncIslandPlayerTicks.supportsIslandPlayerType(player))) {
                    attach(tracker, current);
                } else {
                    detach(tracker);
                    if (hasPending) scheduleMainPublication(tracker);
                }
                return;
            }
            boolean portal = portalDeparturePending(entity.getRootVehicle())
                    || portalDeparturePending(entity);
            boolean clocked = eligibleNonPlayer(entity, current)
                    || (hasViewers || hasPending) && portal && islandCompatibleNonPlayer(entity, current);
            if (clocked || hasPending && membershipIslandOwned(entity, current)) {
                attach(tracker, current);
            } else {
                detach(tracker);
                if (hasPending) scheduleMainPublication(tracker);
            }
        }
    }

    /** Revalidates every authority while holding the exact tracker monitor. */
    private static boolean publishCurrent(RegionizedServer runtime, IslandRegistry.PIsland island,
                                          IslandTrackedEntityAccess tracker, OwnedCells owned) {
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) {
                detach(tracker);
                return false;
            }
            if (tracker.fabrolia$islandTrackingOwner() != island) {
                // Weak iterator hit a tracker already attached elsewhere; remove only from this set.
                island.pendingEntityUpdates.remove(tracker);
                return false;
            }
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity == null || entity.isRemoved()) {
                detach(tracker);
                return false;
            }
            if (deferPendingArrival(tracker, entity)) return false;
            IslandRegistry.PIsland current = owned.ownerOfChunk(entity.chunkPosition().pack());
            if (current != island) {
                runtime.enterTrackingTopologyRouting();
                try {
                    if (handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return false;
                } finally {
                    runtime.exitTrackingTopologyRouting();
                }
                detach(tracker);
                if (tracker.fabrolia$hasPendingIslandPairings()) {
                    if (current != null && !current.retired) attach(tracker, current);
                    else scheduleMainPublication(tracker);
                }
                return false;
            }
            if (requiresPersistentMainPublisher(entity)) {
                if (tracker.fabrolia$hasPendingIslandPairings()
                        || tracker.fabrolia$hasIslandTrackingViewers()
                        && persistentMainClockEligible(entity, runtime)) {
                    scheduleMainPublication(tracker);
                } else {
                    detach(tracker);
                }
                return false;
            }
            if (entity instanceof ServerPlayer player) {
                if (PLAYER_TRACKERS.get(IdentityKey.lookup(player)) != tracker) {
                    detach(tracker);
                    return false;
                }
                if (hasPendingRealPlayerBeforeLate(player, island)) return false;
                boolean published = AsyncIslandPlayerTicks.runTrackingPublicationIfOwned(
                        player, island, () -> publishAndPairUnderTrackerLock(tracker));
                if (!published) {
                    if (AsyncIslandPlayerTicks.supportsIslandPlayerType(player)
                            && (AsyncIslandPlayerTicks.hasAttachedOwner(player)
                            || AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, island))) {
                        return false;
                    }
                    detach(tracker);
                    if (tracker.fabrolia$hasPendingIslandPairings()) scheduleMainPublication(tracker);
                }
                return published;
            }
            if (!eligibleNonPlayer(entity, island)) {
                if (portalDeparturePending(entity.getRootVehicle())
                        || portalDeparturePending(entity)) return false;
                if (!tracker.fabrolia$hasPendingIslandPairings()) {
                    detach(tracker);
                    return false;
                }
                if (membershipIslandOwned(entity, island)) {
                    // Outside ticking range: commit staged membership once under this unit's claim, then detach.
                    boolean published = publishAndPairUnderTrackerLock(tracker);
                    if (!tracker.fabrolia$hasPendingIslandPairings()) detach(tracker);
                    return published;
                }
                detach(tracker);
                scheduleMainPublication(tracker);
                return false;
            }
            MainTrackerSkip.prove(tracker, entity, runtime, island);
            return publishAndPairHeld(tracker, null);
        }
    }

    /** Membership only. Publication order still comes from the island, not the index. */
    private static IdentityHashMap<IslandTrackedEntityAccess, Boolean> snapshotPendingRealPlayerTrackers(
            IslandRegistry.PIsland island) {
        IdentityHashMap<IslandTrackedEntityAccess, Boolean> snapshot = null;
        for (AsyncIslandPlayerTicks.PendingLate pending : island.pendingPlayerLate) {
            boolean current;
            synchronized (pending.state) {
                current = pendingRealPlayerBeforeLateCurrentLocked(pending, island);
            }
            if (!current) continue;
            IslandTrackedEntityAccess tracker = PLAYER_TRACKERS.get(IdentityKey.lookup(pending.player));
            if (tracker == null) {
                // No self tracker (e.g. End credits removed the player): legitimate only under Main-late release.
                synchronized (pending.state) {
                    if (!pendingRealPlayerBeforeLateCurrentLocked(pending, island)) continue;
                    if (!AsyncIslandPlayerTicks.releaseTrackingToMainLateLocked(pending, island)) {
                        FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                                new IllegalStateException(
                                        "real-player late publication lost its admitted cadence: "
                                                + admittedCadenceLegsLocked(pending, null, island))));
                    }
                }
                continue;
            }
            synchronized (tracker) {
                synchronized (pending.state) {
                    if (!pendingRealPlayerBeforeLateCurrentLocked(pending, island)) continue;
                    if ((!currentLivePlayerTrackerLocked(tracker, pending.player)
                            || !pending.state.trackingPublication.matches(tracker, pending.owner)
                            || pending.state.trackingPublication.cadenceOwner() != island
                            || tracker.fabrolia$islandTrackingOwner() != island
                            || !island.pendingEntityUpdates.contains(tracker))
                            && !AsyncIslandPlayerTicks.releaseTrackingToMainLateLocked(
                            pending, island)) {
                        FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                                new IllegalStateException(
                                        "real-player late publication lost its admitted cadence: "
                                                + admittedCadenceLegsLocked(pending, tracker, island))));
                    }
                    if (pending.trackingReleasedToMainLate
                            && tracker.fabrolia$islandTrackingOwner() == island
                            && !pending.state.trackingPublication.matches(tracker, pending.owner)) {
                        AsyncIslandPlayerTicks.LATE_RELEASED_SUCCESSORS_ON_SOURCE.increment();
                    }
                    if (snapshot == null) snapshot = new IdentityHashMap<>();
                    snapshot.put(tracker, Boolean.TRUE);
                }
            }
        }
        return snapshot;
    }

    /** Diagnostic summary of every admitted-cadence leg; caller owns tracker (if any) and player state. */
    private static String admittedCadenceLegsLocked(
            AsyncIslandPlayerTicks.PendingLate pending,
            IslandTrackedEntityAccess tracker, IslandRegistry.PIsland island) {
        var binding = pending.state.trackingPublication;
        IslandRegistry.PIsland cadence = binding.cadenceOwner();
        IslandRegistry.PIsland trackerOwner = tracker == null ? null : tracker.fabrolia$islandTrackingOwner();
        return "player=" + pending.player.getScoreboardName()
                + " phase=" + pending.state.session.view().phase()
                + " liveTracker=" + (tracker != null && currentLivePlayerTrackerLocked(tracker, pending.player))
                + " trackerState=" + (tracker == null ? "none" : String.valueOf(tracker.fabrolia$islandTrackingState()))
                + " binding=" + (tracker != null && binding.matches(tracker, pending.owner))
                + " boundTracker=" + (binding.tracker() == null ? "none"
                : binding.tracker() == tracker ? "this" : "other")
                + " cadence=" + (cadence == null ? "none" : cadence == island ? "this" : "other")
                + " trackerOwner=" + (trackerOwner == null ? "none"
                : trackerOwner == island ? "this" : "other")
                + " member=" + (tracker != null && island.pendingEntityUpdates.contains(tracker))
                + " invalidated=" + pending.state.lifecycleInvalidated
                + " audited=" + pending.state.auditedLifecycleMutationPending
                + " hard=" + pending.state.hardLifecycleExitPending
                + " disconnect=" + pending.state.mainDisconnectPending
                + " deferredDisconnect=" + (pending.state.deferredPhysicalDisconnect != null)
                + " mainListenerMarker=" + (pending.mainListenerMarker != null)
                + " retiredGeneration=" + binding.retiredGeneration(pending.owner)
                + " sameLevel=" + (pending.player.level() == island.domainLevel())
                + " island=" + island.id;
    }

    /** True only for the exact queued EARLY_DONE token; caller owns its tracker. */
    private static boolean hasPendingRealPlayerBeforeLate(ServerPlayer player, IslandRegistry.PIsland island) {
        for (AsyncIslandPlayerTicks.PendingLate pending : island.pendingPlayerLate) {
            if (pending.player != player) continue;
            synchronized (pending.state) {
                if (pendingRealPlayerBeforeLateCurrentLocked(pending, island)) return true;
            }
        }
        return false;
    }

    /**
     * Publishes a real-player self tracker after listener physics while its {@code LATE_RUNNING}
     * permit is still live. Boundary crossings publish self/existing viewers without committing
     * cross-owner pairings, then transfer or hand off; explicit lifecycle cuts return HANDOFF
     * without replaying physics; unexplained authority loss returns INVALID.
     */
    static PostPhysicsResult publishPendingRealPlayerAfterPhysics(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        if (pending == null || island == null) return PostPhysicsResult.INVALID;
        IslandTrackedEntityAccess tracker = PLAYER_TRACKERS.get(IdentityKey.lookup(pending.player));
        if (tracker == null || tracker.fabrolia$trackedEntity() != pending.player) {
            return unavailablePostPhysicsTrackerResult(pending, island);
        }
        synchronized (tracker) {
            if (PLAYER_TRACKERS.get(IdentityKey.lookup(pending.player)) != tracker
                    || tracker.fabrolia$trackedEntity() != pending.player) {
                return unavailablePostPhysicsTrackerResult(pending, island);
            }
            synchronized (pending.state) {
                boolean immutableAuthority = pendingRealPlayerAfterPhysicsInvariantLocked(pending, island);
                boolean hardLifecycleCut = immutableAuthority && explicitPostPhysicsLifecycleCutLocked(pending);
                boolean handoffRequested = immutableAuthority && !hardLifecycleCut
                        && pending.state.lifecycleInvalidated;
                PostPhysicsAuthority authority = classifyPostPhysicsAuthority(
                        immutableAuthority, hardLifecycleCut,
                        !hardLifecycleCut && (handoffRequested
                                ? pendingRealPlayerAfterPhysicsPublicationCurrentLocked(pending, island)
                                : pendingRealPlayerAfterPhysicsCurrentLocked(pending, island)),
                        handoffRequested);
                int trackerState = tracker.fabrolia$islandTrackingState();
                IslandRegistry.PIsland trackerOwner = tracker.fabrolia$islandTrackingOwner();
                if (authority == PostPhysicsAuthority.HANDOFF_WITHOUT_PUBLICATION) {
                    return trackerState == IslandTrackedEntityAccess.TRACKING_ACTIVE
                            && trackerOwner == island
                            ? detachForPostPhysicsHandoffLocked(pending, tracker, true)
                            : PostPhysicsResult.HANDOFF;
                }
                if (authority == PostPhysicsAuthority.INVALID) return PostPhysicsResult.INVALID;
                if (trackerState != IslandTrackedEntityAccess.TRACKING_ACTIVE || trackerOwner != island) {
                    return PostPhysicsResult.INVALID;
                }
                RegionizedServer runtime = runtime(pending.player);
                if (runtime == null || !runtime.asyncActive) return PostPhysicsResult.INVALID;
                if (authority == PostPhysicsAuthority.PUBLISH_HANDOFF) {
                    if (!publishCrossOwnerStateUnderTrackerLock(tracker)) return PostPhysicsResult.INVALID;
                    RegionScheduler.runSuccessBodyIfHealthy(() ->
                            detachForPostPhysicsHandoffLocked(pending, tracker, false));
                    return PostPhysicsResult.HANDOFF;
                }
                IslandRegistry.PIsland current = runtime.islandOwnerOfChunk(pending.player.chunkPosition().pack());
                if (current != island) {
                    // Refresh self/committed viewers under the still-live source permit without
                    // committing cross-owner pairings, then hand off (null/retired) or transfer.
                    if (!publishCrossOwnerStateUnderTrackerLock(tracker)) return PostPhysicsResult.INVALID;
                    if (current == null || current.retired) {
                        RegionScheduler.runSuccessBodyIfHealthy(() ->
                                detachForPostPhysicsHandoffLocked(pending, tracker, false));
                        return PostPhysicsResult.HANDOFF;
                    }
                    RegionScheduler.runSuccessBodyIfHealthy(() -> attach(tracker, current));
                    return PostPhysicsResult.TRANSFERRED;
                }
                return publishAndPairUnderTrackerLock(tracker)
                        ? PostPhysicsResult.PUBLISHED : PostPhysicsResult.INVALID;
            }
        }
    }

    /** Missing/replaced trackers are containable only behind an explicit lifecycle cut. */
    private static PostPhysicsResult unavailablePostPhysicsTrackerResult(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        synchronized (pending.state) {
            boolean immutableAuthority = pendingRealPlayerAfterPhysicsInvariantLocked(pending, island);
            boolean hardLifecycleCut = immutableAuthority && explicitPostPhysicsLifecycleCutLocked(pending);
            PostPhysicsAuthority authority = classifyPostPhysicsAuthority(
                    immutableAuthority, hardLifecycleCut, false,
                    immutableAuthority && !hardLifecycleCut && pending.state.lifecycleInvalidated);
            return authority == PostPhysicsAuthority.HANDOFF_WITHOUT_PUBLICATION
                    ? PostPhysicsResult.HANDOFF : PostPhysicsResult.INVALID;
        }
    }

    /**
     * Immutable token violation -> INVALID; explicit cut -> HANDOFF_WITHOUT_PUBLICATION; else require live authority.
     */
    static PostPhysicsAuthority classifyPostPhysicsAuthority(
            boolean immutableAuthority, boolean hardLifecycleCut,
            boolean mutableLiveAuthority, boolean handoffRequested) {
        if (!immutableAuthority) return PostPhysicsAuthority.INVALID;
        if (hardLifecycleCut) return PostPhysicsAuthority.HANDOFF_WITHOUT_PUBLICATION;
        if (!mutableLiveAuthority) return PostPhysicsAuthority.INVALID;
        return handoffRequested ? PostPhysicsAuthority.PUBLISH_HANDOFF : PostPhysicsAuthority.LIVE;
    }

    /** Publishes the route shield before detaching cadence; caller owns tracker -> pending.state. */
    private static PostPhysicsResult detachForPostPhysicsHandoffLocked(
            AsyncIslandPlayerTicks.PendingLate pending,
            IslandTrackedEntityAccess tracker, boolean suppressPublication) {
        if (!Thread.holdsLock(tracker) || !Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("post-physics player containment without tracker -> state lock");
        }
        AsyncIslandPlayerTicks.handoffPostPhysicsTrackingGapLocked(pending, tracker, suppressPublication);
        detach(tracker);
        return PostPhysicsResult.HANDOFF;
    }

    private static boolean pendingRealPlayerBeforeLateCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        return AsyncIslandPlayerTicks.pendingRealPlayerBeforeLateInvariantLocked(pending, island);
    }

    /** Exact active LATE_RUNNING proof after listener.tick; caller owns pending.state. */
    private static boolean pendingRealPlayerAfterPhysicsCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        return pendingRealPlayerIdentityCurrentLocked(pending, island)
                && pending.state.session.isRunningRealLate(pending.permit);
    }

    /** Mutable live proof which tolerates only the soft handoff flag. */
    private static boolean pendingRealPlayerAfterPhysicsPublicationCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        return pendingRealPlayerAfterPhysicsPublicationIdentityCurrentLocked(pending, island)
                && pending.state.session.isRunningRealLate(pending.permit);
    }

    /** Same live proof before the late listener tick for a soft cut; caller owns pending.state. */
    static boolean pendingRealPlayerSoftLateLiveLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        return pendingRealPlayerAfterPhysicsPublicationIdentityCurrentLocked(pending, island);
    }

    private static boolean pendingRealPlayerAfterPhysicsPublicationIdentityCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        boolean auditedEpochAdvance = pending != null
                && pending.state.auditedLifecycleMutationPending
                && !pending.state.hardLifecycleExitPending;
        return pendingRealPlayerIdentityCurrentLocked(pending, island, true, auditedEpochAdvance);
    }

    /** Immutable source-turn proof excluding fields that lifecycle code may mutate inside listener.tick. */
    private static boolean pendingRealPlayerAfterPhysicsInvariantLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        if (pending == null || island == null || !Thread.holdsLock(pending.state)
                || pending.player == null || pending.listener == null
                || pending.state.listenerGate != pending.listener
                || !pending.matchesSourceOwnerLocked(island)
                || !pending.state.session.isRunningRealLate(pending.permit)) {
            return false;
        }
        return pending.listener instanceof AsyncIslandListenerAccess listenerAccess
                && listenerAccess.fabrolia$asyncIslandPlayerState() == pending.state;
    }

    /** Explicit in-body lifecycle cut; absence never hides corruption. */
    private static boolean explicitPostPhysicsLifecycleCutLocked(
            AsyncIslandPlayerTicks.PendingLate pending) {
        if (!Thread.holdsLock(pending.state)) {
            throw new IllegalStateException("post-physics containment decision without player-state lock");
        }
        return pending.state.hardLifecycleExitPending
                || pending.state.mainDisconnectPending
                || pending.player.getRemovalReason() != null
                || pending.player.isChangingDimension()
                || pending.player.hasDisconnected();
    }

    private static boolean pendingRealPlayerIdentityCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island) {
        return pendingRealPlayerIdentityCurrentLocked(pending, island, false, false);
    }

    /** Full mutable proof; only audited soft mutations may relax exact epoch equality. */
    private static boolean pendingRealPlayerIdentityCurrentLocked(
            AsyncIslandPlayerTicks.PendingLate pending, IslandRegistry.PIsland island,
            boolean allowHandoffRequest, boolean allowAuditedLifecycleEpochAdvance) {
        if (pending == null || island == null || island.retired
                || !Thread.holdsLock(pending.state)
                || pending.player == null || pending.listener == null
                || pending.player.connection != pending.listener
                || pending.listener.player != pending.player
                || (pending.player.isRemoved()
                && (!allowAuditedLifecycleEpochAdvance || pending.player.getRemovalReason() != null))
                || pending.player.isChangingDimension()
                || pending.player.hasDisconnected()
                || !pending.listener.hasClientLoaded()
                || pending.state.listenerGate != pending.listener
                || !pending.state.eligible
                || !allowHandoffRequest && pending.state.lifecycleInvalidated
                || pending.state.mainDisconnectPending
                || !pending.matchesSourceOwnerLocked(island)) return false;
        if (!(pending.listener instanceof AsyncIslandListenerAccess listenerAccess)
                || listenerAccess.fabrolia$asyncIslandPlayerState() != pending.state) return false;
        if (pending.player.level() != island.domainLevel()
                || !(pending.player instanceof PlayerTickPhaseStamp stamp)) return false;
        long currentLifecycle = stamp.fabrolia$playerLifecycleEpoch();
        if (!AsyncIslandPlayerTicks.lifecycleEpochMatchesPendingAuthority(
                currentLifecycle, pending.owner.lifecycleEpoch(),
                allowAuditedLifecycleEpochAdvance)) return false;
        return (!allowAuditedLifecycleEpochAdvance
                || pending.state.auditedLifecycleMutationPending
                && !pending.state.hardLifecycleExitPending)
                && AsyncIslandPlayerTicks.supportsIslandPlayerType(pending.player)
                && !AsyncIslandPlayerTicks.isCarpetFake(pending.player)
                && AsyncIslandPlayerTicks.shouldDeferTrackingPublication(pending.player, island);
    }

    private static boolean publishAndPairUnderTrackerLock(IslandTrackedEntityAccess tracker) {
        return publishAndPairUnderTrackerLock(tracker, null);
    }

    private static boolean publishAndPairUnderTrackerLock(
            IslandTrackedEntityAccess tracker, MainTrackingTask continuation) {
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("island entity publication without tracker lock");
        }
        return publishAndPairHeld(tracker, continuation);
    }

    /** Caller holds {@code tracker}'s monitor (verified in IslandEntityTrackingWiringTest). */
    private static boolean publishAndPairHeld(
            IslandTrackedEntityAccess tracker, MainTrackingTask continuation) {
        if (continuation != null ? continuation.deferToArrivalLocked()
                : deferPendingArrival(tracker, tracker.fabrolia$trackedEntity())) return false;
        boolean published = publishHeld(tracker);
        // Commit staged pairings even if publishHeld returned false (hard-clock duplicate already
        // refreshed ServerEntity's cache this tick), then reconcile detached Main cadence.
        if (tracker.fabrolia$hasPendingIslandPairings()) {
            RegionScheduler.runSuccessBodyIfHealthy(tracker::fabrolia$commitIslandPairings);
        }
        finishMainPublication(tracker);
        return published;
    }

    /** Marks post-physics crossing re-entry as island-authenticated so Main hard-clock dedupe skips it. */
    private static boolean publishCrossOwnerStateUnderTrackerLock(IslandTrackedEntityAccess tracker) {
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("cross-owner player publication without tracker lock");
        }
        TrackingScope scope = scope();
        if (scope.crossing != null) {
            throw new IllegalStateException("nested post-physics crossing publication");
        }
        scope.crossing = tracker;
        Throwable failure = null;
        boolean published = false;
        try {
            published = publishUnderTrackerLock(tracker);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        scope.crossing = null;
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return published;
    }

    /** Caller owns the exact tracker monitor (and PlayerState for players). */
    private static boolean publishUnderTrackerLock(IslandTrackedEntityAccess tracker) {
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("island entity publication without tracker lock");
        }
        return publishHeld(tracker);
    }

    private static boolean publishHeld(IslandTrackedEntityAccess tracker) {
        TrackingScope scope = scope();
        if (scope.publishing != null) throw new IllegalStateException("nested island entity publication");
        scope.publishing = tracker;
        Throwable failure = null;
        boolean published = false;
        try {
            published = RegionScheduler.callSuccessBooleanIfHealthy(IslandEntityTracking::sendPublishing);
        } catch (Throwable thrown) {
            // Select W before clearing scope.publishing or releasing tracker ownership.
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        scope.publishing = null;
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        return published;
    }

    /** Non-capturing body for {@link #publishHeld} to avoid per-tracker lambda allocation. */
    private static boolean sendPublishing() {
        return scope().publishing.fabrolia$sendIslandChanges();
    }

    private static RegionizedServer runtime(Entity entity) {
        if (entity == null || !(entity.level() instanceof ServerLevel level)) return null;
        // An admitted unit pins its registered level; cross-level calls still resolve via RegionScheduler.
        if (Thread.currentThread() instanceof RegionWorkerThread worker && worker.currentDomain != null) {
            RegionizedServer local = worker.unitRuntime;
            if (local != null && local.level == level && RegionScheduler.isActive()) return local;
        }
        return RegionScheduler.forLevel(level);
    }

    private static IslandRegistry.PIsland currentOwner(RegionizedServer runtime, Entity entity) {
        return runtime == null || entity == null ? null
                : runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
    }

    private static boolean eligibleNonPlayer(Entity entity, IslandRegistry.PIsland island) {
        if (!islandCompatibleNonPlayer(entity, island)) return false;
        Entity root = entity.getRootVehicle();
        return !portalDeparturePending(root)
                && !portalDeparturePending(entity)
                && entity.level() instanceof ServerLevel level
                && level.getChunkSource().chunkMap.getDistanceManager()
                        .inEntityTickingRange(entity.chunkPosition().pack());
    }

    /** True when the island tail may commit staged membership (in ticking range, or normal ticking). */
    private static boolean membershipIslandOwned(Entity entity, IslandRegistry.PIsland island) {
        if (!islandCompatibleNonPlayer(entity, island)
                || portalDeparturePending(entity.getRootVehicle())
                || portalDeparturePending(entity)
                || !(entity.level() instanceof ServerLevel level)) return false;
        return level.getChunkSource().chunkMap.getDistanceManager()
                .inEntityTickingRange(entity.chunkPosition().pack())
                || level.getServer().tickRateManager().runsNormally();
    }

    /** Stable class/root envelope, excluding only temporary portal/DM cuts. */
    private static boolean islandCompatibleNonPlayer(Entity entity, IslandRegistry.PIsland island) {
        if (island == null || island.retired || entity == null || entity.isRemoved()
                || mainOwnedEntityType(entity)) return false;
        Entity root = entity.getRootVehicle();
        return !ParallelProcessor.requiresMainThread(root)
                && (root == entity || !ParallelProcessor.requiresMainThread(entity));
    }

    private static boolean portalDeparturePending(Entity entity) {
        return entity instanceof ParallelProcessor.TickGuard guard && guard.fabrolia$isPortalPending();
    }

    private static boolean arrivalPending(Entity entity) {
        // Global zero check skips per-entity lease loads when no tail-mode arrival exists.
        return EntityTickLease.anyArrivalPending()
                && entity instanceof ParallelProcessor.TickGuard guard
                && guard.fabrolia$tickLease().isArrivalPending();
    }

    private static boolean deferPendingArrival(IslandTrackedEntityAccess tracker, Entity entity) {
        if (!arrivalPending(entity)) return false;
        scheduleMainPublication(tracker);
        return true;
    }

    private static boolean physicalMain(Entity entity) {
        return entity != null && entity.level() instanceof ServerLevel level
                && RegionalPlayerEntityTicksV2.isPhysicalServerThread(level.getServer());
    }

    /** Active async worlds permit Main publication only inside the owner claim. */
    private static Route mainRouteOrSchedule(
            IslandTrackedEntityAccess tracker, Entity entity, RegionizedServer runtime) {
        if (runtime == null || !runtime.asyncActive) return Route.MAIN;
        if (physicalMain(entity)) {
            IslandRegistry.PIsland owner = runtime.islandOwnerOfChunk(entity.chunkPosition().pack());
            if (owner == null || runtime.currentThreadHoldsAllClaims()
                    || IslandCommands.mainHolds(owner)) return Route.MAIN;
        }
        scheduleMainPublication(tracker);
        return Route.DROP;
    }

    private static boolean mainOwnedEntityType(Entity entity) {
        // WitherBoss mutates Main-owned BossEvent on startSeenByPlayer; EnderDragon parts use a shared index.
        return entity instanceof WitherBoss || entity instanceof EnderDragon;
    }

    /** Main-only simulation/compatibility envelopes need a bounded Main clock. */
    private static boolean requiresPersistentMainPublisher(Entity entity) {
        if (entity == null) return false;
        if (mainOwnedEntityType(entity)) return true;
        if (entity instanceof ServerPlayer player) {
            if (player.isRemoved() || player.hasDisconnected()) return false;
            if (AsyncIslandPlayerTicks.supportsIslandPlayerType(player)
                    && AsyncIslandPlayerTicks.hasAttachedOwner(player)) return false;
            if (!AsyncIslandPlayerTicks.supportsIslandPlayerType(player)) return true;
            RegionizedServer runtime = runtime(entity);
            IslandRegistry.PIsland owner = currentOwner(runtime, entity);
            return runtime != null && runtime.asyncActive
                    && !AsyncIslandPlayerTicks.shouldDeferTrackingPublication(player, owner);
        }
        Entity root = entity.getRootVehicle();
        return ParallelProcessor.requiresMainThread(root)
                || root != entity && ParallelProcessor.requiresMainThread(entity);
    }

    private static boolean persistentMainClockEligible(Entity entity, RegionizedServer runtime) {
        return requiresPersistentMainPublisher(entity)
                && runtime != null && runtime.asyncActive
                && entity != null && !entity.isRemoved()
                && entity.level() instanceof ServerLevel level
                && level.getChunkSource().chunkMap.getDistanceManager()
                        .inEntityTickingRange(entity.chunkPosition().pack());
    }

    /**
     * Fast path for physical Main's {@code ChunkMap.sendEntityChanges}: true when {@link #route}
     * would return ISLAND with a no-op re-attach (owner field names an island whose cadence set
     * holds the tracker under the monitor).
     */
    public static boolean islandPublishesForMainPass(IslandTrackedEntityAccess tracker, Entity entity) {
        if (entity == null || entity instanceof ServerPlayer || !physicalMain(entity)) return false;
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) {
                return false;
            }
            IslandRegistry.PIsland owner = tracker.fabrolia$islandTrackingOwner();
            return owner != null && ownerKeepsPublication(owner, entity);
        }
    }

    /**
     * Lock-free {@link #islandPublishesForMainPass} for the range-read wrapper: caller reads
     * volatile owner, then volatile state. Safe on physical Main because off-Main writes set a
     * non-player's owner at most once (or null first), state only transitions ACTIVE -> RETIRED,
     * and the owner's flush revalidates under the monitor every tick.
     */
    public static boolean ownerPublishesForMainPass(
            IslandRegistry.PIsland owner, int stateReadAfterOwner, Entity entity) {
        return stateReadAfterOwner == IslandTrackedEntityAccess.TRACKING_ACTIVE
                && entity != null && !(entity instanceof ServerPlayer) && physicalMain(entity)
                && ownerKeepsPublication(owner, entity);
    }

    /** Both checks' entity half: route would re-attach {@code owner}, which publishes. */
    private static boolean ownerKeepsPublication(IslandRegistry.PIsland owner, Entity entity) {
        if (arrivalPending(entity)) return false;
        RegionizedServer runtime = runtime(entity);
        return runtime != null && runtime.asyncActive
                && !runtime.trackingTopologyTransitionOpenOnMain()
                && runtime.islandOwnerOfChunk(entity.chunkPosition().pack()) == owner
                && eligibleNonPlayer(entity, owner);
    }

    /** Publish while Main still holds the claim of the turns. A separate drain can trail physics by several turns. */
    static void publishAfterMainTick(ServerLevel level, Entity entity) {
        if (entity.level() != level || entity.isRemoved() || portalDeparturePending(entity)) return;
        RegionizedServer runtime = runtime(entity);
        if (runtime == null || !runtime.asyncActive) return;
        IslandRegistry.PIsland owner = currentOwner(runtime, entity);
        if (owner != null && !NavRecompute.currentThreadOwns(runtime, owner)) return;
        if (!(entity instanceof ServerPlayer) && requiresPersistentMainPublisher(entity)
                && level.getChunkSource().chunkMap instanceof TrackedEntityMapAccess trackers
                && trackers.fabrolia$trackerOf(entity) instanceof IslandTrackedEntityAccess tracker
                && tracker.fabrolia$trackedEntity() == entity) {
            tracker.fabrolia$sendIslandChanges();
        }
        for (Entity passenger : entity.getPassengers()) publishAfterMainTick(level, passenger);
    }

    /** Called under the exact tracker monitor immediately before original sendChanges. */
    public static boolean beginMainPublication(Object synchronizer, Entity entity) {
        if (!(synchronizer instanceof IslandTrackedEntityAccess tracker)) return true;
        // Post-physics crossing is island-authenticated; bypass Main hard-clock dedupe.
        if (scope().crossing == tracker) return true;
        RegionizedServer runtime = runtime(entity);
        if (runtime == null || !runtime.asyncActive || !requiresPersistentMainPublisher(entity)) return true;
        return entity.level() instanceof ServerLevel level
                && tracker.fabrolia$tryBeginMainTrackingPublication(level.getServer().getTickCount());
    }

    /** Terminal no-op for duplicate hard-clock Main callers (never replay at tick+1). */
    public static void deferDuplicateMainPublication(Object synchronizer) {
    }

    /** Called after a physical-Main sendChanges refresh under tracker lock. */
    public static void commitPendingPairingsAfterMain(Object synchronizer) {
        if (!(synchronizer instanceof IslandTrackedEntityAccess tracker)
                || !tracker.fabrolia$hasPendingIslandPairings()) return;
        if (scope().publishing == tracker
                || tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
            return;
        }
        RegionScheduler.runSuccessBodyIfHealthy(tracker::fabrolia$commitIslandPairings);
    }

    /** Maintains/stops the bounded cadence token after a successful Main send. */
    public static void finishMainPublication(Object synchronizer) {
        if (!(synchronizer instanceof IslandTrackedEntityAccess tracker)) return;
        if (scope().crossing == tracker) return;
        if (!requiresPersistentMainPublisher(tracker.fabrolia$trackedEntity())) return;
        RegionScheduler.runSuccessBodyIfHealthy(() -> finishMainPublicationEntered(tracker));
    }

    /** Already admitted success-only state transition; never called after peer W. */
    private static void finishMainPublicationEntered(IslandTrackedEntityAccess tracker) {
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) return;
            Entity entity = tracker.fabrolia$trackedEntity();
            if (!requiresPersistentMainPublisher(entity)) return;
            if (!tracker.fabrolia$hasIslandTrackingViewers()
                    && !tracker.fabrolia$hasPendingIslandPairings()) {
                detach(tracker);
                return;
            }
            RegionizedServer runtime = runtime(entity);
            IslandRegistry.PIsland owner = currentOwner(runtime, entity);
            if (runtime != null && runtime.asyncActive && owner != null && !owner.retired
                    && (tracker.fabrolia$hasPendingIslandPairings()
                    || persistentMainClockEligible(entity, runtime))) {
                attach(tracker, owner);
            } else if (!tracker.fabrolia$hasPendingIslandPairings()) {
                detach(tracker);
            }
        }
    }

    /** Topology OFF/gap transition is quiescent and may finish on Main now. */
    private static void fallbackPendingPairingsOnMain(IslandTrackedEntityAccess tracker) {
        synchronized (tracker) {
            if (!tracker.fabrolia$hasPendingIslandPairings()
                    || tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                return;
            }
            if (handoffMainPublicationToActiveOwnerLocked(tracker, tracker.fabrolia$trackedEntity())) return;
            publishAndPairUnderTrackerLock(tracker);
        }
    }

    /** Topology-gap publications settled without a body after a level change during the claim wait. */
    static final LongAdder TOPOLOGY_GAP_LEVEL_SETTLES = new LongAdder();

    /** Physical-Main successor of an A5 topology-gap close; never executes a player entity body. */
    static void finishTopologyGapPublicationOnMain(AsyncIslandPlayerTicks.TrackingTopologyGap receipt) {
        if (receipt == null) {
            throw new IllegalStateException("topology-gap publication lost its receipt");
        }
        ServerPlayer player = receipt.player();
        IslandTrackedEntityAccess tracker = receipt.tracker();
        if (!physicalMain(player)) {
            throw new IllegalStateException("topology-gap publication entered off physical Main");
        }
        net.minecraft.world.level.Level level = player.level();
        RegionScheduler.runWithMainEntityClaim(player, () -> {
            synchronized (tracker) {
                if (AsyncIslandPlayerTicks.suppressTrackingTopologyGapIfRequired(receipt)) return;
                Boolean publicationOwed = AsyncIslandPlayerTicks.trackingTopologyGapPublicationIfReady(receipt);
                if (publicationOwed == null) return;
                if (!currentLivePlayerTrackerLocked(tracker, player)
                        || tracker.fabrolia$islandTrackingOwner() != null) {
                    throw new IllegalStateException(
                            "topology-gap publication lost its detached live tracker");
                }
                boolean published = publicationOwed && publishUnderTrackerLock(tracker);
                if (publicationOwed && (published || tracker.fabrolia$hasPendingIslandPairings())) {
                    RegionScheduler.runSuccessBodyIfHealthy(tracker::fabrolia$commitIslandPairings);
                }
                AsyncIslandPlayerTicks.completeTrackingTopologyGap(receipt, publicationOwed);
            }
        }, () -> topologyGapPublicationLeftLevel(receipt, level));
    }

    /**
     * Settles the claim without a body if a routed body moved the player to another level while
     * waiting, retiring this receipt's old-level tracker; any other state keeps fail-stop.
     */
    private static boolean topologyGapPublicationLeftLevel(
            AsyncIslandPlayerTicks.TrackingTopologyGap receipt, net.minecraft.world.level.Level level) {
        if (receipt.player().level() == level) return false;
        IslandTrackedEntityAccess tracker = receipt.tracker();
        synchronized (tracker) {
            if (!AsyncIslandPlayerTicks.trackingTopologyGapRetiredLocked(receipt)) return false;
        }
        TOPOLOGY_GAP_LEVEL_SETTLES.increment();
        return true;
    }

    /** Schedules a physical-Main publication required by ownership/topology. */
    private static void scheduleMainPublication(IslandTrackedEntityAccess tracker) {
        if (tracker == null) return;
        RegionScheduler.throwWorkerFailureIfAny();
        long scheduleToken = tracker.fabrolia$tryScheduleMainTracking();
        if (scheduleToken == 0L) return;
        MainPublicationReceipt receipt = null;
        MainTrackingTask task = null;
        boolean tokenReleased = false;
        try {
            RegionScheduler.throwWorkerFailureIfAny();
            Entity entity = tracker.fabrolia$trackedEntity();
            if (entity == null || !(entity.level() instanceof ServerLevel level)) {
                tracker.fabrolia$finishMainTrackingSchedule(scheduleToken);
                tokenReleased = true;
                return;
            }
            receipt = new MainPublicationReceipt();
            task = new MainTrackingTask(tracker, entity, level, scheduleToken, receipt);
            if (!NetherPortalPlayerAccess.deferArrivalPublication(entity, task)) {
                task.publish();
            }
            MainPublicationReceipt commitReceipt = receipt;
            RegionScheduler.commitSuccessIfHealthy(commitReceipt::accept);
        } catch (Throwable schedulingFailure) {
            // Publish failure before releasing the token so an already-enqueued task only cleans up.
            Throwable primary = RegionScheduler.publishFatalAndSelectWinner(schedulingFailure);
            if (receipt != null) receipt.cancel();
            if (!tokenReleased) {
                try {
                    synchronized (tracker) {
                        if (task != null) task.releaseScheduleTokenLocked();
                        else tracker.fabrolia$finishMainTrackingSchedule(scheduleToken);
                        tokenReleased = true;
                    }
                } catch (Throwable cleanupFailure) {
                    primary = FailStops.mergeFailure(primary, cleanupFailure);
                }
            }
            FailStops.<RuntimeException>rethrow(primary);
        }
    }

    /** Exact receipt for the scheduler's offer-then-throw ambiguity window. */
    private static final class MainPublicationReceipt {
        private static final int OFFERING = 0;
        private static final int ACCEPTED = 1;
        private static final int CANCELLED = 2;

        private final AtomicInteger state = new AtomicInteger(OFFERING);

        private boolean accept() {
            return state.compareAndSet(OFFERING, ACCEPTED);
        }

        private void cancel() {
            state.set(CANCELLED);
        }

        private boolean awaitAccepted() {
            int spins = 0;
            int observed;
            while ((observed = state.get()) == OFFERING) {
                if (spins++ < 64) Thread.onSpinWait();
                else LockSupport.parkNanos(this, 1_000L);
            }
            return observed == ACCEPTED;
        }
    }

    /** One exact continuation, held by either the scheduler or arrival settlement. */
    private static final class MainTrackingTask
            implements RegionScheduler.MainTrackingPublication,
            NetherPortalPlayerAccess.ArrivalPublication {
        private final IslandTrackedEntityAccess tracker;
        private final Entity entity;
        private final ServerLevel scheduledLevel;
        private final long scheduleToken;
        private final MainPublicationReceipt publication;
        private boolean arrivalHeldUnderTracker;
        private boolean scheduleReleasedUnderTracker;
        private long publishedNanos;

        private MainTrackingTask(IslandTrackedEntityAccess tracker, Entity entity,
                                 ServerLevel scheduledLevel, long scheduleToken,
                                 MainPublicationReceipt publication) {
            this.tracker = tracker;
            this.entity = entity;
            this.scheduledLevel = scheduledLevel;
            this.scheduleToken = scheduleToken;
            this.publication = publication;
        }

        @Override
        public IslandRegistry.PIsland claimOwner() {
            return RegionScheduler.mainClaimOwnerOf(entity);
        }

        @Override
        public long publishedNanos() {
            return publishedNanos;
        }

        @Override
        public void cancelUnrun() {
            cancel();
        }

        @Override
        public void publish() {
            try {
                MinecraftServer server = scheduledLevel.getServer();
                // Always enqueue for the island-bucketed Main drain; never execute inline.
                publishedNanos = System.nanoTime();
                RegionScheduler.publishMainTracking(server, this);
            } catch (Throwable thrown) {
                Throwable failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
                try {
                    cancel();
                } catch (Throwable cleanup) {
                    failure = FailStops.mergeFailure(failure, cleanup);
                }
                FailStops.<RuntimeException>rethrow(failure);
            }
        }

        @Override
        public void cancel() {
            publication.cancel();
            synchronized (tracker) {
                releaseScheduleTokenLocked();
            }
        }

        @Override
        public void run() {
            Throwable failure = null;
            try {
                if (!publication.awaitAccepted()) {
                    RegionScheduler.throwWorkerFailureIfAny();
                    synchronized (tracker) {
                        releaseScheduleTokenLocked();
                    }
                    return;
                }
                RegionScheduler.throwWorkerFailureIfAny();
                boolean completedWithoutClaim =
                        RegionScheduler.callSuccessBooleanIfHealthy(this::preflightWithoutMainClaim);
                if (!completedWithoutClaim) {
                    RegionScheduler.runWithMainEntityClaim(
                            entity, this::runClaimed, this::preflightWithoutMainClaim);
                }
            } catch (Throwable thrown) {
                failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
            }

            if (!scheduleReleasedUnderTracker && (failure != null || !arrivalHeldUnderTracker)) {
                try {
                    synchronized (tracker) {
                        releaseScheduleTokenLocked();
                    }
                } catch (Throwable cleanupFailure) {
                    if (failure == null) {
                        failure = RegionScheduler.publishFatalAndSelectWinner(cleanupFailure);
                    } else {
                        failure = FailStops.mergeFailure(failure, cleanupFailure);
                    }
                }
            }
            if (failure != null) FailStops.<RuntimeException>rethrow(failure);
        }

        /** Fast terminal check before blocking on an island claim; {@link #runClaimed()} revalidates. */
        private boolean preflightWithoutMainClaim() {
            synchronized (tracker) {
                arrivalHeldUnderTracker = false;
                if (scheduleReleasedUnderTracker) return true;
                if (entity.level() != scheduledLevel) {
                    releaseScheduleTokenLocked();
                    return true;
                }
                RegionizedServer runtime = runtime(entity);
                if (runtime != null) runtime.enterTrackingTopologyRouting();
                try {
                    return finishRetiredOrActiveOwnerLocked();
                } finally {
                    if (runtime != null) runtime.exitTrackingTopologyRouting();
                }
            }
        }

        private void runClaimed() {
            synchronized (tracker) {
                if (finishRetiredOrActiveOwnerLocked()) return;
                publishAndPairUnderTrackerLock(tracker, this);
                if (!arrivalHeldUnderTracker) releaseScheduleTokenLocked();
            }
        }

        private boolean finishRetiredOrActiveOwnerLocked() {
            if (!Thread.holdsLock(tracker)) {
                throw new IllegalStateException("Main tracking preflight without tracker lock");
            }
            if (scheduleReleasedUnderTracker) return true;
            if (entity.level() != scheduledLevel || entity.isRemoved()
                    || tracker.fabrolia$islandTrackingState() == IslandTrackedEntityAccess.TRACKING_RETIRED) {
                releaseScheduleTokenLocked();
                return true;
            }
            if (deferToArrivalLocked()) return true;
            if (!handoffMainPublicationToActiveOwnerLocked(tracker, entity)) return false;
            releaseScheduleTokenLocked();
            return true;
        }

        private boolean deferToArrivalLocked() {
            if (!NetherPortalPlayerAccess.deferArrivalPublication(entity, this)) return false;
            arrivalHeldUnderTracker = true;
            return true;
        }

        private void releaseScheduleTokenLocked() {
            if (!Thread.holdsLock(tracker)) {
                throw new IllegalStateException("Main tracking schedule release without tracker lock");
            }
            if (scheduleReleasedUnderTracker) return;
            tracker.fabrolia$finishMainTrackingSchedule(scheduleToken);
            scheduleReleasedUnderTracker = true;
        }
    }

    /** Pure read of the retained-disconnect shield for a self tracker; caller holds tracker lock. */
    private static boolean retainedDisconnectShielded(IslandTrackedEntityAccess tracker, Entity entity) {
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("retained-disconnect shield read without tracker lock");
        }
        if (!(entity instanceof ServerPlayer player)
                || !(player instanceof AsyncIslandPlayerAccess)
                || !AsyncIslandPlayerTicks.supportsIslandPlayerType(player)) return false;
        AsyncIslandPlayerTicks.PlayerState state = AsyncIslandPlayerTicks.state(player);
        if (state == null) return false;
        synchronized (state) {
            return AsyncIslandPlayerTicks.retainedDisconnectShieldsLocked(state, tracker);
        }
    }

    /** Stops a tracking call at the retained-disconnect shield and detaches cadence; caller holds tracker lock. */
    private static boolean stopForRetainedDisconnectLocked(IslandTrackedEntityAccess tracker, Entity entity) {
        if (!retainedDisconnectShielded(tracker, entity)) return false;
        detach(tracker);
        AsyncIslandPlayerTicks.RETAINED_DISCONNECT_SHIELD_STOPS.increment();
        return true;
    }

    /**
     * Keeps a queued Main obligation on its already-attached A5 island tail (or topology-carried
     * successor). Validation-only: a detached/gapped active owner is fatal; MAIN_FALLBACK returns false.
     */
    private static boolean handoffMainPublicationToActiveOwnerLocked(
            IslandTrackedEntityAccess tracker, Entity entity) {
        if (!(entity instanceof ServerPlayer player)
                || !AsyncIslandPlayerTicks.supportsIslandPlayerType(player)) return false;
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("active-owner Main publication handoff without tracker lock");
        }
        AsyncIslandPlayerTicks.PlayerState state = AsyncIslandPlayerTicks.state(player);
        synchronized (state) {
            if (state.trackingTopologyGap != null
                    && AsyncIslandPlayerTicks.ownsTrackingTopologyGap(player, tracker)) return true;
            if (AsyncIslandPlayerTicks.retainedDisconnectShieldsLocked(state, tracker)) {
                detach(tracker);
                AsyncIslandPlayerTicks.RETAINED_DISCONNECT_SHIELD_STOPS.increment();
                return true;
            }
            IslandPlayerTurnSession.OwnerStamp owner = state.session.ownerInPhase(
                    AsyncIslandPlayerTicks::isIslandListenerOwnedPhase);
            if (owner == null || owner.playerIdentity() != player
                    || owner.listenerIdentity() != player.connection
                    || owner.kind() != AsyncIslandPlayerTicks.classifyPlayer(player)) return false;
            boolean retainedDisconnect = state.mainDisconnectPending
                    && AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked(state);
            if (state.mainDisconnectPending && !retainedDisconnect) return false;
            if (state.trackingPublication.retiredGeneration(owner)
                    && currentLivePlayerTrackerLocked(tracker, player)) return false;
            RegionizedServer runtime = runtime(entity);
            IslandRegistry.PIsland cadence = tracker.fabrolia$islandTrackingOwner();
            RegionizedServer.TrackingTopologyTransitionReceipt transition =
                    runtime == null ? null : runtime.trackingTopologyTransitionReceipt();
            boolean exactGeneration = currentLivePlayerTrackerLocked(tracker, player)
                    && state.trackingPublication.matches(tracker, owner);
            boolean venueLive = runtime != null && (runtime.asyncActive || transition != null);
            try {
                if (!exactGeneration || !venueLive) {
                    throw new IllegalStateException(
                            "active A5 owner has no live tracker publication handoff");
                }
                boolean kept = state.trackingPublication.publicationCadence(
                        cadence, cadence != null && !cadence.retired,
                        cadence != null && cadence.pendingEntityUpdates.contains(tracker),
                        transition == null ? null : transition.cadences) != null;
                if (kept && retainedDisconnect) {
                    AsyncIslandPlayerTicks.RETAINED_DISCONNECT_ISLAND_KEEPS.increment();
                }
                return kept;
            } catch (Throwable failure) {
                FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
                return false;
            }
        }
    }

    public static void retire(IslandTrackedEntityAccess tracker) {
        if (tracker == null) return;
        synchronized (tracker) {
            synchronized (ARRIVAL_PAIRINGS) {
                ARRIVAL_PAIRINGS.remove(tracker);
            }
            unregisterPlayerTracker(tracker);
            detach(tracker);
        }
    }

    private static void attach(IslandTrackedEntityAccess tracker, IslandRegistry.PIsland island) {
        if (tracker == null || island == null || island.retired) return;
        synchronized (tracker) {
            if (tracker.fabrolia$islandTrackingState() != IslandTrackedEntityAccess.TRACKING_ACTIVE) return;
            if (tracker.fabrolia$trackedEntity() instanceof ServerPlayer player
                    && AsyncIslandPlayerTicks.supportsIslandPlayerType(player)) {
                AsyncIslandPlayerTicks.PlayerState state = AsyncIslandPlayerTicks.state(player);
                synchronized (state) {
                    IslandPlayerTurnSession.OwnerStamp owner = state.session.view().owner();
                    if (state.trackingPublication.matches(tracker, owner)) {
                        IslandRegistry.PIsland prior = tracker.fabrolia$islandTrackingOwner();
                        if (!currentLivePlayerTrackerLocked(tracker, player)
                                || prior == null || state.trackingPublication.cadenceOwner() != prior
                                || !prior.pendingEntityUpdates.contains(tracker)) {
                            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(
                                    new IllegalStateException("self-tracker carry lost its authorized cadence")));
                        }
                        attachCadence(tracker, island);
                        state.trackingPublication.carry(tracker, owner, prior, island);
                        return;
                    }
                }
            }
            attachCadence(tracker, island);
        }
    }

    /** Caller owns the tracker; player admission/carry publishes its binding in the same lock. */
    private static void attachCadence(IslandTrackedEntityAccess tracker, IslandRegistry.PIsland island) {
        if (!Thread.holdsLock(tracker)) {
            throw new IllegalStateException("tracker cadence mutation without tracker lock");
        }
        try {
            IslandRegistry.PIsland prior = tracker.fabrolia$islandTrackingOwner();
            if (prior != island) {
                if (prior != null) prior.pendingEntityUpdates.remove(tracker);
                tracker.fabrolia$setIslandTrackingOwner(island);
            }
            if (!island.pendingEntityUpdates.contains(tracker)) {
                island.pendingEntityUpdates.add(tracker);
            }
        } catch (Throwable failure) {
            FailStops.<RuntimeException>rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
        }
    }

    private static void detach(IslandTrackedEntityAccess tracker) {
        synchronized (tracker) {
            IslandRegistry.PIsland prior = tracker.fabrolia$islandTrackingOwner();
            if (prior != null) {
                prior.pendingEntityUpdates.remove(tracker);
                tracker.fabrolia$setIslandTrackingOwner(null);
            }
        }
    }
}
