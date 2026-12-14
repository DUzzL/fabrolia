package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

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
 */
public final class ReconfigurationDeparture {

    /** The player whose {@code switchToConfig} body this physical-Main thread is running. */
    private static final ThreadLocal<ServerPlayer> LEAVING = new ThreadLocal<>();

    /**
     * Departures waiting for their listener's owed tick, in park order, each with the listener
     * exits accepted after it (FIFO). Guarded by itself, like {@link #OWED}.
     */
    private static final LinkedHashMap<ServerGamePacketListenerImpl, Parked> PARKED = new LinkedHashMap<>();
    /**
     * Listeners whose next tick owes a Nether teleport's resend, with their tick count at the
     * transfer's metadata tail. Weak: a listener that never reconfigures leaves nothing behind.
     */
    private static final Map<ServerGamePacketListenerImpl, Integer> OWED = new WeakHashMap<>();

    private static final class Parked {
        final MinecraftServer server;
        /** The listener's tick count when parked; one completed tick later the chain may run. */
        final int tickCount;
        final ArrayDeque<Runnable> bodies = new ArrayDeque<>();

        Parked(MinecraftServer server, int tickCount) {
            this.server = server;
            this.tickCount = tickCount;
        }
    }

    /** Duck on {@code ServerGamePacketListenerImpl}. */
    public interface ListenerTicks {
        /** Vanilla's private tick counter, advanced by every completed {@code tickPlayer}. */
        int fabrolia$listenerTickCount();

        /** Whether the listener's connection is still open (no further tick comes otherwise). */
        boolean fabrolia$listenerConnected();
    }

    private ReconfigurationDeparture() {}

