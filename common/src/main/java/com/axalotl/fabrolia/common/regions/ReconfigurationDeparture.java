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
 * <p>Vanilla runs {@code switchToConfig} on the server thread, so nothing else in the world
 * interleaves with it: {@code removePlayerFromWorld} ({@code ServerPlayer.disconnect()}, which ejects
 * passengers and leaves a bed, then {@code PlayerList.remove}, whose {@code ChunkMap.removeEntity}
 * calls {@code removePlayer} on every tracker and so sends the player its {@code remove_entities}),
 * then {@code StartConfiguration}, then the outbound switch to the configuration protocol. Every
 * game packet of the departure is therefore on the wire before the switch.
 *
 * <p>Two Fabrolia deviations broke that order:
 * <ul>
 *   <li>Only {@code PlayerList.remove} took the all-island fence. {@code ServerPlayer.disconnect()}
 *       ran before it against an island that may own the player and its passengers, and the islands
 *       resumed before {@code StartConfiguration}. The whole body now runs under that fence, as the
 *       disconnect body does ({@code AsyncIslandPlayerTicks.runPhysicalMainDisconnect}).</li>
 *   <li>An island-owned tracker staged the viewer's removal for its island's tail
 *       ({@link IslandEntityTracking#stageRemovalIfOwned}). The tail wrote those {@code remove_entities}
 *       after the switch; the configuration encoder rejects them ("Sending unknown packet") and the
 *       connection closes. Inside this scope Main owns every island, so the leaving viewer's removals
 *       commit at once ({@link #commitsRemovalNow}), in vanilla's place before
 *       {@code StartConfiguration}. Records of this viewer staged before the departure (a
 *       dimension change leaves them on the old level's trackers, which the body never visits) are
 *       applied first, as vanilla sent them when they happened.</li>
 * </ul>
 * A disconnect needs no removal change: its channel is closed, so a later removal packet never
 * reaches it.
 *
 * <p>A player in custody of an entered Nether transfer ({@code NetherPortalPlayerAccess}) gets the
 * disconnect's treatment too: the complete body waits until the transfer's metadata tail has
 * drained ({@code NetherPortalPlayerAccess.deferReconfiguration}), then for one completed listener
 * tick ({@link #park}), and runs at the next post-tick boundary. So does any departure in the gap
 * between that tail and the tick ({@link #noteTickOwed}). Vanilla finishes the transfer inside the
 * player's {@code doTick}, including the health/food/experience resend its teleport makes due, before
 * a command can reconfigure the player. Running the body under the tail would remove the player
 * under it ("Nether metadata lost listener exclusion", or game and ChunkMap operations after the
 * switch); running it straight after the tail would let the old listener's next tick write that
 * resend after StartConfiguration (seen live). Exits of the same listener accepted later stay behind
 * it; a disconnect runs a parked departure first. Deliberate timing deviation: in that window the
 * caller returns before the switch happened (a command's feedback reaches the player in the game
 * protocol, before StartConfiguration).
 *
 * <p>Three more cases wait the same way, each released at the post-tick boundary:
 * <ul>
 *   <li>A request between the early and the late half of the player's island turn (a routed
 *       command on Main, asked under the departure's fence) waits until the late half closed, as a
 *       physical disconnect does
 *       ({@code AsyncIslandPlayerTicks.disconnectRetainedBehindIslandLateLocked}). Vanilla never runs
 *       a command inside one player's tick; run there, the late half would send block corrections
 *       and the listener tick after the switch. A disconnect of that listener waits behind it.</li>
 *   <li>A request on a region worker (a mod callback in an island-replayed play packet or in the
 *       player's island tick; vanilla allows it on its server thread) is handed to Main. Deliberate
 *       deviation: the rest of that island turn runs before the departure, as if the request had
 *       come right after the player's tick.</li>
 *   <li>No pause case: a dedicated server pauses only with no player online, and a disconnect runs a
 *       parked chain first. A paused integrated server ticks no player, so the owed tick and the
 *       late half wait exactly as long as vanilla's world does.</li>
 * </ul>
 * A Carpet fake player owes no listener tick: its {@code tick} runs {@code doTick} only, never the
 * listener's {@code tickPlayer}, and its packets go nowhere, so waiting would never end.
 *
 * <p>At server stop ({@link #settleAtServerStop}, {@code PlayerList.removeAllForShutdown} head, after
 * the region runtime stopped) everything is settled before the shutdown disconnects: no post-tick
 * boundary comes any more, and the runtime's stop leaves A5's own Main work of a player in the server
 * queue. A player inside its island turn or with a retained disconnect settles that work directly
 * first (nothing else queued runs), so every late half handed to Main closes and every disconnect
 * retained behind one runs (vanilla never stops inside a player's tick); then every parked chain
 * runs. Owed ticks and Main
 * handoffs run; a departure whose late half still could not close is dropped with a warning (the
 * fallback; a turn left open is reported as an error); every disconnect queued behind a chain runs.
 * Requests during the stop do not wait.
 *
 * <p>A mod hook inside one player's removal (Fabric API's entity unload callback fires inside
 * {@code PlayerList.remove}) may reconfigure another player. Vanilla runs that nested
 * {@code switchToConfig} inline; it runs nested here too, under the fence this thread already holds.
 *
 * <p>A listener leaves once. Vanilla's first {@code switchToConfig} removes the player from the
 * player list, so a second command finds no player, and Fabric API guards its own request. A second
 * request while the first one waits, or a request after the listener's disconnect was accepted
 * (vanilla's player is gone then), is therefore dropped instead of running twice or failing.
 * Residual: the second command still reports success where vanilla would find no player.
 */
public final class ReconfigurationDeparture {

    private static final Logger LOGGER = LoggerFactory.getLogger("Fabrolia-Reconfiguration");

    /**
     * The listeners whose {@code switchToConfig} bodies this physical-Main thread is running, innermost
     * last: a mod hook inside one player's removal may reconfigure another one, as vanilla allows.
     */
    private static final ThreadLocal<ArrayList<ServerGamePacketListenerImpl>> LEAVING = new ThreadLocal<>();

    /**
     * Departures waiting for their release condition, in park order, each with the listener exits
     * accepted after it (FIFO). Guarded by itself, like the weak listener maps below.
     */
    private static final LinkedHashMap<ServerGamePacketListenerImpl, Parked> PARKED = new LinkedHashMap<>();
    /**
     * Listeners whose next tick owes a Nether teleport's resend, with their tick count at the
     * transfer's metadata tail. Weak: a listener that never reconfigures leaves nothing behind.
     */
    private static final Map<ServerGamePacketListenerImpl, Integer> OWED = new WeakHashMap<>();
    /** Listeners with an accepted request whose body has not started yet. */
    private static final Map<ServerGamePacketListenerImpl, Boolean> REQUESTED = new WeakHashMap<>();
    /** Listeners whose {@code onDisconnect} was accepted: vanilla's player is gone. */
    private static final Map<ServerGamePacketListenerImpl, Boolean> DISCONNECTED = new WeakHashMap<>();
    /**
     * Servers between {@link #settleAtServerStop} and {@link #forgetAtServerStop}: no post-tick
     * boundary comes any more, so nothing parks.
     */
    private static final Map<MinecraftServer, Boolean> STOPPING = new WeakHashMap<>();

    /** Requests dropped because their listener was already leaving (diagnostics). */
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
        /** The listener's tick count when parked; one completed tick later an OWED_TICK chain may run. */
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

        /** Whether the listener's connection is still open (no further tick comes otherwise). */
        boolean fabrolia$listenerConnected();
    }

    private ReconfigurationDeparture() {}

    /**
     * Runs the exact {@code switchToConfig} body of {@code listener}'s player under the all-island fence
     * (taken here unless this thread already holds it, released here if taken). On a region worker it
     * is handed to Main; on any other thread off physical Main it fails loud ({@code PlayerList.remove}
     * inside it is Main-only). Nested inside another player's departure it runs at once. Deferred or
     * parked while it must wait (see the class comment), and dropped when the listener is already
     * leaving, or when the server stops between the halves of its island turn.
     */
    public static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body) {
        run(server, listener, body, ReconfigurationDeparture::trackersOf);
    }

    /** {@link #run(MinecraftServer, ServerGamePacketListenerImpl, Runnable)} with its tracker source (tests). */
    static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body,
                    Function<MinecraftServer, List<IslandTrackedEntityAccess>> trackers) {
        depart(server, listener, body, trackers, false);
    }

    /**
     * {@code accepted}: this is the re-entry of a request already admitted (delivered by the Nether
     * reservation or released from a park). Every wait is checked again; only admission is not.
     */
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
            // A hook inside this player's own departure asks again: it is already leaving.
            drop(listener);
            return;
        }
        Runnable again = () -> depart(server, listener, body, trackers, true);
        if (!main) {
            // A mod callback on the player's island (a replayed play packet, its tick). Main runs it
            // at the next post-tick boundary, after this island turn. Admitted and parked in one
            // step, so a disconnect accepted on Main either comes first (and this request is
            // dropped) or finds it parked and runs behind it.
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
        // The reservation delivers it again after the transfer's metadata tail (its re-entry is not
        // deferred twice); it then parks below.
        if (NetherPortalPlayerAccess.deferReconfiguration(listener, again)) {
            return;
        }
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
                // Diagnostics only: count the all-island fence this reconfiguration took.
                if (tookFence) MainFallbackStats.FENCES.increment("player reconfiguration");
            }
            // Asked under the fence: every island unit this fence waited for has closed its turns, so
            // a late half still open belongs to a unit parked for a routed body (the fence it lends its
            // claim to is this command's) or was handed to Main's listener ingress. Both close through
            // Main; the next post-tick boundary asks again, under a fence of its own.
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
            // The server stops: the late half (handed to Main's ingress) cannot close any more, and
            // run between the halves the departure would leave its listener tick to follow the
            // switch. The client is disconnected by the stop right after; resolved by dropping
            // the departure, while every disconnect behind it still runs.
            LOGGER.warn("Reconfiguration of {} dropped at server stop: its island turn never closed",
                    leaving == null ? listener : leaving.getScoreboardName());
            drop(listener);
        } else if (betweenHalves) {
            enqueue(server, listener, again, Wait.LATE_HALF);
        }
    }

    /** The departure itself, under the fence (or with no island to fence); returns the failure. */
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
            // Removals for this client staged before the departure (a dimension change, a tracker
            // leaving range, a respawn's predecessor) wait for an island tail that would write them
            // after the switch, possibly in a level the body's removeEntity never visits. Vanilla
            // sent them when they happened, so they go out now, ahead of everything the body sends.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (IslandTrackedEntityAccess tracker : trackers.apply(server)) {
                    tracker.fabrolia$commitStagedPairingNow(leaving);
                }
            });
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            // Restores the enclosing departure's scope (a nested one ends here; an outer one too).
            scope.remove(scope.size() - 1);
            if (scope.isEmpty()) LEAVING.remove();
        }
        return failure;
    }

    /**
     * A new request: false (dropped) when the listener's disconnect was accepted or another request
     * of it waits, as vanilla's player is gone from the player list then. {@code handOff} (a region
     * worker's request) is parked for Main under the same monitor as the admission.
     */
    private static boolean admit(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable handOff) {
        // Read before the leaf monitor (they take the player's state lock). A disconnect that is
        // accepted after this read enters ReconfigurationDeparture.disconnect, which marks
        // DISCONNECTED under the monitor before it runs.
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

    /** An accepted request that will not run; the listener may ask again later. */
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
     * Physical Main, at a Nether transfer's metadata tail: the transfer teleported this listener's
     * player outside its tick. Vanilla's teleport leaves the health, food and experience resend to
     * the rest of that same {@code doTick}; here the player's next listener tick owes it.
     */
    public static void noteTickOwed(ServerGamePacketListenerImpl listener) {
        if (listener == null) return;
        // A Carpet fake player ticks through doTick only; its listener's tickPlayer never runs and
        // its packets go nowhere, so no listener tick is owed (one would never come).
        if (AsyncIslandPlayerTicks.isCarpetFake(listener.player)) return;
        int tickCount = ((ListenerTicks) listener).fabrolia$listenerTickCount();
        synchronized (PARKED) {
            OWED.put(listener, tickCount);
        }
    }

    /**
     * True while {@code listener}'s tick owed by a Nether teleport has not completed yet. A closed
     * connection, an accepted disconnect (the channel may still report open: the shutdown
     * disconnect closes without waiting) or a stopping server ticks no more, so it owes nothing.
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
     * Physical Main. Vanilla's old listener keeps ticking until the client acknowledges the
     * switch, so a departure ahead of the owed tick would let that tick's resend follow
     * StartConfiguration, which the configuration encoder rejects (seen live). The departure
     * waits for one completed listener tick and runs at the next post-tick boundary
     * ({@link #releaseParkedAtPostTickBoundary}), where Main holds no claim or fence.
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
            // A closed or disconnected listener ticks no more; its departure runs now (as vanilla
            // would run it).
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
     * Appends {@code body} (a later departure or a disconnect of the same listener) behind a parked
     * departure, so both run in acceptance order; false when nothing is parked for it.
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
            // Sampled without the fence a running unit may sit between the halves at every boundary;
            // the re-entry asks under its fence instead and parks again only for a late half that
            // closes through Main. A closed channel does not close the turn.
            case LATE_HALF, MAIN -> true;
        };
    }

    private static boolean disconnected(ServerGamePacketListenerImpl listener) {
        synchronized (PARKED) {
            return DISCONNECTED.containsKey(listener);
        }
    }

    /**
     * Physical Main, post-tick boundary (no claim or fence held): runs, in park order, every
     * parked chain of {@code server} whose release condition holds.
     */
    public static void releaseParkedAtPostTickBoundary(MinecraftServer server) {
        ArrayList<Map.Entry<ServerGamePacketListenerImpl, Parked>> candidates;
        synchronized (PARKED) {
            if (PARKED.isEmpty()) return;
            candidates = new ArrayList<>(PARKED.size());
            for (var entry : PARKED.entrySet()) {
                if (entry.getValue().server == server) candidates.add(Map.entry(entry.getKey(), entry.getValue()));
            }
        }
        for (var candidate : candidates) {
            if (released(candidate.getKey(), candidate.getValue())) runParked(candidate.getKey(), candidate.getValue());
        }
    }

    /**
     * Physical Main, {@code listener}'s {@code onDisconnect}. A parked departure was accepted first,
     * so it runs first (vanilla runs a disconnect after the switch too, before the client's
     * acknowledgement); behind a late half that closes through Main both wait, the disconnect last.
     * A request after this point is dropped.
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
        // The departure re-checks under its fence; parked again, it keeps this disconnect behind it.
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
                // The body re-entered and had to wait again: everything accepted after it waits too.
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
     * Physical Main, {@code stopServer} after the region runtime stopped (its Nether flush has
     * delivered every exit deferred by an entered transfer), before the players are removed
     * ({@code PlayerList.removeAllForShutdown}). No post-tick boundary comes any more, and the
     * runtime's stop leaves A5's own Main work of a player in the server queue: the ingress drain
     * that replays a late half handed to Main, and the body of a physical disconnect retained
     * behind it. Vanilla's {@code stopServer} pumps that queue only after the shutdown
     * disconnects, and only while chunks still have work. The rest of the queue is not ours to
     * run here: the region runtime is stopped while the server is not, so a queued command or
     * mod task could fail-stop, and a task that re-queues itself would spin. So, in this order:
     * <ol>
     *   <li>every listener still inside its island turn or with a retained disconnect settles its
     *       own A5 work directly ({@code AsyncIslandPlayerTicks.settleOwnWorkAtStop}): the late
     *       half closes and the retained disconnect runs (vanilla never stops inside a player's
     *       tick and never leaves a disconnect unrun); nothing else queued runs;</li>
     *   <li>every parked chain of {@code server} runs, in park order. Nothing parks from here to
     *       {@link #forgetAtServerStop}: an owed tick or a Main handoff no longer waits; a departure
     *       still between the halves of its island turn (its late half could not close above) is
     *       dropped with a warning (see {@link #depart}); every disconnect runs, including one queued
     *       behind a departure whose channel will not call {@code onDisconnect} again. A departure
     *       run here precedes the shutdown disconnect, as vanilla's switch preceded the stop;</li>
     *   <li>the first step again, for what those bodies left;</li>
     *   <li>a listener still inside a turn or with a retained disconnect is reported as an error:
     *       its disconnect would be lost.</li>
     * </ol>
     * The listeners asked are the online players, every game listener of an open connection
     * (one a mod removed from the player list without its disconnect) and every parked one.
     */
    public static void settleAtServerStop(MinecraftServer server) {
        settleAtServerStop(server, listenersOf(server));
    }

    /**
     * Physical Main, after a failure, when no worker is left: the turns the workers left open will never be closed.
     * Every player is on Main now, as if no island had ever ticked it, so that vanilla can disconnect and save it.
     */
    static Throwable forgetOpenTurns(MinecraftServer server, Throwable failure) {
        if (server == null) return failure;
        java.util.LinkedHashSet<ServerGamePacketListenerImpl> listeners =
                new java.util.LinkedHashSet<>(listenersOf(server));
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

    /** {@link #settleAtServerStop(MinecraftServer)} with its online listeners (tests). */
    static void settleAtServerStop(MinecraftServer server, List<ServerGamePacketListenerImpl> online) {
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            throw new IllegalStateException("player reconfigurations settled off physical Main at server stop");
        }
        synchronized (PARKED) {
            STOPPING.put(server, Boolean.TRUE);
        }
        Throwable failure = settleOwnWorkAtStop(server, online, null);
        ArrayList<Map.Entry<ServerGamePacketListenerImpl, Parked>> chains = new ArrayList<>();
        synchronized (PARKED) {
            for (var entry : PARKED.entrySet()) {
                if (entry.getValue().server == server) chains.add(Map.entry(entry.getKey(), entry.getValue()));
            }
        }
        for (var chain : chains) {
            try {
                runParked(chain.getKey(), chain.getValue());
            } catch (Throwable thrown) {
                // After a fail-stop every body rethrows the selected failure; the other chains
                // still get their turn.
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

    /** One settling pass over the unsettled listeners; a failure of one does not skip the others. */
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

    /**
     * The online and parked listeners of {@code server} still inside their island turn (a late
     * half handed to Main) or with a retained physical disconnect.
     */
    private static List<ServerGamePacketListenerImpl> unsettledAtStop(MinecraftServer server,
                                                                       List<ServerGamePacketListenerImpl> online) {
        java.util.LinkedHashSet<ServerGamePacketListenerImpl> listeners = new java.util.LinkedHashSet<>(online);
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

    /**
     * Physical Main, after {@code stopServer}: every listener of {@code server} is gone and
     * {@link #settleAtServerStop} ran every chain, so a chain left here is a lost departure or
     * disconnect: reported as an error.
     */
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
     * True while this thread runs the {@code switchToConfig} body of {@code viewer}'s listener: the
     * caller is physical Main and holds every island (or no island needs a fence), so a tracker
     * removal for that client runs now instead of being staged for an island tail. Matched by
     * listener, so a respawn's predecessor (same client, older player object) is covered too.
     */
    public static boolean commitsRemovalNow(ServerPlayer viewer) {
        return viewer != null && viewer.connection != null && leaving(viewer.connection);
    }

    /** Whether this thread runs {@code listener}'s departure body (any of the nested ones). */
    private static boolean leaving(ServerGamePacketListenerImpl listener) {
        ArrayList<ServerGamePacketListenerImpl> scope = LEAVING.get();
        return scope != null && scope.contains(listener);
    }
}
