package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.network.Connection;

import com.axalotl.fabrolia.common.parallelised.utils.PearlOwnerSessionAccess;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.concurrent.atomic.LongAdder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A player's departure into the configuration phase ({@code ServerGamePacketListenerImpl.switchToConfig}:
 * Fabric API reconfiguration, {@code /debugconfig config}) as one step on physical Main.
 *
 * <p>In vanilla nothing interleaves with {@code switchToConfig}: {@code removePlayerFromWorld} (whose
 * {@code ChunkMap.removeEntity} makes every tracker send its {@code remove_entities}), then
 * {@code StartConfiguration}, then the outbound protocol switch. A game packet after the switch is rejected
 * by the configuration encoder and closes the connection. So the whole body runs under the all-island fence,
 * and removals for the leaving viewer commit at once instead of being staged for an island's tail
 * ({@link #commitsRemovalNow}); those staged earlier are applied first. A disconnect needs neither: its
 * channel is closed.
 *
 * <p>A departure waits for the next post-tick boundary, and later exits of its listener stay behind it:
 * <ul>
 *   <li>For a player in an entered Nether transfer: until its metadata tail has drained
 *       ({@code NetherPortalPlayerAccess.deferReconfiguration}), then for one completed listener tick
 *       ({@link #noteTickOwed}). That tick sends the health, food and experience the teleport made due,
 *       which vanilla sends inside the same {@code doTick}. Deviation: the caller returns before the
 *       switch happened, so a command's feedback precedes {@code StartConfiguration}.</li>
 *   <li>Between the early and the late half of the player's island turn: until the late half closed.
 *       It would send block corrections and the listener tick after the switch.</li>
 *   <li>Requested on a region worker: handed to Main. Deviation: the rest of that island turn runs first,
 *       as if the request had come right after the player's tick.</li>
 * </ul>
 * A Carpet fake player owes no listener tick: its {@code tickPlayer} never runs.
 *
 * <p>No post-tick boundary comes at server stop: {@link #settleAtServerStop} settles everything first, and
 * nothing waits any more. A hook inside one player's removal may reconfigure another player; as in vanilla
 * that runs nested, under the fence already held.
 *
 * <p>A listener leaves once: a second request while the first one waits, or one after the accepted
 * disconnect, is dropped, as vanilla's player is no longer in the player list then. Residual: the second
 * command still reports success where vanilla would find no player.
 */
public final class ReconfigurationDeparture {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Reconfiguration");

    /** The listeners whose departure bodies this thread is running, innermost last (they can nest). */
    private static final ThreadLocal<ArrayList<ServerGamePacketListenerImpl>> LEAVING = new ThreadLocal<>();

    /**
     * Waiting departures in park order, each with the listener exits accepted after it (FIFO). Guarded by
     * itself, like the weak listener maps below.
     */
    private static final LinkedHashMap<ServerGamePacketListenerImpl, Parked> PARKED = new LinkedHashMap<>();
    /** Listeners whose next tick owes a Nether teleport's resend, with their tick count at the metadata tail. */
    private static final Map<ServerGamePacketListenerImpl, Integer> OWED = new WeakHashMap<>();
    /** Listeners with an accepted request whose body has not started yet. */
    private static final Map<ServerGamePacketListenerImpl, Boolean> REQUESTED = new WeakHashMap<>();
    /** Listeners whose {@code onDisconnect} was accepted: vanilla's player is gone. */
    private static final Map<ServerGamePacketListenerImpl, Boolean> DISCONNECTED = new WeakHashMap<>();
    /** Servers between {@link #settleAtServerStop} and {@link #forgetAtServerStop}: nothing parks. */
    private static final Map<MinecraftServer, Boolean> STOPPING = new WeakHashMap<>();

    /** Diagnostics: requests dropped because their listener was already leaving. */
    static final LongAdder DROPPED = new LongAdder();

    /** What a parked chain waits for. */
    enum Wait {
        /** One completed listener tick after a Nether teleport (or a closed connection). */
        OWED_TICK,
        /** The late half of the player's open island turn. */
        LATE_HALF,
        /** Main itself: the request came on a region worker. */
        MAIN
    }

    private static final class Parked {
        final MinecraftServer server;
        final Wait wait;
        /** The listener's tick count when parked; it has to change before an OWED_TICK chain runs. */
        final int tickCount;
        final ArrayDeque<Runnable> bodies = new ArrayDeque<>();

        Parked(MinecraftServer server, Wait wait, int tickCount) {
            this.server = server;
            this.wait = wait;
            this.tickCount = tickCount;
        }
    }

    /** Duck on {@code ServerGamePacketListenerImpl}. */
    public interface ListenerTicks {
        /** Vanilla's tick counter, advanced by every completed {@code tickPlayer}, published volatile. */
        int fabrolia$listenerTickCount();

        /** Whether the connection is still open (no further tick comes otherwise). */
        boolean fabrolia$listenerConnected();
    }

    private ReconfigurationDeparture() {}

    /**
     * Runs the {@code switchToConfig} body of {@code listener}'s player under the all-island fence, taken here
     * unless this thread holds it. It may be deferred, parked or dropped (see the class comment), and is
     * handed to Main by a region worker; any other thread fails.
     */
    public static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body) {
        run(server, listener, body, ReconfigurationDeparture::trackersOf);
    }

    /** With its tracker source, for tests. */
    static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body,
                    Function<MinecraftServer, List<IslandTrackedEntityAccess>> trackers) {
        depart(server, listener, body, trackers, false);
    }

    /** {@code accepted}: the re-entry of an admitted request. Every wait is checked again, admission is not. */
    private static void depart(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body,
                               Function<MinecraftServer, List<IslandTrackedEntityAccess>> trackers,
                               boolean accepted) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(body, "body");
        boolean main = RegionalPlayerEntityTicksV2.isPhysicalServerThread(server);
        if (!main && !RegionScheduler.isRegionWorker(Thread.currentThread())) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "player reconfiguration (switchToConfig) entered off physical Main"));
            return;
        }
        if (main && leaving(listener)) {
            // A hook inside this player's own departure asks again.
            drop(listener);
            return;
        }
        Runnable again = () -> depart(server, listener, body, trackers, true);
        if (!main) {
            // Admitted and parked in one step, so a disconnect accepted on Main either comes first (and this
            // request is dropped) or finds it parked and runs behind it.
            if (accepted) {
                enqueue(server, listener, again, Wait.MAIN);
            } else if (!admit(server, listener, again)) {
                return;
            }
            MainFallbackStats.HANDOFFS.increment("reconfiguration from a region worker");
            return;
        }
        if (!accepted && !admit(server, listener, null)) return;
        // A departure parked earlier still waits for this listener: keep the order.
        if (parkBehind(listener, again)) return;
        // Delivered again after the transfer's metadata tail; it then parks below.
        if (NetherPortalPlayerAccess.deferReconfiguration(listener, again)) return;
        if (owesTick(server, listener)) {
            park(server, listener, again);
            return;
        }
        ServerPlayer leaving = listener.player;
        boolean tookFence = false;
        boolean betweenHalves = false;
        Throwable failure = null;
        try {
            if (IslandCommands.requiresMainFence() && !IslandCommands.fenceWindowHeld()) {
                tookFence = IslandCommands.quiesceAllExcept(null);
                if (!tookFence && !IslandCommands.fenceWindowHeld()) {
                    throw new IllegalStateException(
                            "player reconfiguration could not establish its Main fence");
                }
                if (tookFence) MainFallbackStats.FENCES.increment("player reconfiguration");
            }
            // Asked under the fence: every unit it waited for has closed its turns. A late half still open
            // belongs to a unit parked for a routed body or was handed to Main's listener ingress. Both close
            // through Main, and the next post-tick boundary asks again under its own fence.
            betweenHalves = AsyncIslandPlayerTicks.lateHalfPending(listener);
            // The switch saves and removes the player like a logout.
            if (!betweenHalves && leaving instanceof PearlOwnerSessionAccess owner) {
                owner.fabrolia$pearlLandings().settle();
            }
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        }
        boolean stopping = betweenHalves && stopping(server);
        if (failure == null && !betweenHalves) failure = runBody(server, listener, leaving, body, trackers);
        if (tookFence) failure = IslandCommands.releaseAllExcept(failure);
        if (failure != null) {
            IslandCommands.publishAndPropagate(failure);
            return;
        }
        if (stopping) {
            // The late half cannot close any more, and its listener tick must not follow the switch. The
            // stop disconnects the client right after; every disconnect behind this departure still runs.
            LOGGER.warn("Reconfiguration of {} dropped at server stop: its island turn never closed",
                    leaving == null ? listener : leaving.getScoreboardName());
            drop(listener);
        } else if (betweenHalves) {
            enqueue(server, listener, again, Wait.LATE_HALF);
        }
    }

    /** The departure itself, under the fence (or with no island to fence). Returns the failure. */
    private static Throwable runBody(MinecraftServer server, ServerGamePacketListenerImpl listener,
                                     ServerPlayer leaving, Runnable body,
                                     Function<MinecraftServer, List<IslandTrackedEntityAccess>> trackers) {
        synchronized (PARKED) {
            REQUESTED.remove(listener);
        }
        Throwable failure = null;
        ArrayList<ServerGamePacketListenerImpl> scope = LEAVING.get();
        if (scope == null) {
            scope = new ArrayList<>(2);
            LEAVING.set(scope);
        }
        try {
            scope.add(listener);
            // Removals staged before the departure (a dimension change, a tracker leaving range, a respawn's
            // predecessor) would leave with an island tail after the switch, possibly in a level the body never
            // visits. Vanilla sent them when they happened, so they go out ahead of the body's packets.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (IslandTrackedEntityAccess tracker : trackers.apply(server)) {
                    tracker.fabrolia$commitStagedPairingNow(leaving);
                }
            });
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            scope.remove(scope.size() - 1);
            if (scope.isEmpty()) LEAVING.remove();
        }
        return failure;
    }

    /**
     * Admits a new request, or drops it (false) when the listener's disconnect was accepted or another
     * request waits. {@code handOff}, a region worker's request, is parked under the same monitor.
     */
    private static boolean admit(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable handOff) {
        // Read before the leaf monitor: they take the player's state lock. A disconnect accepted after this
        // read marks DISCONNECTED under the monitor before it runs.
        boolean disconnected = AsyncIslandPlayerTicks.disconnectPending(listener)
                || NetherPortalPlayerAccess.disconnectDeferred(listener);
        synchronized (PARKED) {
            if (!disconnected && !DISCONNECTED.containsKey(listener)
                    && REQUESTED.putIfAbsent(listener, Boolean.TRUE) == null) {
                if (handOff != null) enqueueLocked(server, listener, handOff, Wait.MAIN);
                return true;
            }
        }
        DROPPED.increment();
        return false;
    }

    /** An accepted request that will not run; the listener may ask again. */
    private static void drop(ServerGamePacketListenerImpl listener) {
        synchronized (PARKED) {
            REQUESTED.remove(listener);
        }
        DROPPED.increment();
    }

    private static boolean stopping(MinecraftServer server) {
        synchronized (PARKED) {
            return STOPPING.containsKey(server);
        }
    }

    /**
     * Physical Main, at a Nether transfer's metadata tail: the teleport ran outside the player's tick, so the
     * next listener tick owes the health, food and experience resend of vanilla's {@code doTick}.
     */
    public static void noteTickOwed(ServerGamePacketListenerImpl listener) {
        if (listener == null) return;
        // Its listener's tickPlayer never runs: the owed tick would never come.
        if (AsyncIslandPlayerTicks.isCarpetFake(listener.player)) return;
        int tickCount = ((ListenerTicks) listener).fabrolia$listenerTickCount();
        synchronized (PARKED) {
            OWED.put(listener, tickCount);
        }
    }

    /**
     * Whether {@code listener}'s owed tick is still to come. A closed connection, an accepted disconnect (the
     * channel may still report open) or a stopping server ticks no more, so it owes nothing.
     */
    private static boolean owesTick(MinecraftServer server, ServerGamePacketListenerImpl listener) {
        ListenerTicks ticks = (ListenerTicks) listener;
        synchronized (PARKED) {
            Integer owed = OWED.get(listener);
            if (owed == null) return false;
            if (ticks.fabrolia$listenerTickCount() != owed || !ticks.fabrolia$listenerConnected()
                    || DISCONNECTED.containsKey(listener) || STOPPING.containsKey(server)) {
                OWED.remove(listener);
                return false;
            }
            return true;
        }
    }

    /**
     * Physical Main: waits for one completed listener tick, then runs at the next post-tick boundary, where
     * Main holds no claim or fence. Vanilla's old listener ticks until the client acknowledges the switch, so
     * an earlier departure would let the owed resend follow {@code StartConfiguration}.
     */
    static void park(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable departure) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("player reconfiguration parked off physical Main");
        }
        boolean ticksNoMore;
        synchronized (PARKED) {
            ticksNoMore = DISCONNECTED.containsKey(listener) || STOPPING.containsKey(server);
        }
        if (ticksNoMore || !((ListenerTicks) listener).fabrolia$listenerConnected()) {
            // No further tick comes: run it now.
            synchronized (PARKED) {
                OWED.remove(listener);
            }
            RegionScheduler.runSuccessBodyIfHealthy(departure);
            return;
        }
        enqueue(server, listener, departure, Wait.OWED_TICK);
    }

    private static void enqueue(MinecraftServer server, ServerGamePacketListenerImpl listener,
                                Runnable departure, Wait wait) {
        synchronized (PARKED) {
            enqueueLocked(server, listener, departure, wait);
        }
    }

    private static void enqueueLocked(MinecraftServer server, ServerGamePacketListenerImpl listener,
                                      Runnable departure, Wait wait) {
        Parked parked = PARKED.get(listener);
        if (parked == null) {
            parked = new Parked(server, wait, ((ListenerTicks) listener).fabrolia$listenerTickCount());
            PARKED.put(listener, parked);
        }
        parked.bodies.addLast(departure);
    }

    /**
     * Appends {@code body} (a later departure or a disconnect) behind a parked departure of the same
     * listener; false when nothing is parked for it.
     */
    public static boolean parkBehind(ServerGamePacketListenerImpl listener, Runnable body) {
        synchronized (PARKED) {
            Parked parked = PARKED.get(listener);
            if (parked == null) return false;
            parked.bodies.addLast(body);
            return true;
        }
    }

    /** Whether {@code parked} may run now. Called without the {@link #PARKED} monitor. */
    private static boolean released(ServerGamePacketListenerImpl listener, Parked parked) {
        ListenerTicks ticks = (ListenerTicks) listener;
        return switch (parked.wait) {
            case OWED_TICK -> ticks.fabrolia$listenerTickCount() != parked.tickCount
                    || !ticks.fabrolia$listenerConnected() || disconnected(listener);
            // Without the fence a running unit may sit between the halves at every boundary, so the
            // re-entry asks under its fence instead. A closed channel does not close the turn.
            case LATE_HALF, MAIN -> true;
        };
    }

    private static boolean disconnected(ServerGamePacketListenerImpl listener) {
        synchronized (PARKED) {
            return DISCONNECTED.containsKey(listener);
        }
    }

    /** Physical Main, post-tick boundary (no claim or fence held): runs the released chains in park order. */
    public static void releaseParkedAtPostTickBoundary(MinecraftServer server) {
        for (var candidate : chainsOf(server)) {
            if (released(candidate.getKey(), candidate.getValue())) runParked(candidate.getKey(), candidate.getValue());
        }
    }

    /** A snapshot of the parked chains of {@code server}, in park order. */
    private static List<Map.Entry<ServerGamePacketListenerImpl, Parked>> chainsOf(MinecraftServer server) {
        synchronized (PARKED) {
            if (PARKED.isEmpty()) return List.of();
            ArrayList<Map.Entry<ServerGamePacketListenerImpl, Parked>> chains = new ArrayList<>(PARKED.size());
            for (var entry : PARKED.entrySet()) {
                if (entry.getValue().server == server) chains.add(Map.entry(entry.getKey(), entry.getValue()));
            }
            return chains;
        }
    }

    /**
     * Physical Main, {@code listener}'s {@code onDisconnect}. A parked departure was accepted first and runs
     * first; if it has to wait again, the disconnect waits behind it. A request after this point is dropped.
     */
    public static void disconnect(ServerGamePacketListenerImpl listener, Runnable disconnect) {
        Objects.requireNonNull(disconnect, "disconnect");
        Parked parked;
        synchronized (PARKED) {
            DISCONNECTED.put(listener, Boolean.TRUE);
            // No listener tick follows an accepted disconnect.
            OWED.remove(listener);
            parked = PARKED.get(listener);
            if (parked != null) parked.bodies.addLast(disconnect);
        }
        if (parked == null) {
            disconnect.run();
            return;
        }
        // The departure checks again under its fence; parked again, it keeps this disconnect behind it.
        runParked(listener, parked);
    }

    private static void runParked(ServerGamePacketListenerImpl listener, Parked expected) {
        synchronized (PARKED) {
            if (PARKED.get(listener) != expected) return;
            PARKED.remove(listener);
            if (expected.wait == Wait.OWED_TICK) OWED.remove(listener);
        }
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(expected.server)) {
            throw new IllegalStateException("parked player reconfiguration ran off physical Main");
        }
        for (Runnable body; (body = expected.bodies.pollFirst()) != null; ) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
            synchronized (PARKED) {
                // The body had to wait again: everything accepted after it waits too.
                Parked successor = PARKED.get(listener);
                if (successor != null && !expected.bodies.isEmpty()) {
                    successor.bodies.addAll(expected.bodies);
                    expected.bodies.clear();
                    return;
                }
            }
        }
    }

    /**
     * Physical Main, {@code stopServer}, after the region runtime stopped (its Nether flush delivered every
     * deferred exit) and before {@code PlayerList.removeAllForShutdown}. The stop leaves A5's own Main work of a
     * player in the server queue: the drain that replays a late half, and a disconnect retained behind it.
     * Vanilla pumps that queue only after the shutdown disconnects. The rest of the queue must not run here: a
     * queued command or mod task could fail-stop, and a task that queues itself again would spin. In this order:
     * <ol>
     *   <li>every listener inside its island turn or with a retained disconnect settles its own A5 work
     *       ({@code AsyncIslandPlayerTicks.settleOwnWorkAtStop});</li>
     *   <li>every parked chain runs, in park order, before the shutdown disconnects. A departure still between
     *       the halves of its turn is dropped with a warning; every disconnect runs, also one whose channel
     *       will not call {@code onDisconnect} again;</li>
     *   <li>the first step again, for what those bodies left;</li>
     *   <li>a listener still not settled is reported as an error: its disconnect would be lost.</li>
     * </ol>
     * Asked are the online players, every game listener of an open connection (a mod may have removed one from
     * the player list without its disconnect) and every parked one.
     */
    public static void settleAtServerStop(MinecraftServer server) {
        settleAtServerStop(server, listenersOf(server));
    }

    /**
     * Physical Main, after a failure, when no worker is left to close the open turns: every player is on Main
     * now, as if no island had ever ticked it, so that vanilla can disconnect and save it.
     */
    static Throwable forgetOpenTurns(MinecraftServer server, Throwable failure) {
        if (server == null) return failure;
        LinkedHashSet<ServerGamePacketListenerImpl> listeners = new LinkedHashSet<>(listenersOf(server));
        synchronized (PARKED) {
            listeners.addAll(PARKED.keySet());
        }
        for (ServerGamePacketListenerImpl listener : listeners) {
            try {
                AsyncIslandPlayerTicks.forgetOpenTurn(listener);
            } catch (Throwable thrown) {
                failure = FailStops.mergeFailure(failure, thrown);
            }
        }
        return failure;
    }

    /** The players of {@code server} and every game listener of an open connection. */
    private static List<ServerGamePacketListenerImpl> listenersOf(MinecraftServer server) {
        ArrayList<ServerGamePacketListenerImpl> online = new ArrayList<>();
        PlayerList players = server.getPlayerList();
        if (players != null) {
            for (ServerPlayer player : List.copyOf(players.getPlayers())) {
                if (player.connection != null) online.add(player.connection);
            }
        }
        ServerConnectionListener connections = server.getConnection();
        if (connections != null) {
            List<Connection> open = connections.getConnections();
            synchronized (open) {
                for (Connection connection : open) {
                    if (connection.getPacketListener() instanceof ServerGamePacketListenerImpl listener) {
                        online.add(listener);
                    }
                }
            }
        }
        return online;
    }

    /** With its online listeners, for tests. */
    static void settleAtServerStop(MinecraftServer server, List<ServerGamePacketListenerImpl> online) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("player reconfigurations settled off physical Main at server stop");
        }
        synchronized (PARKED) {
            STOPPING.put(server, Boolean.TRUE);
        }
        Throwable failure = settleOwnWorkAtStop(server, online, null);
        for (var chain : chainsOf(server)) {
            try {
                runParked(chain.getKey(), chain.getValue());
            } catch (Throwable thrown) {
                // After a fail-stop every body rethrows the selected failure; the other chains still get their turn.
                failure = FailStops.mergeFailure(failure, thrown);
            }
        }
        failure = settleOwnWorkAtStop(server, online, failure);
        for (ServerGamePacketListenerImpl listener : unsettledAtStop(server, online)) {
            LOGGER.error("{} is still inside its island turn or has a retained disconnect at server stop:"
                    + " its disconnect is lost", listener.player == null ? listener : listener.player.getScoreboardName());
        }
        if (failure != null) FailStops.<RuntimeException>rethrow(failure);
    }

    /** One settling pass; a failure of one listener does not skip the others. */
    private static Throwable settleOwnWorkAtStop(MinecraftServer server, List<ServerGamePacketListenerImpl> online,
                                                 Throwable failure) {
        for (ServerGamePacketListenerImpl listener : unsettledAtStop(server, online)) {
            try {
                AsyncIslandPlayerTicks.settleOwnWorkAtStop(listener);
            } catch (Throwable thrown) {
                failure = FailStops.mergeFailure(failure, thrown);
            }
        }
        return failure;
    }

    /** The online and parked listeners still inside their island turn or with a retained disconnect. */
    private static List<ServerGamePacketListenerImpl> unsettledAtStop(MinecraftServer server,
                                                                       List<ServerGamePacketListenerImpl> online) {
        LinkedHashSet<ServerGamePacketListenerImpl> listeners = new LinkedHashSet<>(online);
        synchronized (PARKED) {
            for (var entry : PARKED.entrySet()) {
                if (entry.getValue().server == server) listeners.add(entry.getKey());
            }
        }
        ArrayList<ServerGamePacketListenerImpl> unsettled = new ArrayList<>();
        for (ServerGamePacketListenerImpl listener : listeners) {
            if (AsyncIslandPlayerTicks.lateHalfPending(listener)
                    || AsyncIslandPlayerTicks.disconnectRetained(listener)) unsettled.add(listener);
        }
        return unsettled;
    }

    /** Physical Main, after {@code stopServer}: a chain left here is a lost departure or disconnect. */
    public static void forgetAtServerStop(MinecraftServer server) {
        int lost = 0;
        synchronized (PARKED) {
            for (var it = PARKED.values().iterator(); it.hasNext(); ) {
                Parked parked = it.next();
                if (parked.server != server) continue;
                lost += parked.bodies.size();
                it.remove();
            }
            STOPPING.remove(server);
            OWED.clear();
            REQUESTED.clear();
            DISCONNECTED.clear();
        }
        if (lost != 0) LOGGER.error("{} parked player reconfiguration bodies were left at server stop", lost);
    }

    /** Every live entity tracker of every level, snapshotted on physical Main. */
    private static List<IslandTrackedEntityAccess> trackersOf(MinecraftServer server) {
        ArrayList<IslandTrackedEntityAccess> trackers = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            ChunkMap chunkMap = level.getChunkSource().chunkMap;
            for (ChunkMap.TrackedEntity tracker : ((TrackedEntityMapAccess) chunkMap).fabrolia$trackedEntities()) {
                trackers.add((IslandTrackedEntityAccess) (Object) tracker);
            }
        }
        return trackers;
    }

    /**
     * Whether this thread runs the departure of {@code viewer}'s listener. It is then physical Main and holds
     * every island, so a tracker removal for that client runs now instead of being staged. Matched by listener,
     * which covers a respawn's predecessor (same client, older player object).
     */
    public static boolean commitsRemovalNow(ServerPlayer viewer) {
        return viewer != null && viewer.connection != null && leaving(viewer.connection);
    }

    private static boolean leaving(ServerGamePacketListenerImpl listener) {
        ArrayList<ServerGamePacketListenerImpl> scope = LEAVING.get();
        return scope != null && scope.contains(listener);
    }
}