    /**
     * Runs the exact {@code switchToConfig} body of {@code listener}'s player under the all-island fence
     * (taken here unless this thread already holds it, released here if taken). Off physical Main
     * it fails loud: vanilla calls it only on the server thread, and {@code PlayerList.remove}
     * inside it is Main-only. Deferred instead while the player is in an entered Nether transfer.
     */
    public static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body) {
        run(server, listener, body, ReconfigurationDeparture::trackersOf);
    }

    /** {@link #run(MinecraftServer, ServerGamePacketListenerImpl, Runnable)} with its tracker source (tests). */
    static void run(MinecraftServer server, ServerGamePacketListenerImpl listener, Runnable body,
                    Function<MinecraftServer, List<IslandTrackedEntityAccess>> trackers) {
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(body, "body");
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "player reconfiguration (switchToConfig) entered off physical Main"));
            return;
        }
        if (LEAVING.get() != null) {
            IslandCommands.publishAndPropagate(new IllegalStateException(
                    "player reconfiguration (switchToConfig) nested in another one"));
            return;
        }
        Runnable again = () -> run(server, listener, body, trackers);
        // A departure parked earlier still waits for this listener's tick: keep the order.
        if (parkBehind(listener, again)) return;
        // The reservation delivers it again after the transfer's metadata tail (its re-entry is not
        // deferred twice); it then parks below.
        if (NetherPortalPlayerAccess.deferReconfiguration(listener, again)) {
            if (ReconfigSendDiag.ENABLED) ReconfigSendDiag.departure("deferred behind a Nether transfer", listener.player);
            return;
        }
        if (owesTick(listener)) {
            park(server, listener, again);
            return;
        }
        ServerPlayer leaving = listener.player;
        if (ReconfigSendDiag.ENABLED) ReconfigSendDiag.departure("body starts", leaving);
        boolean tookFence = false;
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
            LEAVING.set(leaving);
            // Removals of this viewer staged before the departure (a dimension change, a tracker
            // leaving range) wait for an island tail that would write them after the switch,
            // possibly in a level the body's removeEntity never visits. Vanilla sent them when
            // they happened, so they go out now, ahead of everything the body sends.
            RegionScheduler.runSuccessBodyIfHealthy(() -> {
                for (IslandTrackedEntityAccess tracker : trackers.apply(server)) {
                    tracker.fabrolia$commitStagedPairingNow(leaving);
                }
            });
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            LEAVING.remove();
        }
        if (tookFence) failure = IslandCommands.releaseAllExcept(failure);
        if (failure != null) IslandCommands.publishAndPropagate(failure);
    }

    /**
     * Physical Main, at a Nether transfer's metadata tail: the transfer teleported this listener's
     * player outside its tick. Vanilla's teleport leaves the health, food and experience resend to
     * the rest of that same {@code doTick}; here the player's next listener tick owes it.
     */
    public static void noteTickOwed(ServerGamePacketListenerImpl listener) {
        if (listener == null) return;
        int tickCount = ((ListenerTicks) listener).fabrolia$listenerTickCount();
        synchronized (PARKED) {
            OWED.put(listener, tickCount);
        }
    }

    /** True while {@code listener}'s tick owed by a Nether teleport has not completed yet. */
    private static boolean owesTick(ServerGamePacketListenerImpl listener) {
        synchronized (PARKED) {
            Integer owed = OWED.get(listener);
            if (owed == null) return false;
            if (((ListenerTicks) listener).fabrolia$listenerTickCount() != owed) {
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
        if (!((ListenerTicks) listener).fabrolia$listenerConnected()) {
            // A closed connection ticks no more; its departure runs now (as vanilla would run it).
            RegionScheduler.runSuccessBodyIfHealthy(departure);
            return;
        }
        synchronized (PARKED) {
            Parked parked = PARKED.get(listener);
            if (parked == null) {
                parked = new Parked(server, ((ListenerTicks) listener).fabrolia$listenerTickCount());
                PARKED.put(listener, parked);
            }
            parked.bodies.addLast(departure);
        }
        if (ReconfigSendDiag.ENABLED) ReconfigSendDiag.departure("parked for one listener tick", listener.player);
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

    /**
     * Physical Main, post-tick boundary (no claim or fence held): runs, in park order, every
     * parked chain whose listener completed a tick since it was parked or whose connection closed.
     */
    public static void releaseParkedAtPostTickBoundary(MinecraftServer server) {
        ArrayList<ServerGamePacketListenerImpl> ready = new ArrayList<>();
        synchronized (PARKED) {
            if (PARKED.isEmpty()) return;
            for (var entry : PARKED.entrySet()) {
                ListenerTicks ticks = (ListenerTicks) entry.getKey();
                if (entry.getValue().server == server && (ticks.fabrolia$listenerTickCount() != entry.getValue().tickCount
                        || !ticks.fabrolia$listenerConnected())) ready.add(entry.getKey());
            }
        }
        for (ServerGamePacketListenerImpl listener : ready) runParked(listener);
    }

    /**
     * Physical Main, before {@code listener}'s disconnect body: a parked departure was accepted
     * first, so it runs first (vanilla runs a disconnect after the switch too, before the client's
     * acknowledgement).
     */
    public static void runParkedBeforeDisconnect(ServerGamePacketListenerImpl listener) {
        synchronized (PARKED) {
            if (!PARKED.containsKey(listener)) return;
        }
        runParked(listener);
    }

    private static void runParked(ServerGamePacketListenerImpl listener) {
        Parked parked;
        synchronized (PARKED) {
            parked = PARKED.remove(listener);
            OWED.remove(listener);
        }
        if (parked == null) return;
        if (!RegionalPlayerEntityTicksV2.isPhysicalServerThread(parked.server)) {
            throw new IllegalStateException("parked player reconfiguration ran off physical Main");
        }
        for (Runnable body; (body = parked.bodies.pollFirst()) != null; ) {
            RegionScheduler.runSuccessBodyIfHealthy(body);
        }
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
        ServerPlayer leaving = LEAVING.get();
        return viewer != null && leaving != null && viewer.connection == leaving.connection;
    }
}
