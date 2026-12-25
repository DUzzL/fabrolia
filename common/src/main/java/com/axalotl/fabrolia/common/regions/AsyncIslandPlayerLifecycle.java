package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.ParallelProcessor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.IdentityHashMap;

/**
 * Lifecycle exclusion for A5-owned players.
 *
 * <p>Physical-Main writers take the global island fence before replacing, removing, teleporting, or changing
 * a player's ride topology (covering topology rebuilds between snapshot and mutation). Mutations from the
 * player's own island turn are reentrant and do not re-claim the island.
 */
final class AsyncIslandPlayerLifecycle {

    private AsyncIslandPlayerLifecycle() {}

    static Scope begin(RegionalPlayerEntityTicksV2.LifecycleMutationKind kind, Entity... roots) {
        if (kind == null) {
            throw new IllegalArgumentException("A5 lifecycle mutation kind is required");
        }
        boolean reservedRoot = false;
        if (roots != null) {
            for (Entity root : roots) {
                reservedRoot |= NetherPortalPlayerAccess.needsMetadataSettlement(root);
            }
        }
        if (!AsyncIslandPlayerTicks.enabledForAsync() && !reservedRoot) return Scope.NOOP;

        boolean tookFence = false;
        ArrayList<AsyncIslandPlayerTicks.LifecycleBodyToken> bodyTokens = null;
        int markedBodyCount = 0;
        Throwable failure = null;
        try {
            MinecraftServer currentServer = ParallelProcessor.getServer();
            boolean physicalMain = RegionalPlayerEntityTicksV2.isPhysicalServerThread(currentServer);
            // Sample ride topology only after any in-flight Nether transfer and its ordered metadata finish.
            if (reservedRoot && physicalMain && NetherPortalTransfers.currentTransfer() == null) {
                tookFence = IslandCommands.quiesceAllExcept(null);
                if (!tookFence && !IslandCommands.fenceWindowHeld()) {
                    throw new IllegalStateException("Nether lifecycle request lacks its Main fence");
                }
                NetherPortalPlayerAccess.drainMetadata();
            }
            IdentityHashMap<Entity, Boolean> explicitRoots = explicitRoots(roots);
            IdentityHashMap<Entity, Boolean> before = collect(roots);
            ArrayList<ServerPlayer> players = ownedPlayers(before);
            if (players.isEmpty() && !reservedRoot) return Scope.NOOP;
            MinecraftServer server = commonServer(players);
            if (server != null && server != currentServer) {
                throw new IllegalStateException("A5 lifecycle request crossed its server generation");
            }
            boolean ownerReentrant = true;
            for (ServerPlayer player : players) {
                if (!AsyncIslandPlayerTicks.ownsLifecycleMutation(player)) {
                    ownerReentrant = false;
                    break;
                }
            }
            if (!ownerReentrant && !physicalMain) {
                // Another island or foreign thread reached this player; hand the mutation to Main.
                if (IslandMainCall.besideMain()) return Scope.FOR_MAIN;
                throw new IllegalStateException(
                        "A5 player lifecycle mutation entered from neither physical Main nor the exact island owner");
            }
            if (!ownerReentrant && !tookFence) {
                tookFence = IslandCommands.quiesceAllExcept(null);
                if (!tookFence && !IslandCommands.fenceWindowHeld()) {
                    throw new IllegalStateException("A5 player lifecycle mutation could not establish its Main fence");
                }
                IdentityHashMap<Entity, Boolean> after = collect(roots);
                if (!sameIdentitySet(before, after)) {
                    throw new IllegalStateException("player ride topology changed before the A5 lifecycle fence");
                }
                players = ownedPlayers(after);
            }
            if (roots != null) {
                for (Entity root : roots) NetherPortalTransfers.cancelForLifecycle(root);
            }

            // Allocate every PlayerState token before arming depths so OOME or respawn still retires each armed token.
            bodyTokens = new ArrayList<>(players.size());
            for (ServerPlayer player : players) {
                bodyTokens.add(AsyncIslandPlayerTicks.prepareLifecycleMutationBody(player));
            }
            for (AsyncIslandPlayerTicks.LifecycleBodyToken token : bodyTokens) {
                AsyncIslandPlayerTicks.beginLifecycleMutationBody(token);
                markedBodyCount++;
            }
            for (ServerPlayer player : players) {
                RegionalPlayerEntityTicksV2.LifecycleMutationKind playerKind =
                        effectivePlayerMutationKind(kind, explicitRoots.containsKey(player));
                // Publish ingress handoff gate first so Netty stays on the old FIFO until Main closes it.
                AsyncIslandPlayerTicks.invalidateForLifecycleMutation(player, playerKind);
                ((PlayerTickPhaseStamp) player).fabrolia$bumpPlayerLifecycleEpoch();
            }
            return new Scope(tookFence, bodyTokens, markedBodyCount);
        } catch (Throwable thrown) {
            // Publish fatal winner before rolling back fence/tokens so workers cannot observe partial cleanup.
            failure = AsyncIslandPlayerTicks.publishFatalFailure(thrown);
        }

        if (tookFence) {
            try {
                IslandCommands.releaseAllExcept();
            } catch (Throwable cleanup) {
                failure = AsyncIslandPlayerTicks.publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
        }
        failure = finishMarkedBodies(bodyTokens, markedBodyCount, failure);
        FailStops.rethrow(failure);
        return Scope.NOOP;
    }

    private static MinecraftServer commonServer(ArrayList<ServerPlayer> players) {
        MinecraftServer server = null;
        for (ServerPlayer player : players) {
            MinecraftServer candidate = player.level().getServer();
            if (candidate == null) continue;
            if (server != null && server != candidate) {
                throw new IllegalStateException("one player lifecycle mutation spans different MinecraftServer instances");
            }
            server = candidate;
        }
        return server;
    }

    private static IdentityHashMap<Entity, Boolean> collect(Entity... roots) {
        IdentityHashMap<Entity, Boolean> found = new IdentityHashMap<>();
        if (roots == null) return found;
        for (Entity root : roots) collectRideComponent(root, found);
        return found;
    }

    private static IdentityHashMap<Entity, Boolean> explicitRoots(Entity... roots) {
        IdentityHashMap<Entity, Boolean> found = new IdentityHashMap<>();
        if (roots == null) return found;
        for (Entity root : roots) {
            if (root != null) found.put(root, Boolean.TRUE);
        }
        return found;
    }

    /** Terminal/death reasons apply only to explicitly named player roots; bystanders get SOFT_HANDOFF. */
    static RegionalPlayerEntityTicksV2.LifecycleMutationKind effectivePlayerMutationKind(
            RegionalPlayerEntityTicksV2.LifecycleMutationKind requested, boolean explicitPlayerRoot) {
        return explicitPlayerRoot ? requested : RegionalPlayerEntityTicksV2.LifecycleMutationKind.SOFT_HANDOFF;
    }

    private static void collectRideComponent(Entity entity, IdentityHashMap<Entity, Boolean> found) {
        if (entity == null || found.put(entity, Boolean.TRUE) != null) return;
        collectRideComponent(entity.getVehicle(), found);
        for (Entity passenger : entity.getPassengers()) {
            collectRideComponent(passenger, found);
        }
    }

    /** Excludes ordinary MAIN players, except published camera followers whose ride state coordinates with Nether. */
    private static ArrayList<ServerPlayer> ownedPlayers(IdentityHashMap<Entity, Boolean> component) {
        ArrayList<ServerPlayer> result = new ArrayList<>();
        for (Entity entity : component.keySet()) {
            if (entity instanceof ServerPlayer player && participatesInLifecycle(player)) {
                result.add(player);
            }
        }
        return result;
    }

    static boolean participatesInLifecycle(ServerPlayer player) {
        return AsyncIslandPlayerTicks.hasAttachedOwner(player)
                || NetherPortalPlayerAccess.owns(player)
                || NetherPortalPlayerAccess.hasPublishedCamera(player)
                || NetherPortalPlayerAccess.requestForLifecycle(player) != null;
    }

    private static boolean sameIdentitySet(IdentityHashMap<Entity, Boolean> first,
                                           IdentityHashMap<Entity, Boolean> second) {
        if (first.size() != second.size()) return false;
        for (Entity entity : first.keySet()) {
            if (!second.containsKey(entity)) return false;
        }
        return true;
    }

    static final class Scope {
        private static final Scope NOOP = new Scope(false, new ArrayList<>(), 0);
        /** Holds nothing: the running thread may not make this mutation ({@link IslandMainCall}). */
        static final Scope FOR_MAIN = new Scope(false, new ArrayList<>(), 0);

        private final boolean releaseFence;
        private final ArrayList<AsyncIslandPlayerTicks.LifecycleBodyToken> bodyTokens;
        private final int markedBodyCount;
        private boolean closed;

        private Scope(boolean releaseFence, ArrayList<AsyncIslandPlayerTicks.LifecycleBodyToken> bodyTokens,
                      int markedBodyCount) {
            this.releaseFence = releaseFence;
            this.bodyTokens = bodyTokens;
            this.markedBodyCount = markedBodyCount;
        }

        Throwable finish(Throwable primary) {
            if (this == NOOP || this == FOR_MAIN) return primary;
            if (closed) {
                Throwable repeated = FailStops.mergeFailure(primary, new IllegalStateException(
                        "A5 player lifecycle scope closed twice"));
                return AsyncIslandPlayerTicks.publishFatalFailure(repeated);
            }
            closed = true;
            // Publish primary failure first so cleanup problems only attach as suppressed context.
            Throwable failure = primary == null ? null : AsyncIslandPlayerTicks.publishFatalFailure(primary);
            if (releaseFence) {
                try {
                    IslandCommands.releaseAllExcept();
                } catch (Throwable cleanup) {
                    failure = AsyncIslandPlayerTicks.publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
                }
            }
            // Retire tokens after body and fence release; publish all closers in one batch on success, cancel on
            // failure.
            return finishMarkedBodies(bodyTokens, markedBodyCount, failure);
        }
    }

    private static Throwable finishMarkedBodies(ArrayList<AsyncIslandPlayerTicks.LifecycleBodyToken> bodyTokens,
                                                int markedBodyCount, Throwable primary) {
        Throwable failure = primary;
        for (int index = markedBodyCount - 1; index >= 0; index--) {
            try {
                failure = AsyncIslandPlayerTicks.finishLifecycleMutationBody(bodyTokens.get(index), failure);
                if (failure != null) {
                    // Close global admission before touching the next token if retirement exposed the first failure.
                    failure = AsyncIslandPlayerTicks.publishFatalFailure(failure);
                }
            } catch (Throwable cleanup) {
                failure = AsyncIslandPlayerTicks.publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
            }
        }
        try {
            failure = AsyncIslandPlayerTicks.finishLifecycleHandoffPublications(bodyTokens, markedBodyCount, failure);
            return failure == null ? null : AsyncIslandPlayerTicks.publishFatalFailure(failure);
        } catch (Throwable cleanup) {
            return AsyncIslandPlayerTicks.publishFatalFailure(FailStops.mergeFailure(failure, cleanup));
        }
    }
}
