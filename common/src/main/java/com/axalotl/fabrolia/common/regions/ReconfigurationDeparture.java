package com.axalotl.fabrolia.common.regions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.Objects;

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
 *       {@code StartConfiguration}.</li>
 * </ul>
 * A disconnect needs neither: its channel is closed, so a later removal packet never reaches it.
 */
public final class ReconfigurationDeparture {

    /** The player whose {@code switchToConfig} body this physical-Main thread is running. */
    private static final ThreadLocal<ServerPlayer> LEAVING = new ThreadLocal<>();

    private ReconfigurationDeparture() {}

    /**
     * Runs the exact {@code switchToConfig} body of {@code leaving} under the all-island fence
     * (taken here unless this thread already holds it, released here if taken). Off physical Main
     * it fails loud: vanilla calls it only on the server thread, and {@code PlayerList.remove}
     * inside it is Main-only.
     */
    public static void run(MinecraftServer server, ServerPlayer leaving, Runnable body) {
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
     * True while this thread runs {@code viewer}'s own {@code switchToConfig} body: the caller is
     * physical Main and holds every island (or no island needs a fence), so a tracker removal of
     * that viewer runs now instead of being staged for an island tail.
     */
    public static boolean commitsRemovalNow(ServerPlayer viewer) {
        return viewer != null && LEAVING.get() == viewer;
    }
}
