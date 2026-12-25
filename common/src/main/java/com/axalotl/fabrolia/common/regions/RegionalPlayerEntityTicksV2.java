package com.axalotl.fabrolia.common.regions;

import com.axalotl.fabrolia.common.config.FabroliaConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared player-tick runtime gate and server-tick phase marker.
 * {@link FabroliaConfig#enablePlayerTickActor} holds the saved preference; autonomous islands
 * consume the gate via {@link AsyncIslandPlayerTicks}, while synchronous mode ticks players on Main.
 */
public final class RegionalPlayerEntityTicksV2 {

    private RegionalPlayerEntityTicksV2() {}

    private static volatile boolean enabled;
    private static final AtomicReference<GlobalPhase> CURRENT = new AtomicReference<>();
    private static final GlobalPhase DISABLED_PHASE = new GlobalPhase();

    public static boolean enabled() {
        return enabled;
    }

    /** Physical-main authority is intentionally distinct from logical isSameThread(). */
    public static boolean isPhysicalServerThread(MinecraftServer server) {
        if (server == null) return false;
        return server.isSameThread();
    }

    public static boolean schedulerLifecycleTransitionAllowed(MinecraftServer server) {
        return isPhysicalServerThread(server) && CURRENT.get() == null;
    }

    // Server thread only: a reward function or mod callback in a player body must not split the phase from a worker.
    public static boolean setEnabled(MinecraftServer server, boolean value) {
        if (server != null && !isPhysicalServerThread(server)) return false;
        if (value && refusalReason(server) != null) return false;
        // Clear island sessions before publishing enabled=false so Netty keeps appending to the old FIFO until Main
        // closes it.
        quiesceIslandsAndClear(server, !value, () -> enabled = value);
        return true;
    }

    /** Hands island-owned players to Main while the server is frozen (/tick freeze, steps included). */
    public static void handOffPlayersWhileFrozen(MinecraftServer server) {
        if (!server.tickRateManager().isFrozen() || !AsyncIslandPlayerTicks.enabledForAsync()) return;
        if (AsyncIslandPlayerTicks.anyIslandOwnsPlayer(server)) quiesceIslandsAndClear(server, true, () -> {});
        AsyncIslandPlayerTicks.landFrozenHandoffs(server);
    }

    private static void quiesceIslandsAndClear(MinecraftServer server, boolean clear, Runnable publish) {
        ArrayList<RegionizedServer> quiesced = new ArrayList<>();
        Throwable failure = null;
        try {
            if (server != null && RegionScheduler.anyAsyncActive()) {
                for (RegionizedServer rs : RegionScheduler.allAsync()) {
                    if (rs.quiesceAllIslands()) quiesced.add(rs);
                }
            }
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                if (clear) {
                    for (RegionizedServer rs : RegionScheduler.allAsync()) AsyncIslandPlayerTicks.clearIslands(rs);
                }
                publish.run();
            });
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        for (int i = quiesced.size() - 1; i >= 0; i--) {
            try {
                failure = quiesced.get(i).releaseAllIslands(failure);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, cleanup));
            }
        }
        if (failure == null) {
            try {
                RegionScheduler.commitSuccessIfHealthy(() -> {});
            } catch (Throwable peerFailure) {
                failure = RegionScheduler.publishFatalAndSelectWinner(peerFailure);
            }
        }
        rethrow(failure);
    }

    /** Applies saved preference fail-closed after scheduler startup. */
    public static boolean applyConfiguredPreference(MinecraftServer server) {
        if (!isPhysicalServerThread(server)) return false;
        if (!FabroliaConfig.enablePlayerTickActor) {
            return setEnabled(server, false);
        }
        if (setEnabled(server, true)) return true;
        setEnabled(server, false);
        return false;
    }

    public static String refusalReason(MinecraftServer server) {
        if (server == null) return "server is unavailable";
        if (!isPhysicalServerThread(server)) {
            return "player-tick mode may only change on the physical server thread";
        }
        if (FabroliaConfig.disabled || !FabroliaConfig.enableRegionThreading
                || !RegionScheduler.isActive()) {
            return "region threading is not active";
        }
        return null;
    }

    public static String status(MinecraftServer server) {
        String refusal = refusalReason(server);
        String effective = enabled && refusal == null
                ? "effective"
                : enabled ? "requested but currently ineligible" : "inactive";
        boolean asyncVenue = RegionScheduler.anyAsyncActive();
        return (enabled ? "ON" : "off") + " (saved="
                + (FabroliaConfig.enablePlayerTickActor ? "on" : "off")
                + "; single runtime gate, " + effective
                + (asyncVenue
                    ? "; venue=autonomous island owner (real early+listener late; exact Carpet combined)"
                    : "; venue=physical main (synchronous region threading)")
                + (refusal == null ? "" : "; reason=" + refusal)
                + (asyncVenue
                    ? "; " + AsyncIslandPlayerTicks.status()
                    : "")
                + onlineEligibilityStatus(server) + ")";
    }

    private static String onlineEligibilityStatus(MinecraftServer server) {
        if (server == null) return "; eligibleOnline=0/0";
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        int eligible = 0;
        String firstRejected = null;
        for (ServerPlayer player : players) {
            String reason = onlinePlayerRefusal(server, player);
            if (reason == null) {
                eligible++;
            } else if (firstRejected == null) {
                firstRejected = player.getGameProfile().name() + ": " + reason;
            }
        }
        return "; eligibleOnline=" + eligible + "/" + players.size()
                + (firstRejected == null ? "" : "; firstRejected=" + firstRejected);
    }

    private static String onlinePlayerRefusal(MinecraftServer server, ServerPlayer player) {
        if (!RegionScheduler.anyAsyncActive()) {
            return "synchronous region threading ticks players on physical main";
        }
        if (player.level().getServer() != server) return "belongs to another server";
        RegionizedServer owner = RegionScheduler.forLevel(player.level());
        if (owner == null || !owner.asyncActive) return "level is not autonomous";
        IslandRegistry.PIsland island = owner.islandOwnerOfChunk(player.chunkPosition().pack());
        if (island == null) return "player chunk has no island owner";
        return AsyncIslandPlayerTicks.playerRefusal(player);
    }

    public static void beginServerTick(MinecraftServer server) {
        if (!isPhysicalServerThread(server)) {
            rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException(
                            "regional player phase began off the server thread")));
        }
        if (!CURRENT.compareAndSet(null, DISABLED_PHASE)) {
            rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException("regional player tick phase already open")));
        }
    }

    /** Final HB/assertion edge immediately before vanilla tickConnection. */
    public static void beforeConnections(MinecraftServer server) {
        if (!isPhysicalServerThread(server)) {
            throw new IllegalStateException(
                    "regional player connection barrier ran off main");
        }
        if (ClockTrace.ENABLED) ClockTrace.mainEdge("conn");
        PlayerTickOrder.beforeConnections(server);
        AsyncIslandPlayerTicks.awaitClosedPlayerTurns(server);
        AsyncIslandPlayerTicks.landBeforeConnections(server);
        GlobalPhase phase = CURRENT.get();
        if (phase == null) return;
        if (!CURRENT.compareAndSet(phase, null)) {
            rethrow(RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException(
                            "disabled player phase changed before connections")));
        }
    }

    public static Throwable finishServerTick() {
        GlobalPhase phase = CURRENT.get();
        if (phase == null) return null;
        return RegionScheduler.publishFatalAndSelectWinner(
                new IllegalStateException(
                        "disabled player phase survived tickChildren"));
    }

    public static Throwable abortServerTick() {
        GlobalPhase phase = CURRENT.get();
        if (phase == null) return null;
        if (!CURRENT.compareAndSet(phase, null)) {
            return RegionScheduler.publishFatalAndSelectWinner(
                    new IllegalStateException(
                            "disabled regional player phase changed during exceptional cleanup"));
        }
        return null;
    }

    public enum LifecycleMutationKind {
        /** Player stays live; completed physics still needs publication. */
        SOFT_HANDOFF,
        /** {@code ServerPlayer.die}: ordinary listener stage remains owed. */
        DEATH,
        /** Removes or replaces the player; old state becomes unpublishable. */
        HARD_EXIT
    }

    public static LifecycleLeaseScope beginLifecycleMutation(
            LifecycleMutationKind kind, Entity... roots) {
        if (kind == null) {
            throw new IllegalArgumentException("player lifecycle mutation kind is required");
        }
        if (!AsyncIslandPlayerTicks.enabledForAsync()) return LifecycleLeaseScope.NOOP;
        AsyncIslandPlayerLifecycle.Scope asyncScope =
                AsyncIslandPlayerLifecycle.begin(kind, roots);
        try {
            return LifecycleLeaseScope.async(asyncScope);
        } catch (Throwable wrapperFailure) {
            // begin() may already hold body depth, handoff closer and global fence; losing the scope strands them.
            Throwable failure = RegionScheduler.publishFatalAndSelectWinner(wrapperFailure);
            try {
                failure = asyncScope.finish(failure);
            } catch (Throwable cleanup) {
                failure = RegionScheduler.publishFatalAndSelectWinner(
                        FailStops.mergeFailureCapped(failure, cleanup));
            }
            rethrow(RegionScheduler.publishFatalAndSelectWinner(failure));
            return LifecycleLeaseScope.NOOP;
        }
    }

    public static final class LifecycleLeaseScope {
        private static final LifecycleLeaseScope NOOP = new LifecycleLeaseScope(null);

        private final AsyncIslandPlayerLifecycle.Scope asyncScope;

        private LifecycleLeaseScope(AsyncIslandPlayerLifecycle.Scope asyncScope) {
            this.asyncScope = asyncScope;
        }

        private static LifecycleLeaseScope async(AsyncIslandPlayerLifecycle.Scope scope) {
            return new LifecycleLeaseScope(scope);
        }

        public boolean belongsToMain() {
            return asyncScope == AsyncIslandPlayerLifecycle.Scope.FOR_MAIN;
        }

        public Throwable finish(Throwable primary) {
            if (asyncScope == null) return primary;
            Throwable failure = primary == null
                    ? null
                    : RegionScheduler.publishFatalAndSelectWinner(primary);
            try {
                return asyncScope.finish(failure);
            } catch (Throwable cleanup) {
                Throwable candidate = FailStops.mergeFailureCapped(failure, cleanup);
                return RegionScheduler.publishFatalAndSelectWinner(candidate);
            }
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** Allocation-free marker of an open tickChildren phase. */
    private static final class GlobalPhase {
    }
}
