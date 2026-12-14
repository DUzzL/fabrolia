package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import java.util.ArrayList;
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
 * drained and then runs on Main ({@code NetherPortalPlayerAccess.deferReconfiguration}). Vanilla
 * finishes the transfer inside the player's tick, before a command can reconfigure the player;
 * running the body now would remove the player under the tail, which then fail-stops ("Nether
 * metadata lost listener exclusion") or drains game and ChunkMap operations after the switch.
 * Deliberate timing deviation: in that window the caller returns before the switch happened (a
 * command's feedback reaches the player in the game protocol, before StartConfiguration).
 */
public final class ReconfigurationDeparture {

    /** The player whose {@code switchToConfig} body this physical-Main thread is running. */
    private static final ThreadLocal<ServerPlayer> LEAVING = new ThreadLocal<>();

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
        // Its re-entry at delivery is not deferred again (the reservation delivers this listener).
        if (NetherPortalPlayerAccess.deferReconfiguration(listener, () -> run(server, listener, body, trackers))) {
            if (ReconfigSendDiag.ENABLED) ReconfigSendDiag.departure("deferred behind a Nether transfer", listener.player);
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
            for (IslandTrackedEntityAccess tracker : trackers.apply(server)) {
                RegionScheduler.runSuccessBodyIfHealthy(() -> tracker.fabrolia$commitStagedPairingNow(leaving));
            }
            RegionScheduler.runSuccessBodyIfHealthy(body);
        } catch (Throwable thrown) {
            failure = RegionScheduler.publishFatalAndSelectWinner(thrown);
        } finally {
            LEAVING.remove();
        }
        if (tookFence) failure = IslandCommands.releaseAllExcept(failure);
        if (failure != null) IslandCommands.publishAndPropagate(failure);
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
     * True while this thread runs {@code viewer}'s own {@code switchToConfig} body: the caller is
     * physical Main and holds every island (or no island needs a fence), so a tracker removal of
     * that viewer runs now instead of being staged for an island tail.
     */
    public static boolean commitsRemovalNow(ServerPlayer viewer) {
        return viewer != null && LEAVING.get() == viewer;
    }
}
